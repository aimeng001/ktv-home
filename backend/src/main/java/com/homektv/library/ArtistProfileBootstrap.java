package com.homektv.library;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;

/** Runs the one-time legacy profile backfill off the application startup path. */
@Component
public class ArtistProfileBootstrap {
    private static final Logger log = LoggerFactory.getLogger(ArtistProfileBootstrap.class);
    private final ArtistProfileService profiles;
    private final LocalAvatarResolver localAvatarResolver;
    private final ArtistCreditReconciliationService creditReconciliation;
    private final ArtistAvatarJobService avatarJobs;
    private final Executor executor;
    private final ArtistDirectoryProjectionService directoryProjection;
    private final ArtistGenderDictionaryService genderDictionary;
    private final ArtistGenderMatcher genderMatcher;
    private AssetWriter assetWriter;
    private RuntimeBootstrapWatermarkStore watermarkStore;
    private TaskScheduler taskScheduler;
    private final AtomicBoolean refreshRequested = new AtomicBoolean(false);
    private final AtomicBoolean refreshForce = new AtomicBoolean(false);
    private final AtomicBoolean refreshRunning = new AtomicBoolean(false);
    private final AtomicBoolean retryScheduled = new AtomicBoolean(false);
    private volatile ScheduledFuture<?> pendingRetry;
    private volatile boolean creditsReconciledInSession = false;

    public ArtistProfileBootstrap(ArtistProfileService profiles, LocalAvatarResolver localAvatarResolver,
                                  ArtistCreditReconciliationService creditReconciliation,
                                  ArtistAvatarJobService avatarJobs,
                                  @org.springframework.beans.factory.annotation.Qualifier("artistProfileExecutor")
                                  Executor executor) {
        this(profiles, localAvatarResolver, creditReconciliation, avatarJobs, executor, null, null, null);
    }

    public ArtistProfileBootstrap(ArtistProfileService profiles, LocalAvatarResolver localAvatarResolver,
                                  ArtistCreditReconciliationService creditReconciliation,
                                  ArtistAvatarJobService avatarJobs,
                                  @org.springframework.beans.factory.annotation.Qualifier("artistProfileExecutor")
                                  Executor executor,
                                  ArtistDirectoryProjectionService directoryProjection) {
        this(profiles, localAvatarResolver, creditReconciliation, avatarJobs, executor,
                directoryProjection, null, null);
    }
    @org.springframework.beans.factory.annotation.Autowired
    public ArtistProfileBootstrap(ArtistProfileService profiles, LocalAvatarResolver localAvatarResolver,
                                  ArtistCreditReconciliationService creditReconciliation,
                                  ArtistAvatarJobService avatarJobs,
                                  @org.springframework.beans.factory.annotation.Qualifier("artistProfileExecutor")
                                  Executor executor,
                                  ArtistDirectoryProjectionService directoryProjection,
                                  ArtistGenderDictionaryService genderDictionary,
                                  ArtistGenderMatcher genderMatcher) {
        this.profiles = profiles;
        this.localAvatarResolver = localAvatarResolver;
        this.creditReconciliation = creditReconciliation;
        this.avatarJobs = avatarJobs;
        this.executor = executor;
        this.directoryProjection = directoryProjection;
        this.genderDictionary = genderDictionary;
        this.genderMatcher = genderMatcher;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAssetWriter(AssetWriter assetWriter) {
        this.assetWriter = assetWriter;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setWatermarkStore(RuntimeBootstrapWatermarkStore watermarkStore) {
        this.watermarkStore = watermarkStore;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTaskScheduler(@org.springframework.beans.factory.annotation.Qualifier("taskScheduler") TaskScheduler taskScheduler) {
        this.taskScheduler = taskScheduler;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void backfill() {
        if (isStartupBackfillUpToDate()) {
            log.info("artist profile backfill skipped: persistent watermark matches current library scan epoch");
            return;
        }
        requestRefresh(false);
    }

    /** Reconciles profiles after a scan without delaying the scan response. */
    public void refreshAfterScan() {
        requestRefresh(true);
    }

    private boolean isStartupBackfillUpToDate() {
        RuntimeBootstrapWatermarkStore store = this.watermarkStore;
        if (store == null) return false;
        try {
            return store.isUpToDate(RuntimeBootstrapWatermarkStore.ARTIST_PROFILE_BOOTSTRAP)
                    && store.isCompleted(RuntimeBootstrapWatermarkStore.ARTIST_CREDITS_RECONCILED);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private void requestRefresh(boolean force) {
        if (force) refreshForce.set(true);
        refreshRequested.set(true);
        submitIfPossible();
    }

    private void submitIfPossible() {
        if (!refreshRequested.get() || !refreshRunning.compareAndSet(false, true)) return;
        try {
            AtomicBoolean completed = new AtomicBoolean(true);
            executor.execute(() -> {
                try {
                    if (refreshRequested.getAndSet(false)) {
                        boolean force = refreshForce.getAndSet(false);
                        completed.set(refreshNow(force));
                    }
                } finally {
                    refreshRunning.set(false);
                    if (completed.get() && refreshRequested.get()) {
                        submitIfPossible();
                    } else if (!completed.get()) {
                        scheduleOneShotRetry();
                    }
                }
            });
        } catch (RejectedExecutionException failure) {
            refreshRunning.set(false);
            log.debug("artist profile refresh queued for one-shot retry: {}", failure.getMessage());
            scheduleOneShotRetry();
        }
    }

    private void scheduleOneShotRetry() {
        TaskScheduler scheduler = this.taskScheduler;
        if (scheduler == null || !retryScheduled.compareAndSet(false, true)) return;
        try {
            pendingRetry = scheduler.schedule(() -> {
                retryScheduled.set(false);
                retryRejectedRefresh();
            }, Instant.now().plusSeconds(60));
        } catch (RuntimeException rejected) {
            retryScheduled.set(false);
            log.debug("artist profile one-shot retry could not be scheduled: {}", rejected.getMessage());
        }
    }

    void retryRejectedRefresh() {
        ScheduledFuture<?> current = this.pendingRetry;
        this.pendingRetry = null;
        if (current != null && !current.isDone()) {
            current.cancel(false);
        }
        retryScheduled.set(false);
        submitIfPossible();
    }

    private boolean refreshNow(boolean force) {
        RuntimeBootstrapWatermarkStore store = this.watermarkStore;
        boolean skipProfileScan = !force && store != null
                && safeIsUpToDate(store, RuntimeBootstrapWatermarkStore.ARTIST_PROFILE_BOOTSTRAP);
        if (!skipProfileScan) {
            try {
                profiles.pruneObsoleteCombinedProfiles();
                int count = profiles.backfillFromSongs();
                int classified = 0;
                if (genderDictionary != null && genderMatcher != null) {
                    genderDictionary.seedBuiltin();
                    classified = genderMatcher.applyDictionary();
                }
                int matched = localAvatarResolver.resolveAllCandidates(false);
                if (assetWriter != null) {
                    profiles.requeueSuspectNeteasePlaceholders(assetWriter, 200);
                }
                avatarJobs.enqueuePendingProfilesAfterCommit();
                if (directoryProjection != null) directoryProjection.refresh();
                if (store != null) {
                    store.markCurrent(RuntimeBootstrapWatermarkStore.ARTIST_PROFILE_BOOTSTRAP);
                }
                log.info("artist profile backfill completed: {} source names, {} database classifications, {} local avatars resolved",
                        count, classified, matched);
                if (assetWriter != null) {
                    var summary = profiles.avatarProgressSummary();
                    log.info("[Persistence] dataRoot={}, artistCoversDirReady={}, artistsTotal={}, avatarsReady={}, avatarsPending={}, avatarJobsQueued={}, reclaimedLocalOrCached={}",
                            assetWriter.dataRootForCleanup(),
                            assetWriter.isArtistCoverDirectoryPresentAndNonEmpty(),
                            summary.getOrDefault("totalArtists", 0L),
                            summary.getOrDefault("readyCount", 0L),
                            summary.getOrDefault("pendingCount", 0L),
                            summary.getOrDefault("queuedJobs", 0L),
                            matched);
                }
            } catch (RuntimeException failure) {
                if (force) refreshForce.set(true);
                refreshRequested.set(true);
                log.warn("artist profile backfill did not complete: {}", failure.getMessage());
                return false;
            }
        }

        boolean creditsCompleted = reconcileCreditsOnce();
        if (!creditsCompleted) refreshRequested.set(true);
        return creditsCompleted;
    }

    private boolean safeIsUpToDate(RuntimeBootstrapWatermarkStore store, String key) {
        try {
            return store.isUpToDate(key);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean reconcileCreditsOnce() {
        if (creditsReconciledInSession) return true;
        RuntimeBootstrapWatermarkStore store = this.watermarkStore;
        if (store != null) {
            try {
                if (store.isCompleted(RuntimeBootstrapWatermarkStore.ARTIST_CREDITS_RECONCILED)) {
                    creditsReconciledInSession = true;
                    return true;
                }
            } catch (RuntimeException ignored) {
                // Fall through and run reconciliation.
            }
        }
        try {
            int processed = creditReconciliation.reconcileValidSongs();
            creditsReconciledInSession = true;
            if (store != null) {
                store.markCurrent(RuntimeBootstrapWatermarkStore.ARTIST_CREDITS_RECONCILED);
            }
            log.info("artist credit reconciliation completed: {} valid songs", processed);
            return true;
        } catch (RuntimeException failure) {
            // Keep the flag false so the next post-scan/retry refresh can
            // retry after a transient database or migration failure.
            log.warn("artist credit reconciliation did not complete: {}", failure.getMessage());
            return false;
        }
    }
}
