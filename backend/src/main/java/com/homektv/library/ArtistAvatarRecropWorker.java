package com.homektv.library;

import com.homektv.common.ApiException;
import com.homektv.config.AppProperties;
import com.homektv.musicsource.CoverImageNormalizer;
import com.homektv.resource.PlaybackPressureMonitor;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Low-priority background worker that recrops existing cached artist avatars in /data/artist-covers
 * into 1:1 face-centered 384px squares. Never reads or modifies the read-only Singer source folder.
 */
@Service
public class ArtistAvatarRecropWorker {

    private static final Logger log = LoggerFactory.getLogger(ArtistAvatarRecropWorker.class);
    static final int CURRENT_CROP_VERSION = 1;

    private final AppProperties props;
    private final ArtistProfileService profiles;
    private final AssetWriter assets;
    private final CoverImageNormalizer normalizer;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean dormant = new AtomicBoolean(false);
    private final Set<String> unreadableKeysInSession = ConcurrentHashMap.newKeySet();
    private volatile PlaybackPressureMonitor playbackPressureMonitor;
    private volatile boolean shuttingDown = false;
    private TaskScheduler taskScheduler;
    private long recropIntervalMs = 5_000L;
    private long initialDelayMs = 20_000L;
    private final AtomicBoolean nextScheduled = new AtomicBoolean(false);
    private volatile ScheduledFuture<?> pendingRun;

    public ArtistAvatarRecropWorker(AppProperties props,
                                    ArtistProfileService profiles,
                                    AssetWriter assets,
                                    CoverImageNormalizer normalizer) {
        this.props = props;
        this.profiles = profiles;
        this.assets = assets;
        this.normalizer = normalizer;
    }

    @Autowired(required = false)
    void setPlaybackPressureMonitor(PlaybackPressureMonitor playbackPressureMonitor) {
        this.playbackPressureMonitor = playbackPressureMonitor;
        if (playbackPressureMonitor != null) {
            playbackPressureMonitor.addChangeListener(() -> {
                if (!playbackPressureMonitor.isPlaybackBusy() && !dormant.get()) {
                    scheduleNext(1_000L);
                }
            });
        }
    }

    @Autowired(required = false)
    void setTaskScheduler(@Qualifier("taskScheduler") TaskScheduler taskScheduler) {
        this.taskScheduler = taskScheduler;
    }

    @Autowired(required = false)
    void setTiming(@Value("${app.artist-avatar.recrop-interval-ms:5000}") long recropIntervalMs,
                   @Value("${app.artist-avatar.recrop-initial-delay-ms:20000}") long initialDelayMs) {
        this.recropIntervalMs = Math.max(1_000L, recropIntervalMs);
        this.initialDelayMs = Math.max(1_000L, initialDelayMs);
    }

    @EventListener(ApplicationReadyEvent.class)
    void startAfterReady() {
        scheduleNext(initialDelayMs);
    }

    @PreDestroy
    void shutdown() {
        shuttingDown = true;
        ScheduledFuture<?> current = this.pendingRun;
        this.pendingRun = null;
        if (current != null && !current.isDone()) {
            current.cancel(false);
        }
        nextScheduled.set(false);
    }

    public void wake() {
        dormant.set(false);
        scheduleNext(recropIntervalMs);
    }

    private void scheduleNext(long delayMs) {
        TaskScheduler scheduler = this.taskScheduler;
        if (shuttingDown || scheduler == null || dormant.get()
                || !nextScheduled.compareAndSet(false, true)) return;
        try {
            pendingRun = scheduler.schedule(() -> {
                nextScheduled.set(false);
                scheduledRecrop();
            }, Instant.now().plusMillis(Math.max(1_000L, delayMs)));
        } catch (RuntimeException rejected) {
            nextScheduled.set(false);
        }
    }

    void scheduledRecrop() {
        if (dormant.get() || shuttingDown) {
            return;
        }
        processNextBatch();
        if (!dormant.get() && !isPlaybackBusy()) {
            scheduleNext(recropIntervalMs);
        }
    }

    public int processNextBatch() {
        if (shuttingDown || normalizer == null || props == null || props.getArtistAvatar() == null
                || !props.getArtistAvatar().isRecropEnabled()) {
            return 0;
        }
        if (isPlaybackBusy() || assets == null || !assets.isCacheStorageAvailable()) {
            return 0;
        }
        if (!running.compareAndSet(false, true)) {
            return 0;
        }
        try {
            int batchSize = props.getArtistAvatar().getRecropBatchSize();
            int fetchLimit = unreadableKeysInSession.isEmpty()
                    ? batchSize
                    : Math.min(200, batchSize + unreadableKeysInSession.size());
            List<ArtistProfileService.Profile> candidates = profiles.findPendingRecropProfiles(fetchLimit, CURRENT_CROP_VERSION);
            if (candidates == null || candidates.isEmpty()) {
                dormant.set(true);
                return 0;
            }
            int updatedCount = 0;
            int attemptedCount = 0;
            for (ArtistProfileService.Profile profile : candidates) {
                if (shuttingDown || Thread.currentThread().isInterrupted() || isPlaybackBusy()) {
                    break;
                }
                if (profile != null && profile.artistKey() != null
                        && unreadableKeysInSession.contains(profile.artistKey())) {
                    continue;
                }
                if (recropOne(profile)) {
                    updatedCount++;
                }
                attemptedCount++;
                if (attemptedCount >= batchSize) {
                    break;
                }
            }
            if (attemptedCount == 0 && candidates.size() < fetchLimit) {
                dormant.set(true);
            }
            if (updatedCount > 0) {
                log.info("后台已完成 {} 位既有歌手头像的人脸居中重整", updatedCount);
            }
            return updatedCount;
        } catch (Exception failure) {
            log.debug("既有歌手头像人脸重整本轮跳过：{}", failure.getMessage());
            return 0;
        } finally {
            running.set(false);
        }
    }

    boolean recropOne(ArtistProfileService.Profile profile) {
        if (profile == null || profile.artistKey() == null || profile.avatarPath() == null) {
            return false;
        }
        String oldPath = profile.avatarPath();
        byte[] raw = assets.readReadableCacheBytes(oldPath).orElse(null);
        if (raw == null || raw.length == 0) {
            if (unreadableKeysInSession.size() < 2000) {
                unreadableKeysInSession.add(profile.artistKey());
            }
            return false;
        }
        unreadableKeysInSession.remove(profile.artistKey());
        byte[] cropped;
        try {
            cropped = normalizer.normalizeAvatar(raw);
        } catch (ApiException invalidImage) {
            if ("IMAGE_BUSY".equals(invalidImage.getCode())) {
                return false;
            }
            // Corrupt/unsupported historical cache file: mark processed so we don't spin infinitely.
            profiles.markAvatarCropVersionIfUnchanged(profile.artistKey(), oldPath, CURRENT_CROP_VERSION);
            return false;
        }
        if (cropped == null || cropped.length == 0) {
            return false;
        }

        String targetKey = profile.artistKey() + ":recrop" + CURRENT_CROP_VERSION;
        String newPath;
        try {
            newPath = assets.writeArtistCoverReplacing(targetKey, cropped, "jpg", oldPath);
        } catch (ApiException fullOrInvalid) {
            log.debug("重整写回缓存跳过（{}）：{}", profile.artistKey(), fullOrInvalid.getMessage());
            return false;
        }

        boolean committed = profiles.markAvatarRecropped(
                profile.artistKey(), oldPath, newPath, CURRENT_CROP_VERSION);
        if (committed) {
            if (!newPath.equals(oldPath) && profiles.countProfilesUsingAvatarPath(oldPath) == 0L) {
                assets.deleteReadableCache(oldPath);
            }
            return true;
        }
        if (!newPath.equals(oldPath)) {
            assets.deleteReadableCache(newPath);
        }
        return false;
    }

    private boolean isPlaybackBusy() {
        return playbackPressureMonitor != null && playbackPressureMonitor.isPlaybackBusy();
    }
}
