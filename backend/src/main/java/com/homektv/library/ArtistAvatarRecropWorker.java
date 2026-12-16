package com.homektv.library;

import com.homektv.common.ApiException;
import com.homektv.config.AppProperties;
import com.homektv.musicsource.CoverImageNormalizer;
import com.homektv.resource.PlaybackPressureMonitor;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
    private final Set<String> unreadableKeysInSession = ConcurrentHashMap.newKeySet();
    private volatile PlaybackPressureMonitor playbackPressureMonitor;
    private volatile boolean shuttingDown = false;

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
    }

    @PreDestroy
    void shutdown() {
        shuttingDown = true;
    }

    @Scheduled(
            fixedDelayString = "${app.artist-avatar.recrop-interval-ms:5000}",
            initialDelayString = "${app.artist-avatar.recrop-initial-delay-ms:20000}"
    )
    void scheduledRecrop() {
        processNextBatch();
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
