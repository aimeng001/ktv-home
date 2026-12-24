package com.homektv.library;

import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

class ArtistProfileBootstrapTest {

    @Test
    void scanRefreshAppliesOfflineGenderDictionaryBeforeAvatarQueue() {
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        LocalAvatarResolver localAvatarResolver = mock(LocalAvatarResolver.class);
        ArtistCreditReconciliationService credits = mock(ArtistCreditReconciliationService.class);
        ArtistAvatarJobService avatarJobs = mock(ArtistAvatarJobService.class);
        ArtistDirectoryProjectionService projection = mock(ArtistDirectoryProjectionService.class);
        ArtistGenderDictionaryService dictionary = mock(ArtistGenderDictionaryService.class);
        ArtistGenderMatcher matcher = mock(ArtistGenderMatcher.class);
        when(credits.reconcileValidSongs()).thenReturn(1);
        when(profiles.backfillFromSongs()).thenReturn(2);
        when(localAvatarResolver.resolveAllCandidates(false)).thenReturn(3);
        when(matcher.applyDictionary()).thenReturn(4);

        ArtistProfileBootstrap bootstrap = new ArtistProfileBootstrap(
                profiles, localAvatarResolver, credits, avatarJobs, Runnable::run,
                projection, dictionary, matcher);
        bootstrap.refreshAfterScan();

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(
                profiles, dictionary, matcher, localAvatarResolver, avatarJobs, projection);
        order.verify(profiles).backfillFromSongs();
        order.verify(dictionary).seedBuiltin();
        order.verify(matcher).applyDictionary();
        order.verify(localAvatarResolver).resolveAllCandidates(false);
        order.verify(avatarJobs).enqueuePendingProfilesAfterCommit();
        order.verify(projection).refresh();
    }

    @Test
    void startupBackfillRepairsCreditsBeforeBuildingProfilesAndResolvesLocalAvatars() {
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        LocalAvatarResolver localAvatarResolver = mock(LocalAvatarResolver.class);
        ArtistCreditReconciliationService credits = mock(ArtistCreditReconciliationService.class);
        ArtistAvatarJobService avatarJobs = mock(ArtistAvatarJobService.class);
        when(credits.reconcileValidSongs()).thenReturn(42);
        when(localAvatarResolver.resolveAllCandidates(false)).thenReturn(5);

        ArtistProfileBootstrap bootstrap = new ArtistProfileBootstrap(
                profiles, localAvatarResolver, credits, avatarJobs, Runnable::run);
        bootstrap.backfill();
        bootstrap.refreshAfterScan();

        verify(credits, times(1)).reconcileValidSongs();
        verify(profiles, times(2)).backfillFromSongs();
        verify(localAvatarResolver, times(2)).resolveAllCandidates(false);
        verify(avatarJobs, times(2)).enqueuePendingProfilesAfterCommit();
    }

    @Test
    void failedCreditRepairIsRetriedByTheNextRefresh() {
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        LocalAvatarResolver localAvatarResolver = mock(LocalAvatarResolver.class);
        ArtistCreditReconciliationService credits = mock(ArtistCreditReconciliationService.class);
        ArtistAvatarJobService avatarJobs = mock(ArtistAvatarJobService.class);
        when(credits.reconcileValidSongs())
                .thenThrow(new IllegalStateException("database unavailable"))
                .thenReturn(3);

        ArtistProfileBootstrap bootstrap = new ArtistProfileBootstrap(
                profiles, localAvatarResolver, credits, avatarJobs, Runnable::run);
        bootstrap.backfill();
        bootstrap.refreshAfterScan();

        verify(credits, times(2)).reconcileValidSongs();
    }

    @Test
    void rejectedRefreshRemainsRequestedUntilTheCompensationAttemptCanRun() {
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        LocalAvatarResolver localAvatarResolver = mock(LocalAvatarResolver.class);
        ArtistCreditReconciliationService credits = mock(ArtistCreditReconciliationService.class);
        ArtistAvatarJobService avatarJobs = mock(ArtistAvatarJobService.class);
        AtomicBoolean reject = new AtomicBoolean(true);
        Executor executor = command -> {
            if (reject.getAndSet(false)) throw new RejectedExecutionException("queue full");
            command.run();
        };

        ArtistProfileBootstrap bootstrap = new ArtistProfileBootstrap(
                profiles, localAvatarResolver, credits, avatarJobs, executor);
        bootstrap.backfill();
        bootstrap.retryRejectedRefresh();

        verify(profiles).backfillFromSongs();
        verify(localAvatarResolver).resolveAllCandidates(false);
        verify(avatarJobs).enqueuePendingProfilesAfterCommit();
    }

    @Test
    void transientRefreshFailureRemainsRequestedForScheduledCompensation() {
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        LocalAvatarResolver localAvatarResolver = mock(LocalAvatarResolver.class);
        ArtistCreditReconciliationService credits = mock(ArtistCreditReconciliationService.class);
        ArtistAvatarJobService avatarJobs = mock(ArtistAvatarJobService.class);
        when(profiles.backfillFromSongs())
                .thenThrow(new IllegalStateException("database unavailable"))
                .thenReturn(1);

        ArtistProfileBootstrap bootstrap = new ArtistProfileBootstrap(
                profiles, localAvatarResolver, credits, avatarJobs, Runnable::run);
        bootstrap.backfill();
        bootstrap.retryRejectedRefresh();

        verify(profiles, times(2)).backfillFromSongs();
        verify(avatarJobs).enqueuePendingProfilesAfterCommit();
    }

    @Test
    void startupSkipsFullRefreshWhenPersistentWatermarksAreCurrent() {
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        LocalAvatarResolver localAvatarResolver = mock(LocalAvatarResolver.class);
        ArtistCreditReconciliationService credits = mock(ArtistCreditReconciliationService.class);
        ArtistAvatarJobService avatarJobs = mock(ArtistAvatarJobService.class);
        ArtistDirectoryProjectionService projection = mock(ArtistDirectoryProjectionService.class);
        RuntimeBootstrapWatermarkStore watermarkStore = mock(RuntimeBootstrapWatermarkStore.class);
        when(watermarkStore.isUpToDate(RuntimeBootstrapWatermarkStore.ARTIST_PROFILE_BOOTSTRAP)).thenReturn(true);
        when(watermarkStore.isCompleted(RuntimeBootstrapWatermarkStore.ARTIST_CREDITS_RECONCILED)).thenReturn(true);

        ArtistProfileBootstrap bootstrap = new ArtistProfileBootstrap(
                profiles, localAvatarResolver, credits, avatarJobs, Runnable::run, projection, null, null);
        bootstrap.setWatermarkStore(watermarkStore);
        bootstrap.backfill();

        verify(profiles, times(0)).backfillFromSongs();
        verify(credits, times(0)).reconcileValidSongs();
        verify(localAvatarResolver, times(0)).resolveAllCandidates(false);
        verify(projection, times(0)).refresh();

        bootstrap.refreshAfterScan();
        verify(profiles, times(1)).backfillFromSongs();
        verify(localAvatarResolver, times(1)).resolveAllCandidates(false);
        verify(projection, times(1)).refresh();
        verify(credits, times(0)).reconcileValidSongs();
        verify(watermarkStore).markCurrent(RuntimeBootstrapWatermarkStore.ARTIST_PROFILE_BOOTSTRAP);
    }
}
