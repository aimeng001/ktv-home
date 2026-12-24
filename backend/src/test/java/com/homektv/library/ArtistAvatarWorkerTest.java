package com.homektv.library;

import com.homektv.musicsource.ExternalCoverService;
import com.homektv.musicsource.ExternalArtist;
import com.homektv.musicsource.ArtistMetadataProvider;
import com.homektv.musicsource.MusicProvider;
import com.homektv.musicsource.MusicSourceConfig;
import com.homektv.musicsource.MusicSourceConfigService;
import com.homektv.musicsource.MusicSourceException;
import com.homektv.musicsource.ProviderHttpException;
import com.homektv.musicsource.ProviderRateLimitedException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.dao.DataAccessResourceFailureException;

import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ArtistAvatarWorkerTest {

    private static AssetWriter readyAssetWriter() {
        AssetWriter assets = org.mockito.Mockito.mock(AssetWriter.class);
        when(assets.hasArtistCoverCapacity(org.mockito.ArgumentMatchers.anyLong())).thenReturn(true);
        return assets;
    }

    @Test
    void configurationRetryCanDiscoverAllUnresolvedProfilesWithinTheSafetyCap() {
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        when(profiles.unresolvedAvatarKeys(10_000)).thenReturn(List.of("zhoujielun"));
        ArtistAvatarWorker worker = new ArtistAvatarWorker(
                mock(JdbcTemplate.class), profiles, mock(MusicSourceConfigService.class),
                mock(ExternalCoverService.class), readyAssetWriter(), List.of(), Runnable::run);

        assertThat(worker.unresolvedKeys()).containsExactly("zhoujielun");
        verify(profiles).unresolvedAvatarKeys(10_000);
    }

    @Test
    void automaticScanUsesTheLargeBoundedPendingProfilePage() {
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        when(profiles.pendingAvatarKeys(10_000)).thenReturn(List.of("zhoujielun"));
        ArtistAvatarWorker worker = new ArtistAvatarWorker(
                mock(JdbcTemplate.class), profiles, mock(MusicSourceConfigService.class),
                mock(ExternalCoverService.class), readyAssetWriter(), List.of(), Runnable::run);

        assertThat(worker.pendingKeys()).containsExactly("zhoujielun");
        verify(profiles).pendingAvatarKeys(10_000);
    }

    @Test
    void marksProfileSkippedWhenSelectedProviderHasNoArtistAvatarAdapter() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        MusicSourceConfigService config = mock(MusicSourceConfigService.class);
        ExternalCoverService covers = mock(ExternalCoverService.class);
        ResultSet row = mock(ResultSet.class);
        when(row.getLong("id")).thenReturn(1L);
        when(row.getString("artist_key")).thenReturn("zhoujielun");
        when(row.getString("provider")).thenReturn("KUGOU");
        when(row.getString("claim_token")).thenReturn("lease-token");
        when(profiles.find("zhoujielun")).thenReturn(Optional.of(new ArtistProfileService.Profile(
                "zhoujielun", "周杰伦", "PERSON", null, null, null, "PENDING")));
        when(config.getConfig()).thenReturn(new MusicSourceConfig(
                true, Set.of(MusicProvider.KUGOU), 20, 5, 6, 1, 1500, 0.95));
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        AtomicInteger claimCount = new AtomicInteger();
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class)))
                .thenAnswer(invocation -> {
                    RowMapper<Object> mapper = invocation.getArgument(1);
                    return claimCount.getAndIncrement() == 0
                            ? List.of(mapper.mapRow(row, 0)) : List.of();
                });

        ArtistAvatarWorker worker = new ArtistAvatarWorker(
                jdbc, profiles, config, covers, readyAssetWriter(), List.of(), Runnable::run);

        worker.process();

        verify(profiles).markAvatarStatusIfClaimed(eq("zhoujielun"), eq("AUTO_INITIAL"),
                org.mockito.ArgumentMatchers.contains("暂不支持"), eq(1L), eq("lease-token"));
        assertThat(claimCount).hasValue(2);
    }

    @Test
    void reclaimsExpiredProcessingJobAndFinishesOnlyWithItsLeaseToken() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        ExternalCoverService covers = mock(ExternalCoverService.class);
        AssetWriter assets = readyAssetWriter();
        ResultSet row = mock(ResultSet.class);
        when(row.getLong("id")).thenReturn(7L);
        when(row.getString("artist_key")).thenReturn("zhoujielun");
        when(row.getString("provider")).thenReturn("QQ");
        when(row.getString("claim_token")).thenReturn("lease-token");
        when(profiles.find("zhoujielun")).thenReturn(Optional.of(new ArtistProfileService.Profile(
                "zhoujielun", "周杰伦", "PERSON", "artist-covers/avatar.jpg", "QQ", "1", "READY")));
        when(assets.isReadableCache("artist-covers/avatar.jpg")).thenReturn(true);
        AtomicInteger claimCount = new AtomicInteger();
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class)))
                .thenAnswer(invocation -> {
                    RowMapper<Object> mapper = invocation.getArgument(1);
                    return claimCount.getAndIncrement() == 0
                            ? List.of(mapper.mapRow(row, 0)) : List.of();
                });
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        ArtistAvatarWorker worker = new ArtistAvatarWorker(
                jdbc, profiles, mock(MusicSourceConfigService.class), covers, assets, List.of(), Runnable::run);

        worker.process();

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc, org.mockito.Mockito.atLeastOnce()).update(sql.capture(), any(Object[].class));
        assertThat(sql.getAllValues()).anyMatch(value -> value.contains("claim_token=?"));
        verify(assets).isReadableCache("artist-covers/avatar.jpg");
        assertThat(claimCount).hasValue(2);
    }

    @Test
    void missingCachedAvatarIsRequeuedInsteadOfBeingMarkedAsComplete() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        MusicSourceConfigService config = mock(MusicSourceConfigService.class);
        AssetWriter assets = readyAssetWriter();
        ResultSet row = claimRow("zhoujielun", "QQ", "lease-token");
        when(profiles.find("zhoujielun")).thenReturn(Optional.of(new ArtistProfileService.Profile(
                "zhoujielun", "周杰伦", "PERSON", "artist-covers/missing.jpg", "QQ", "1", "READY")));
        when(assets.isReadableCache("artist-covers/missing.jpg")).thenReturn(false);
        when(config.getConfig()).thenReturn(MusicSourceConfig.defaults());
        stubOneClaimThenEmpty(jdbc, row);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        new ArtistAvatarWorker(jdbc, profiles, config, mock(ExternalCoverService.class), assets,
                List.of(), Runnable::run).process();

        verify(profiles).markAvatarStatusIfClaimed(eq("zhoujielun"), eq("RETRY"),
                org.mockito.ArgumentMatchers.contains("缓存头像不存在"), eq(1L), eq("lease-token"));
    }

    @Test
    void staleWorkerResultUsesAUniqueCacheKeyAndIsDiscardedWhenClaimIsLost() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        MusicSourceConfigService config = mock(MusicSourceConfigService.class);
        ExternalCoverService covers = mock(ExternalCoverService.class);
        AssetWriter assets = readyAssetWriter();
        ArtistMetadataProvider provider = mock(ArtistMetadataProvider.class);
        ResultSet row = claimRow("zhoujielun", "QQ", "lease-token");
        when(profiles.find("zhoujielun")).thenReturn(Optional.of(new ArtistProfileService.Profile(
                "zhoujielun", "周杰伦", "PERSON", null, null, null, "PENDING")));
        when(config.getConfig()).thenReturn(new MusicSourceConfig(
                true, Set.of(MusicProvider.QQ), 20, 5, 6, 1, 1500, 0.95));
        when(provider.provider()).thenReturn(MusicProvider.QQ);
        when(provider.search(eq("周杰伦"), eq(5), any())).thenReturn(List.of(
                new ExternalArtist(MusicProvider.QQ, "1", "周杰伦", List.of(), "https://y.gtimg.cn/1.jpg")));
        when(assets.hasArtistCoverCapacity(any(Long.TYPE))).thenReturn(true);
        when(covers.downloadArtistAvatar(eq(MusicProvider.QQ), eq("https://y.gtimg.cn/1.jpg"),
                eq("zhoujielun:lease-token"), any())).thenReturn("artist-covers/stale.jpg");
        when(profiles.markAvatarReadyIfClaimed("zhoujielun", "QQ", "1", "artist-covers/stale.jpg",
                1L, "lease-token")).thenReturn(false);
        stubOneClaimThenEmpty(jdbc, row);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        new ArtistAvatarWorker(jdbc, profiles, config, covers, assets, List.of(provider), Runnable::run).process();

        verify(assets).deleteReadableCache("artist-covers/stale.jpg");
        verify(profiles).markAvatarReadyIfClaimed("zhoujielun", "QQ", "1", "artist-covers/stale.jpg",
                1L, "lease-token");
    }

    @Test
    void databaseFailureAfterAvatarDownloadCleansTheUncommittedCache() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        MusicSourceConfigService config = mock(MusicSourceConfigService.class);
        ExternalCoverService covers = mock(ExternalCoverService.class);
        AssetWriter assets = readyAssetWriter();
        ArtistMetadataProvider provider = mock(ArtistMetadataProvider.class);
        ResultSet row = claimRow("zhoujielun", "QQ", "lease-token");
        when(profiles.find("zhoujielun")).thenReturn(Optional.of(new ArtistProfileService.Profile(
                "zhoujielun", "周杰伦", "PERSON", null, null, null, "PENDING")));
        when(config.getConfig()).thenReturn(new MusicSourceConfig(
                true, Set.of(MusicProvider.QQ), 20, 5, 6, 1, 1500, 0.95));
        when(provider.provider()).thenReturn(MusicProvider.QQ);
        when(provider.search(eq("周杰伦"), eq(5), any())).thenReturn(List.of(
                new ExternalArtist(MusicProvider.QQ, "1", "周杰伦", List.of(), "https://y.gtimg.cn/1.jpg")));
        when(assets.hasArtistCoverCapacity(any(Long.TYPE))).thenReturn(true);
        when(covers.downloadArtistAvatar(eq(MusicProvider.QQ), eq("https://y.gtimg.cn/1.jpg"),
                eq("zhoujielun:lease-token"), any())).thenReturn("artist-covers/uncommitted.jpg");
        when(profiles.markAvatarReadyIfClaimed("zhoujielun", "QQ", "1", "artist-covers/uncommitted.jpg",
                1L, "lease-token")).thenThrow(new DataAccessResourceFailureException("database unavailable"));
        stubOneClaimThenEmpty(jdbc, row);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        new ArtistAvatarWorker(jdbc, profiles, config, covers, assets, List.of(provider), Runnable::run).process();

        verify(assets).deleteReadableCache("artist-covers/uncommitted.jpg");
    }

    @Test
    void oneWorkerRunContinuesAfterOneBoundedBatch() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        ResultSet row = claimRow("zhoujielun", "QQ", "lease-token");
        AtomicInteger claimCount = new AtomicInteger();
        when(profiles.find("zhoujielun")).thenReturn(Optional.empty());
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class)))
                .thenAnswer(invocation -> {
                    RowMapper<Object> mapper = invocation.getArgument(1);
                    return claimCount.incrementAndGet() <= 101 ? List.of(mapper.mapRow(row, 0)) : List.of();
                });
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        new ArtistAvatarWorker(jdbc, profiles, mock(MusicSourceConfigService.class),
                mock(ExternalCoverService.class), readyAssetWriter(), List.of(), Runnable::run).process();

        assertThat(claimCount).hasValue(102);
    }

    @Test
    void profileDatabaseFailureIsDeferredInsteadOfBeingConvertedToMissingProfile() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        ResultSet row = claimRow("zhoujielun", "QQ", "lease-token");
        when(profiles.find("zhoujielun"))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));
        stubOneClaimThenEmpty(jdbc, row);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        ArtistAvatarWorker worker = new ArtistAvatarWorker(
                jdbc, profiles, mock(MusicSourceConfigService.class), mock(ExternalCoverService.class),
                readyAssetWriter(), List.of(), Runnable::run);

        assertThatCode(worker::process).doesNotThrowAnyException();
        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc, org.mockito.Mockito.atLeastOnce()).update(sql.capture(), any(Object[].class));
        assertThat(sql.getAllValues()).anyMatch(value -> value.contains("status=CASE")
                && value.contains("'PENDING'") && value.contains("'FAILED'"));
    }

    @Test
    void providerCooldownDefersWithoutIncreasingRetryAttempts() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        MusicSourceConfigService config = mock(MusicSourceConfigService.class);
        ExternalCoverService covers = mock(ExternalCoverService.class);
        AssetWriter assets = readyAssetWriter();
        ArtistMetadataProvider provider = mock(ArtistMetadataProvider.class);
        ResultSet row = claimRow("zhoujielun", "QQ", "lease-token");
        when(profiles.find("zhoujielun")).thenReturn(Optional.of(new ArtistProfileService.Profile(
                "zhoujielun", "周杰伦", "PERSON", null, null, null, "PENDING")));
        when(config.getConfig()).thenReturn(new MusicSourceConfig(
                true, Set.of(MusicProvider.QQ), 20, 5, 6, 1, 1500, 0.95));
        when(provider.provider()).thenReturn(MusicProvider.QQ);
        when(provider.search(eq("周杰伦"), eq(5), any())).thenReturn(List.of(
                new ExternalArtist(MusicProvider.QQ, "1", "周杰伦", List.of(), "https://y.gtimg.cn/1.jpg")));
        when(assets.hasArtistCoverCapacity(any(Long.TYPE))).thenReturn(true);
        when(covers.downloadArtistAvatar(eq(MusicProvider.QQ), eq("https://y.gtimg.cn/1.jpg"),
                eq("zhoujielun:lease-token"), any()))
                .thenThrow(new ProviderRateLimitedException(MusicProvider.QQ,
                        java.time.Instant.parse("2026-09-17T02:00:00Z")));
        stubOneClaimThenEmpty(jdbc, row);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        new ArtistAvatarWorker(jdbc, profiles, config, covers, assets, List.of(provider), Runnable::run).process();

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc, org.mockito.Mockito.atLeastOnce()).update(sql.capture(), any(Object[].class));
        assertThat(sql.getAllValues()).anyMatch(value -> value.contains("status='PENDING'")
                && !value.contains("attempts=attempts+1"));
    }

    @Test
    void retryableProviderFailureReachesAStableFailedTerminalState() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        MusicSourceConfigService config = mock(MusicSourceConfigService.class);
        ArtistMetadataProvider provider = mock(ArtistMetadataProvider.class);
        ResultSet row = claimRow("zhoujielun", "QQ", "lease-token");
        when(row.getInt("attempts")).thenReturn(7);
        when(profiles.find("zhoujielun")).thenReturn(Optional.of(new ArtistProfileService.Profile(
                "zhoujielun", "周杰伦", "PERSON", null, null, null, "PENDING")));
        when(config.getConfig()).thenReturn(new MusicSourceConfig(
                true, Set.of(MusicProvider.QQ), 20, 5, 6, 1, 1500, 0.95));
        when(provider.provider()).thenReturn(MusicProvider.QQ);
        when(provider.search(eq("周杰伦"), eq(5), any()))
                .thenThrow(new MusicSourceException(MusicProvider.QQ, "平台超时"));
        stubOneClaimThenEmpty(jdbc, row);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        new ArtistAvatarWorker(jdbc, profiles, config, mock(ExternalCoverService.class),
                readyAssetWriter(), List.of(provider), Runnable::run).process();

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc, org.mockito.Mockito.atLeastOnce()).update(sql.capture(), any(Object[].class));
        assertThat(sql.getAllValues()).anyMatch(value -> value.contains("status=CASE")
                && value.contains("'FAILED'") && value.contains("attempts=attempts+1"));
    }

    @Test
    void providerHttpRetryAfterHonorsFutureAndReplacesExpiredDeadlines() throws Exception {
        Instant future = Instant.now().plus(Duration.ofHours(2));
        OffsetDateTime scheduledFuture = processHttpFailure(0,
                new ProviderHttpException(MusicProvider.QQ, 429, future, "rate limited"));
        assertThat(scheduledFuture.toInstant()).isEqualTo(future);

        Instant beforeExpired = Instant.now();
        OffsetDateTime scheduledExpired = processHttpFailure(0,
                new ProviderHttpException(MusicProvider.QQ, 429, beforeExpired.minusSeconds(30), "rate limited"));
        assertThat(Duration.between(beforeExpired, scheduledExpired.toInstant()).toSeconds())
                .isBetween(890L, 910L);
    }

    @Test
    void rateLimitWithoutRetryAfterUsesTheAttemptBackoff() throws Exception {
        Instant before = Instant.now();

        OffsetDateTime scheduled = processHttpFailure(1,
                new ProviderHttpException(MusicProvider.QQ, 429, null, "rate limited"));

        assertThat(Duration.between(before, scheduled.toInstant()).toSeconds())
                .isBetween(890L, 910L);
    }

    @Test
    void forbiddenProviderResponseUsesASixHourCooldown() throws Exception {
        Instant before = Instant.now();

        OffsetDateTime scheduled = processHttpFailure(0,
                new ProviderHttpException(MusicProvider.QQ, 403, null, "forbidden"));

        assertThat(Duration.between(before, scheduled.toInstant()).toSeconds())
                .isBetween(21_590L, 21_610L);
    }

    @Test
    void retryableHttpFailuresUseTheBoundedBackoffForEachAttemptTier() throws Exception {
        Map<Integer, Long> backoffSeconds = Map.of(
                1, 10 * 60L,
                2, 60 * 60L,
                3, 6 * 60 * 60L,
                4, 6 * 60 * 60L);

        for (var entry : backoffSeconds.entrySet()) {
            Instant before = Instant.now();
            OffsetDateTime scheduled = processHttpFailure(entry.getKey(),
                    new ProviderHttpException(MusicProvider.QQ, 500, null, "upstream unavailable"));

            assertThat(Duration.between(before, scheduled.toInstant()).toSeconds())
                    .as("retry delay after %s previous attempts", entry.getKey())
                    .isBetween(entry.getValue() - 10, entry.getValue() + 10);
        }
    }

    private static ResultSet claimRow(String artistKey, String provider, String token) throws Exception {
        ResultSet row = mock(ResultSet.class);
        when(row.getLong("id")).thenReturn(1L);
        when(row.getString("artist_key")).thenReturn(artistKey);
        when(row.getString("provider")).thenReturn(provider);
        when(row.getString("claim_token")).thenReturn(token);
        return row;
    }

    private static void stubOneClaimThenEmpty(JdbcTemplate jdbc, ResultSet row) {
        AtomicInteger claimCount = new AtomicInteger();
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class)))
                .thenAnswer(invocation -> {
                    RowMapper<Object> mapper = invocation.getArgument(1);
                    return claimCount.getAndIncrement() == 0
                            ? List.of(mapper.mapRow(row, 0)) : List.of();
                });
    }

    private static OffsetDateTime processHttpFailure(int attempts, ProviderHttpException failure) throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        MusicSourceConfigService config = mock(MusicSourceConfigService.class);
        ArtistMetadataProvider provider = mock(ArtistMetadataProvider.class);
        ResultSet row = claimRow("zhoujielun", "QQ", "lease-token");
        when(row.getInt("attempts")).thenReturn(attempts);
        when(profiles.find("zhoujielun")).thenReturn(Optional.of(new ArtistProfileService.Profile(
                "zhoujielun", "周杰伦", "PERSON", null, null, null, "PENDING")));
        when(config.getConfig()).thenReturn(new MusicSourceConfig(
                true, Set.of(MusicProvider.QQ), 20, 5, 6, 1, 1500, 0.95));
        when(provider.provider()).thenReturn(MusicProvider.QQ);
        when(provider.search(eq("周杰伦"), eq(5), any())).thenThrow(failure);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        stubOneClaimThenEmpty(jdbc, row);

        new ArtistAvatarWorker(jdbc, profiles, config, mock(ExternalCoverService.class),
                readyAssetWriter(), List.of(provider), Runnable::run).process();

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<Object[]> arguments = org.mockito.ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(sql.capture(), arguments.capture());
        assertThat(sql.getValue()).contains("status=CASE");
        return (OffsetDateTime) arguments.getValue()[2];
    }

    @Test
    void executesFallbackJobAndSkipsRemainingPendingJobsWhenResolved() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        MusicSourceConfigService config = mock(MusicSourceConfigService.class);
        ExternalCoverService covers = mock(ExternalCoverService.class);
        AssetWriter assets = readyAssetWriter();
        com.homektv.musicsource.ArtistAvatarFallbackChain chain = mock(com.homektv.musicsource.ArtistAvatarFallbackChain.class);
        ResultSet row = claimRow("zhoujielun", "FALLBACK", "lease-token");
        when(profiles.find("zhoujielun")).thenReturn(Optional.of(new ArtistProfileService.Profile(
                "zhoujielun", "周杰伦", "PERSON", null, null, null, "PENDING")));
        when(config.getConfig()).thenReturn(new MusicSourceConfig(
                true, Set.of(MusicProvider.QQ), 20, 5, 6, 1, 5000, 0.95));
        when(chain.isEnabled()).thenReturn(true);
        when(chain.findCandidateUrls(eq("周杰伦"), any())).thenReturn(List.of("https://bkimg.cdn.bcebos.com/jay.jpg"));
        when(assets.hasArtistCoverCapacity(any(Long.TYPE))).thenReturn(true);
        when(covers.downloadFallbackArtistAvatar(eq("https://bkimg.cdn.bcebos.com/jay.jpg"),
                eq("zhoujielun:lease-token"), any())).thenReturn("artist-covers/jay.jpg");
        when(profiles.markAvatarReadyIfClaimed("zhoujielun", "WEB_FALLBACK", "bkimg.cdn.bcebos.com",
                "artist-covers/jay.jpg", 1L, "lease-token")).thenReturn(true);
        stubOneClaimThenEmpty(jdbc, row);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        ArtistAvatarWorker worker = new ArtistAvatarWorker(
                jdbc, profiles, config, covers, assets, List.of(), Runnable::run);
        worker.setFallbackChain(chain);
        worker.process();

        verify(profiles).markAvatarReadyIfClaimed("zhoujielun", "WEB_FALLBACK", "bkimg.cdn.bcebos.com",
                "artist-covers/jay.jpg", 1L, "lease-token");
        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc, org.mockito.Mockito.atLeastOnce()).update(sql.capture(), any(Object[].class));
        assertThat(sql.getAllValues()).anyMatch(s -> s.contains("status='SKIPPED'") && s.contains("id<>?"));
    }

    @Test
    void claimNextFiltersOutProvidersInCooldownOrAtDailyLimit() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        MusicSourceConfigService config = mock(MusicSourceConfigService.class);
        when(config.getConfig()).thenReturn(new MusicSourceConfig(
                true, Set.of(MusicProvider.QQ), 20, 5, 6, 1, 5000, 0.95, 300));
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class)))
                .thenReturn(List.of());

        new ArtistAvatarWorker(jdbc, profiles, config, mock(ExternalCoverService.class),
                readyAssetWriter(), List.of(), Runnable::run).process();

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class));
        assertThat(sql.getValue())
                .contains("music_provider_rate_state")
                .contains("cooldown_until")
                .contains("request_count");
    }

    @Test
    void fallbackExhaustedMarksProfileAutoInitialAndFinishesSkipped() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        MusicSourceConfigService config = mock(MusicSourceConfigService.class);
        ExternalCoverService covers = mock(ExternalCoverService.class);
        AssetWriter assets = readyAssetWriter();
        com.homektv.musicsource.ArtistAvatarFallbackChain chain = mock(com.homektv.musicsource.ArtistAvatarFallbackChain.class);
        ResultSet row = claimRow("jinxuannian", "FALLBACK", "lease-token");
        when(profiles.find("jinxuannian")).thenReturn(Optional.of(new ArtistProfileService.Profile(
                "jinxuannian", "金玄念", "PERSON", null, null, null, "PENDING")));
        when(config.getConfig()).thenReturn(new MusicSourceConfig(
                true, Set.of(MusicProvider.QQ), 20, 5, 6, 1, 5000, 0.95));
        when(chain.isEnabled()).thenReturn(true);
        when(chain.findCandidateUrls(eq("金玄念"), any())).thenReturn(List.of());
        stubOneClaimThenEmpty(jdbc, row);
        when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("SELECT COUNT(*) FROM artist_avatar_jobs"),
                eq(Integer.class), eq("jinxuannian"), eq(1L))).thenReturn(0);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        ArtistAvatarWorker worker = new ArtistAvatarWorker(
                jdbc, profiles, config, covers, assets, List.of(), Runnable::run);
        worker.setFallbackChain(chain);
        worker.process();

        verify(profiles).markAvatarStatusIfClaimed("jinxuannian", "AUTO_INITIAL", "未找到高置信度歌手头像", 1L, "lease-token");
        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<Object[]> arguments = org.mockito.ArgumentCaptor.forClass(Object[].class);
        verify(jdbc, org.mockito.Mockito.atLeastOnce()).update(sql.capture(), arguments.capture());
        assertThat(sql.getAllValues()).anyMatch(s -> s.contains("status=?") && s.contains("claim_token=?::uuid"));
    }

    @Test
    void autoJobRoutesAcrossUnblockedProvidersPersistsTriedOnMissAndFallsBackCleanly() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        MusicSourceConfigService config = mock(MusicSourceConfigService.class);
        ExternalCoverService covers = mock(ExternalCoverService.class);
        AssetWriter assets = readyAssetWriter();
        ArtistMetadataProvider netease = mock(ArtistMetadataProvider.class);
        ArtistMetadataProvider kuwo = mock(ArtistMetadataProvider.class);
        com.homektv.musicsource.ProviderRequestRateLimiter limiter = mock(com.homektv.musicsource.ProviderRequestRateLimiter.class);

        ResultSet row = claimRow("zhoujielun", "AUTO", "lease-token");
        when(profiles.find("zhoujielun")).thenReturn(Optional.of(new ArtistProfileService.Profile(
                "zhoujielun", "周杰伦", "PERSON", null, null, null, "PENDING")));
        when(config.getConfig()).thenReturn(new MusicSourceConfig(
                true, Set.of(MusicProvider.NETEASE, MusicProvider.KUWO),
                20, 5, 6, 1, 2500, 0.95));
        when(limiter.snapshotStates()).thenReturn(Map.of(
                MusicProvider.NETEASE, new com.homektv.musicsource.ProviderRequestRateLimiter.RateSnapshot(
                        true, Instant.now().minusSeconds(10), null),
                MusicProvider.KUWO, new com.homektv.musicsource.ProviderRequestRateLimiter.RateSnapshot(
                        true, Instant.now(), null)));
        when(netease.provider()).thenReturn(MusicProvider.NETEASE);
        when(kuwo.provider()).thenReturn(MusicProvider.KUWO);
        when(netease.search(eq("周杰伦"), eq(5), any())).thenReturn(List.of());
        when(kuwo.search(eq("周杰伦"), eq(5), any())).thenReturn(List.of(
                new ExternalArtist(MusicProvider.KUWO, "336", "周杰伦", List.of(), "https://img1.kuwo.cn/star/336.jpg")));
        when(assets.hasArtistCoverCapacity(any(Long.TYPE))).thenReturn(true);
        when(covers.downloadArtistAvatar(eq(MusicProvider.KUWO), eq("https://img1.kuwo.cn/star/336.jpg"),
                eq("zhoujielun:lease-token"), any())).thenReturn("artist-covers/jay.jpg");
        when(profiles.markAvatarReadyIfClaimed("zhoujielun", "KUWO", "336", "artist-covers/jay.jpg",
                1L, "lease-token")).thenReturn(true);
        stubOneClaimThenEmpty(jdbc, row);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        ArtistAvatarWorker worker = new ArtistAvatarWorker(
                jdbc, profiles, config, covers, assets, List.of(netease, kuwo), Runnable::run);
        worker.setRateLimiter(limiter);
        worker.process();

        verify(netease).search(eq("周杰伦"), eq(5), any());
        verify(kuwo).search(eq("周杰伦"), eq(5), any());
        verify(profiles).markAvatarReadyIfClaimed("zhoujielun", "KUWO", "336", "artist-covers/jay.jpg",
                1L, "lease-token");
        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc, org.mockito.Mockito.atLeastOnce()).update(sql.capture(), any(Object[].class));
        assertThat(sql.getAllValues()).anyMatch(s -> s.contains("status=?") && s.contains("claim_token=?::uuid"));
    }

    @Test
    void autoJobPersistsTriedProvidersBeforeDeferringWhenRemainingProvidersRateLimit() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        MusicSourceConfigService config = mock(MusicSourceConfigService.class);
        ExternalCoverService covers = mock(ExternalCoverService.class);
        AssetWriter assets = readyAssetWriter();
        ArtistMetadataProvider netease = mock(ArtistMetadataProvider.class);
        ArtistMetadataProvider kuwo = mock(ArtistMetadataProvider.class);
        com.homektv.musicsource.ProviderRequestRateLimiter limiter = mock(com.homektv.musicsource.ProviderRequestRateLimiter.class);

        ResultSet row = claimRow("zhoujielun", "AUTO", "lease-token");
        when(profiles.find("zhoujielun")).thenReturn(Optional.of(new ArtistProfileService.Profile(
                "zhoujielun", "周杰伦", "PERSON", null, null, null, "PENDING")));
        when(config.getConfig()).thenReturn(new MusicSourceConfig(
                true, Set.of(MusicProvider.NETEASE, MusicProvider.KUWO),
                20, 5, 6, 1, 2500, 0.95));
        Instant futureCooldown = Instant.now().plusSeconds(900);
        when(limiter.snapshotStates()).thenReturn(Map.of(
                MusicProvider.NETEASE, new com.homektv.musicsource.ProviderRequestRateLimiter.RateSnapshot(
                        true, Instant.now().minusSeconds(10), null),
                MusicProvider.KUWO, new com.homektv.musicsource.ProviderRequestRateLimiter.RateSnapshot(
                        false, futureCooldown, futureCooldown)));
        when(netease.provider()).thenReturn(MusicProvider.NETEASE);
        when(kuwo.provider()).thenReturn(MusicProvider.KUWO);
        when(netease.search(eq("周杰伦"), eq(5), any())).thenReturn(List.of());
        stubOneClaimThenEmpty(jdbc, row);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        ArtistAvatarWorker worker = new ArtistAvatarWorker(
                jdbc, profiles, config, covers, assets, List.of(netease, kuwo), Runnable::run);
        worker.setRateLimiter(limiter);
        worker.process();

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc, org.mockito.Mockito.atLeastOnce()).update(sql.capture(), any(Object[].class));
        assertThat(sql.getAllValues()).anyMatch(s -> s.contains("tried_providers=?"));
        assertThat(sql.getAllValues()).anyMatch(s -> s.contains("SET status='PENDING', next_run_at=?"));
    }

    @Test
    void startupRecoveryReleasesOrphanedProcessingLeasesAndTriggersWorker() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        when(jdbc.update(anyString())).thenReturn(3);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class)))
                .thenReturn(List.of());

        ArtistAvatarWorker worker = new ArtistAvatarWorker(
                jdbc, profiles, mock(MusicSourceConfigService.class),
                mock(ExternalCoverService.class), readyAssetWriter(), List.of(), Runnable::run);

        worker.recoverInterruptedJobsOnStartup();

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(sql.capture());
        assertThat(sql.getValue())
                .contains("UPDATE artist_avatar_jobs")
                .contains("SET status='PENDING'")
                .contains("WHERE status='PROCESSING'");
        verify(jdbc).query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class));
    }

    @Test
    void preflightSkipsClaimingWhenAllEnabledPrimaryProvidersAreCoolingDown() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        MusicSourceConfigService config = mock(MusicSourceConfigService.class);
        ArtistMetadataProvider qq = mock(ArtistMetadataProvider.class);
        when(qq.provider()).thenReturn(MusicProvider.QQ);
        when(config.getConfig()).thenReturn(new MusicSourceConfig(
                true, Set.of(MusicProvider.QQ), 20, 5, 6, 1, 2500, 0.95));
        com.homektv.musicsource.ProviderRequestRateLimiter limiter = mock(com.homektv.musicsource.ProviderRequestRateLimiter.class);
        Instant cooldownUntil = Instant.now().plusSeconds(1800);
        when(limiter.snapshotStates()).thenReturn(Map.of(
                MusicProvider.QQ, new com.homektv.musicsource.ProviderRequestRateLimiter.RateSnapshot(
                        false, cooldownUntil, cooldownUntil)));

        ArtistAvatarWorker worker = new ArtistAvatarWorker(
                jdbc, profiles, config, mock(ExternalCoverService.class),
                readyAssetWriter(), List.of(qq), Runnable::run);
        worker.setRateLimiter(limiter);
        worker.process();

        verify(jdbc, org.mockito.Mockito.never()).query(
                anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class));
        verify(jdbc, org.mockito.Mockito.never()).update(anyString(), any(Object[].class));
    }

    @Test
    void autoJobProceedsToRunnableFallbackWhenHealthyProvidersMissAndRemainingProviderCoolsDown() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        MusicSourceConfigService config = mock(MusicSourceConfigService.class);
        ExternalCoverService covers = mock(ExternalCoverService.class);
        AssetWriter assets = readyAssetWriter();
        ArtistMetadataProvider qq = mock(ArtistMetadataProvider.class);
        ArtistMetadataProvider itunes = mock(ArtistMetadataProvider.class);
        com.homektv.musicsource.ProviderRequestRateLimiter limiter = mock(com.homektv.musicsource.ProviderRequestRateLimiter.class);
        com.homektv.musicsource.ArtistAvatarFallbackChain chain = mock(com.homektv.musicsource.ArtistAvatarFallbackChain.class);

        ResultSet row = claimRow("niche", "AUTO", "lease-token");
        when(profiles.find("niche")).thenReturn(Optional.of(new ArtistProfileService.Profile(
                "niche", "冷门歌手", "PERSON", null, null, null, "PENDING")));
        when(config.getConfig()).thenReturn(new MusicSourceConfig(
                true, Set.of(MusicProvider.QQ, MusicProvider.ITUNES),
                20, 5, 6, 1, 2500, 0.95));
        Instant futureCooldown = Instant.now().plusSeconds(1800);
        when(limiter.snapshotStates()).thenReturn(Map.of(
                MusicProvider.QQ, new com.homektv.musicsource.ProviderRequestRateLimiter.RateSnapshot(
                        true, Instant.now().minusSeconds(5), null),
                MusicProvider.ITUNES, new com.homektv.musicsource.ProviderRequestRateLimiter.RateSnapshot(
                        false, futureCooldown, futureCooldown)));
        when(qq.provider()).thenReturn(MusicProvider.QQ);
        when(itunes.provider()).thenReturn(MusicProvider.ITUNES);
        when(qq.search(eq("冷门歌手"), eq(5), any())).thenReturn(List.of());
        when(chain.isEnabled()).thenReturn(true);
        when(chain.hasRunnableBudget()).thenReturn(true);
        when(chain.findCandidateUrls(eq("冷门歌手"), any())).thenReturn(List.of("https://bkimg.cdn.bcebos.com/niche.jpg"));
        when(covers.downloadFallbackArtistAvatar(eq("https://bkimg.cdn.bcebos.com/niche.jpg"),
                eq("niche:lease-token"), any())).thenReturn("artist-covers/niche.jpg");
        when(profiles.markAvatarReadyIfClaimed("niche", "WEB_FALLBACK", "bkimg.cdn.bcebos.com",
                "artist-covers/niche.jpg", 1L, "lease-token")).thenReturn(true);
        stubOneClaimThenEmpty(jdbc, row);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        ArtistAvatarWorker worker = new ArtistAvatarWorker(
                jdbc, profiles, config, covers, assets, List.of(qq, itunes), Runnable::run);
        worker.setRateLimiter(limiter);
        worker.setFallbackChain(chain);
        worker.process();

        verify(chain).findCandidateUrls(eq("冷门歌手"), any());
        verify(profiles).markAvatarReadyIfClaimed("niche", "WEB_FALLBACK", "bkimg.cdn.bcebos.com",
                "artist-covers/niche.jpg", 1L, "lease-token");
    }

    @Test
    void recoverStuckQueueSleepsAfterEmptyClaimAndResumesOnTrigger() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        MusicSourceConfigService config = mock(MusicSourceConfigService.class);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class)))
                .thenReturn(List.of());

        ArtistAvatarWorker worker = new ArtistAvatarWorker(
                jdbc, profiles, config, mock(ExternalCoverService.class),
                readyAssetWriter(), List.of(), Runnable::run);

        worker.recoverStuckQueue();
        worker.recoverStuckQueue();
        verify(jdbc, org.mockito.Mockito.times(1))
                .query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class));

        worker.trigger();
        worker.recoverStuckQueue();
        verify(jdbc, org.mockito.Mockito.times(2))
                .query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class));
    }
}
