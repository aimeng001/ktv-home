package com.homektv.library;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ArtistProfileServiceTest {

    @Test
    void backfillQueryIgnoresArtistsBelongingOnlyToInvalidSongs() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class)))
                .thenReturn(List.of("周杰伦"), List.of());

        new ArtistProfileService(jdbc).backfillFromSongs();

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc, org.mockito.Mockito.atLeastOnce()).query(sql.capture(),
                org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class));
        assertThat(sql.getValue())
                .contains("JOIN songs s ON s.id = sa.song_id")
                .contains("WHERE s.status = 'ok'")
                .contains("artist_profiles")
                .contains("artist_name >")
                .contains("LIMIT");
    }

    @Test
    void backfillReadsNamesInBoundedKeysetPages() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AtomicInteger calls = new AtomicInteger();
        List<String> firstPage = IntStream.rangeClosed(1, 500)
                .mapToObj(index -> "歌手" + index).toList();
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class)))
                .thenAnswer(invocation -> switch (calls.getAndIncrement()) {
                    case 0 -> firstPage;
                    case 1 -> List.of("歌手501");
                    default -> List.of();
                });

        int count = new ArtistProfileService(jdbc).backfillFromSongs();

        assertThat(count).isEqualTo(501);
        assertThat(calls).hasValue(2);
    }

    @Test
    void backfillStopsForNullRowsAndNonAdvancingLastName() {
        JdbcTemplate nullRowsJdbc = mock(JdbcTemplate.class);
        when(nullRowsJdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class))).thenReturn(null);
        assertThat(new ArtistProfileService(nullRowsJdbc).backfillFromSongs()).isZero();

        JdbcTemplate nullNameJdbc = mock(JdbcTemplate.class);
        when(nullNameJdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class))).thenReturn(Collections.singletonList(null));
        assertThat(new ArtistProfileService(nullNameJdbc).backfillFromSongs()).isEqualTo(1);
        verify(nullNameJdbc).query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class));

        JdbcTemplate repeatedNameJdbc = mock(JdbcTemplate.class);
        when(repeatedNameJdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class))).thenReturn(List.of(""));
        assertThat(new ArtistProfileService(repeatedNameJdbc).backfillFromSongs()).isEqualTo(1);
        verify(repeatedNameJdbc).query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class));
    }

    @Test
    void backfillReturnsZeroWhenTheDatabaseIsUnavailable() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class)))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));

        assertThat(new ArtistProfileService(jdbc).backfillFromSongs()).isZero();
    }

    @Test
    void ensureProfilesSkipsNullAndEmptyInputs() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService service = new ArtistProfileService(jdbc);

        service.ensureProfiles(null);
        service.ensureProfiles(List.of("", " \t "));

        verifyNoInteractions(jdbc);
    }

    @Test
    void ensureProfilesKeepsSongIndexUsableWhenProfileTableIsUnavailable() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        org.mockito.Mockito.doThrow(new DataAccessResourceFailureException("table not migrated"))
                .when(jdbc).batchUpdate(anyString(), anyCollection(), anyInt(), org.mockito.ArgumentMatchers.any());

        assertThatCode(() -> new ArtistProfileService(jdbc).ensureProfiles(List.of("周杰伦")))
                .doesNotThrowAnyException();
    }

    @Test
    void findSkipsNullAndBlankKeysAndMapsTheFirstMatchingProfile() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService service = new ArtistProfileService(jdbc);
        ArtistProfileService.Profile profile = new ArtistProfileService.Profile(
                "zhoujielun", "周杰伦", "PERSON", null, null, null, "PENDING");
        ResultSet row = profileRow();
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<ArtistProfileService.Profile>>any(),
                org.mockito.ArgumentMatchers.eq("zhoujielun"))).thenAnswer(invocation -> List.of(
                invocation.<RowMapper<ArtistProfileService.Profile>>getArgument(1).mapRow(row, 0)));

        assertThat(service.find(null)).isEmpty();
        assertThat(service.find(" \t ")).isEmpty();
        assertThat(service.find("zhoujielun")).contains(profile);
        verify(jdbc).query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<ArtistProfileService.Profile>>any(),
                org.mockito.ArgumentMatchers.eq("zhoujielun"));
    }

    @Test
    void findReturnsEmptyWhenAValidKeyHasNoProfile() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<ArtistProfileService.Profile>>any(),
                org.mockito.ArgumentMatchers.eq("missing"))).thenReturn(List.of());

        assertThat(new ArtistProfileService(jdbc).find("missing")).isEmpty();
    }

    @Test
    void avatarReadyUpdateReportsWhetherTheProfileWasChanged() {
        JdbcTemplate updatedJdbc = mock(JdbcTemplate.class);
        when(updatedJdbc.update(anyString(), org.mockito.ArgumentMatchers.any(Object[].class))).thenReturn(1);
        JdbcTemplate unchangedJdbc = mock(JdbcTemplate.class);
        when(unchangedJdbc.update(anyString(), org.mockito.ArgumentMatchers.any(Object[].class))).thenReturn(0);

        assertThat(new ArtistProfileService(updatedJdbc)
                .setAvatarReady("zhoujielun", "QQ", "artist-covers/zhou.jpg")).isTrue();
        assertThat(new ArtistProfileService(unchangedJdbc)
                .setAvatarReady("zhoujielun", "QQ", "artist-covers/zhou.jpg")).isFalse();
    }

    @Test
    void claimedAvatarUpdatesReportSuccessForTheCurrentWorker() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), org.mockito.ArgumentMatchers.any(Object[].class))).thenReturn(1, 1);
        ArtistProfileService service = new ArtistProfileService(jdbc);

        assertThat(service.markAvatarReadyIfClaimed("zhoujielun", "QQ", "1",
                "artist-covers/avatar.jpg", 7L, "lease-token")).isTrue();
        assertThat(service.markAvatarStatusIfClaimed("zhoujielun", "RETRY", "timeout",
                7L, "lease-token")).isTrue();
    }

    @Test
    void avatarProfileUpdatesRequireTheCurrentJobClaim() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), org.mockito.ArgumentMatchers.any(Object[].class))).thenReturn(0);
        ArtistProfileService service = new ArtistProfileService(jdbc);

        assertThat(service.markAvatarReadyIfClaimed("zhoujielun", "QQ", "1",
                "artist-covers/avatar.jpg", 7L, "lease-token")).isFalse();
        assertThat(service.markAvatarStatusIfClaimed("zhoujielun", "REVIEW", "not found",
                7L, "lease-token")).isFalse();

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc, org.mockito.Mockito.times(2)).update(sql.capture(),
                org.mockito.ArgumentMatchers.any(Object[].class));
        assertThat(sql.getAllValues()).allSatisfy(statement -> assertThat(statement)
                .contains("status='PROCESSING'")
                .contains("claim_token=?::uuid"));
    }

    @Test
    void pendingAvatarPageSkipsProfilesThatAlreadyHaveAJob() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class)))
                .thenReturn(List.of());

        new ArtistProfileService(jdbc).pendingAvatarKeys(10_000);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class));
        assertThat(sql.getValue())
                .contains("NOT EXISTS")
                .contains("artist_avatar_jobs");
    }

    @Test
    void profileAndAvatarLookupsClampLimitsAndReturnRows() throws Exception {
        ArtistProfileService.Profile profile = new ArtistProfileService.Profile(
                "zhoujielun", "周杰伦", "PERSON", null, null, null, "PENDING");
        JdbcTemplate profileJdbc = mock(JdbcTemplate.class);
        ResultSet profileRow = profileRow();
        when(profileJdbc.query(anyString(),
                org.mockito.ArgumentMatchers.<RowMapper<ArtistProfileService.Profile>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class))).thenAnswer(invocation -> List.of(
                invocation.<RowMapper<ArtistProfileService.Profile>>getArgument(1).mapRow(profileRow, 0)));
        assertThat(new ArtistProfileService(profileJdbc).unresolvedProfiles(0)).containsExactly(profile);
        ArgumentCaptor<Object[]> profileArguments = ArgumentCaptor.forClass(Object[].class);
        verify(profileJdbc).query(anyString(),
                org.mockito.ArgumentMatchers.<RowMapper<ArtistProfileService.Profile>>any(),
                profileArguments.capture());
        assertThat(profileArguments.getValue()).containsExactly(1);

        JdbcTemplate pendingJdbc = mock(JdbcTemplate.class);
        ResultSet pendingRow = mock(ResultSet.class);
        when(pendingRow.getString(1)).thenReturn("zhoujielun");
        when(pendingJdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class))).thenAnswer(invocation -> List.of(
                invocation.<RowMapper<String>>getArgument(1).mapRow(pendingRow, 0)));
        assertThat(new ArtistProfileService(pendingJdbc).pendingAvatarKeys(-5)).containsExactly("zhoujielun");
        ArgumentCaptor<Object[]> pendingArguments = ArgumentCaptor.forClass(Object[].class);
        verify(pendingJdbc).query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                pendingArguments.capture());
        assertThat(pendingArguments.getValue()).containsExactly(1);

        JdbcTemplate unresolvedJdbc = mock(JdbcTemplate.class);
        ResultSet unresolvedRow = mock(ResultSet.class);
        when(unresolvedRow.getString(1)).thenReturn("zhoujielun");
        when(unresolvedJdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class))).thenAnswer(invocation -> List.of(
                invocation.<RowMapper<String>>getArgument(1).mapRow(unresolvedRow, 0)));
        assertThat(new ArtistProfileService(unresolvedJdbc).unresolvedAvatarKeys(50_000))
                .containsExactly("zhoujielun");
        ArgumentCaptor<Object[]> unresolvedArguments = ArgumentCaptor.forClass(Object[].class);
        verify(unresolvedJdbc).query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                unresolvedArguments.capture());
        assertThat(unresolvedArguments.getValue()).containsExactly(10_000);
    }

    @Test
    void unresolvedAvatarLookupsFailClosedWhenTheDatabaseIsUnavailable() {
        JdbcTemplate profileJdbc = mock(JdbcTemplate.class);
        when(profileJdbc.query(anyString(),
                org.mockito.ArgumentMatchers.<RowMapper<ArtistProfileService.Profile>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class)))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));
        assertThat(new ArtistProfileService(profileJdbc).unresolvedProfiles(50)).isEmpty();

        JdbcTemplate pendingJdbc = mock(JdbcTemplate.class);
        when(pendingJdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class)))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));
        assertThat(new ArtistProfileService(pendingJdbc).pendingAvatarKeys(50)).isEmpty();

        JdbcTemplate unresolvedJdbc = mock(JdbcTemplate.class);
        when(unresolvedJdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class)))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));
        assertThat(new ArtistProfileService(unresolvedJdbc).unresolvedAvatarKeys(50)).isEmpty();
    }

    @Test
    void findPropagatesDatabaseFailureSoWorkersCanRetryIt() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(),
                org.mockito.ArgumentMatchers.<RowMapper<ArtistProfileService.Profile>>any(),
                org.mockito.ArgumentMatchers.eq("zhoujielun")))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));

        assertThatThrownBy(() -> new ArtistProfileService(jdbc).find("zhoujielun"))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }

    @Test
    void manualGenderUpdateRefreshesDirectoryProjection() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistDirectoryProjectionService projection = mock(ArtistDirectoryProjectionService.class);
        when(jdbc.update(anyString(), org.mockito.ArgumentMatchers.any(Object[].class))).thenReturn(1);

        new ArtistProfileService(jdbc, projection).setGender("周杰伦", "男歌手");

        verify(projection).updateGenderAfterCommit("周杰伦", "男歌手", true);
    }

    @Test
    void genderUpdateSkipsInvalidValuesAndDoesNotRefreshAnUnchangedProfile() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistDirectoryProjectionService projection = mock(ArtistDirectoryProjectionService.class);
        when(jdbc.update(anyString(), org.mockito.ArgumentMatchers.any(Object[].class))).thenReturn(0);
        ArtistProfileService service = new ArtistProfileService(jdbc, projection);

        service.setGender(null, "男歌手");
        service.setGender("周杰伦", null);
        service.setGender("周杰伦", " \t ");
        verifyNoInteractions(jdbc, projection);

        service.setGender("周杰伦", "男歌手");
        verify(projection, org.mockito.Mockito.never()).updateGenderAfterCommit(anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    void genderUpdateWithNoProjectionStillPersistsTheValue() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), org.mockito.ArgumentMatchers.any(Object[].class))).thenReturn(1);

        new ArtistProfileService(jdbc).setGender("周杰伦", "男歌手");

        verify(jdbc).update(anyString(), org.mockito.ArgumentMatchers.any(Object[].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void pruneObsoleteCombinedProfilesDeletesOnlyOrphanCombinedCredits() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any()))
                .thenAnswer(invocation -> {
                    RowMapper<Object> mapper = invocation.getArgument(1);
                    ResultSet r1 = mock(ResultSet.class);
                    when(r1.getString("artist_key")).thenReturn("a+b");
                    when(r1.getString("display_name")).thenReturn("A+B");
                    ResultSet r2 = mock(ResultSet.class);
                    when(r2.getString("artist_key")).thenReturn("c++");
                    when(r2.getString("display_name")).thenReturn("C++");
                    ResultSet r3 = mock(ResultSet.class);
                    when(r3.getString("artist_key")).thenReturn("solo");
                    when(r3.getString("display_name")).thenReturn("Solo");
                    return List.of(mapper.mapRow(r1, 0), mapper.mapRow(r2, 1), mapper.mapRow(r3, 2));
                });

        int pruned = new ArtistProfileService(jdbc).pruneObsoleteCombinedProfiles();

        assertThat(pruned).isEqualTo(1);
        ArgumentCaptor<Collection<String>> keysCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(jdbc).batchUpdate(
                org.mockito.ArgumentMatchers.eq("DELETE FROM artist_profiles WHERE artist_key = ?"),
                keysCaptor.capture(),
                org.mockito.ArgumentMatchers.eq(1),
                org.mockito.ArgumentMatchers.any());
        assertThat(keysCaptor.getValue()).containsExactly("a+b");
    }

    @Test
    void readyAvatarUpdatesSyncDirectoryProjectionImmediately() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistDirectoryProjectionService projection = mock(ArtistDirectoryProjectionService.class);
        when(jdbc.update(anyString(), org.mockito.ArgumentMatchers.any(Object[].class))).thenReturn(1);
        ArtistProfileService service = new ArtistProfileService(jdbc, projection);

        assertThat(service.markAvatarReadyIfClaimed(
                "zhoujielun", "QQ", "mid", "artist-covers/jay.jpg", 10L, "token")).isTrue();
        assertThat(service.setAvatarReady("zhoujielun", "CUSTOM_UPLOAD", "artist-covers/jay2.jpg")).isTrue();

        verify(projection).updateAvatarPathAfterCommit("zhoujielun", "artist-covers/jay.jpg");
        verify(projection).updateAvatarPathAfterCommit("zhoujielun", "artist-covers/jay2.jpg");
    }

    @Test
    void unresolvedAvatarKeysIncludesFailedProfiles() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class))).thenReturn(List.of("zhoujielun"));

        new ArtistProfileService(jdbc).unresolvedAvatarKeys(100);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class));
        assertThat(sql.getValue()).contains("'FAILED'");
        assertThat(sql.getValue()).contains("'AUTO_INITIAL'");
    }

    @Test
    void avatarProgressSummaryIncludesAutoInitialCountAndQueuedArtists() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        org.mockito.Mockito.doAnswer(invocation -> {
            RowCallbackHandler rch = invocation.getArgument(1);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getLong("total_artists")).thenReturn(46937L);
            when(rs.getLong("ready_count")).thenReturn(9101L);
            when(rs.getLong("auto_initial_count")).thenReturn(37800L);
            when(rs.getLong("pending_count")).thenReturn(36L);
            when(rs.getLong("unresolved_count")).thenReturn(0L);
            rch.processRow(rs);
            return null;
        }).when(jdbc).query(org.mockito.ArgumentMatchers.contains("auto_initial_count"), any(RowCallbackHandler.class));

        when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("COUNT(*) FROM artist_avatar_jobs"), eq(Long.class)))
                .thenReturn(121819L);
        when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("COUNT(DISTINCT artist_key) FROM artist_avatar_jobs"), eq(Long.class)))
                .thenReturn(30454L);
        when(jdbc.query(org.mockito.ArgumentMatchers.contains("recentErrors"), any(RowMapper.class)))
                .thenReturn(List.of());

        Map<String, Object> summary = new ArtistProfileService(jdbc).avatarProgressSummary();

        assertThat(summary.get("totalArtists")).isEqualTo(46937L);
        assertThat(summary.get("readyCount")).isEqualTo(9101L);
        assertThat(summary.get("autoInitialCount")).isEqualTo(37800L);
        assertThat(summary.get("pendingCount")).isEqualTo(36L);
        assertThat(summary.get("unresolvedCount")).isEqualTo(0L);
        assertThat(summary.get("queuedJobs")).isEqualTo(121819L);
        assertThat(summary.get("queuedArtists")).isEqualTo(30454L);
    }

    @Test
    void requeueMissingCachedAvatarsSkipsWhenCacheStorageIsUnavailable() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AssetWriter assets = mock(AssetWriter.class);
        when(assets.isCacheStorageAvailable()).thenReturn(false);

        int reset = new ArtistProfileService(jdbc).requeueMissingCachedAvatars(assets);

        assertThat(reset).isZero();
        verifyNoInteractions(jdbc);
    }

    @Test
    void requeueMissingCachedAvatarsResetsOnlyMissingCacheEntriesAndProjection() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AssetWriter assets = mock(AssetWriter.class);
        when(assets.isCacheStorageAvailable()).thenReturn(true);
        when(assets.isReadableCache("artist-covers/ok/exists.jpg")).thenReturn(true);
        when(assets.isReadableCache("artist-covers/mi/missing.jpg")).thenReturn(false);

        when(jdbc.query(
                org.mockito.ArgumentMatchers.contains("avatar_status = 'READY'"),
                org.mockito.ArgumentMatchers.<RowMapper<Object>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class)))
                .thenAnswer(invocation -> {
                    RowMapper<?> mapper = invocation.getArgument(1);
                    ResultSet existingRow = mock(ResultSet.class);
                    when(existingRow.getString("artist_key")).thenReturn("existing");
                    when(existingRow.getString("avatar_path")).thenReturn("artist-covers/ok/exists.jpg");
                    ResultSet missingRow = mock(ResultSet.class);
                    when(missingRow.getString("artist_key")).thenReturn("tanyonglin");
                    when(missingRow.getString("avatar_path")).thenReturn("artist-covers/mi/missing.jpg");
                    return List.of(mapper.mapRow(existingRow, 0), mapper.mapRow(missingRow, 1));
                });

        int reset = new ArtistProfileService(jdbc).requeueMissingCachedAvatars(assets);

        assertThat(reset).isEqualTo(1);
        verify(jdbc).batchUpdate(
                org.mockito.ArgumentMatchers.contains("SET avatar_path=NULL, avatar_status='PENDING'"),
                eq(List.of("tanyonglin")), eq(1), any());
        verify(jdbc).batchUpdate(
                org.mockito.ArgumentMatchers.contains("DELETE FROM artist_avatar_jobs"),
                eq(List.of("tanyonglin")), eq(1), any());
        verify(jdbc).batchUpdate(
                org.mockito.ArgumentMatchers.contains("UPDATE artist_directory_stats"),
                eq(List.of("tanyonglin")), eq(1), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void requeueMissingCachedAvatarsTripsCircuitBreakerOnMassiveMissingMountGlitch() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AssetWriter assets = mock(AssetWriter.class);
        when(assets.isCacheStorageAvailable()).thenReturn(true);
        when(assets.isReadableCache(anyString())).thenReturn(false);
        when(assets.dataRootForCleanup()).thenReturn(java.nio.file.Path.of("/data"));

        when(jdbc.query(
                org.mockito.ArgumentMatchers.contains("avatar_status = 'READY'"),
                org.mockito.ArgumentMatchers.<RowMapper<Object>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class)))
                .thenAnswer(invocation -> {
                    RowMapper<Object> mapper = invocation.getArgument(1);
                    List<Object> rows = new java.util.ArrayList<>();
                    for (int i = 0; i < 20; i++) {
                        ResultSet row = mock(ResultSet.class);
                        when(row.getString("artist_key")).thenReturn("artist-" + i);
                        when(row.getString("avatar_path")).thenReturn("artist-covers/00/artist-" + i + ".jpg");
                        rows.add(mapper.mapRow(row, i));
                    }
                    return rows;
                });

        int reset = new ArtistProfileService(jdbc).requeueMissingCachedAvatars(assets);

        assertThat(reset).isZero();
        verify(jdbc, org.mockito.Mockito.never()).batchUpdate(anyString(), anyCollection(), anyInt(), any());
    }

    @Test
    void resolveSongAvatarsClearsUrlsForUncachedArtistsWhileKeepingCachedOnes() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        org.mockito.Mockito.doAnswer(invocation -> {
            RowCallbackHandler handler = invocation.getArgument(1);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString("artist_key")).thenReturn("周杰伦");
            handler.processRow(rs);
            return null;
        }).when(jdbc).query(
                org.mockito.ArgumentMatchers.contains("avatar_path IS NOT NULL"),
                any(RowCallbackHandler.class),
                org.mockito.ArgumentMatchers.any(Object[].class));

        com.homektv.domain.Song cachedSong = new com.homektv.domain.Song();
        cachedSong.setId(1L);
        cachedSong.setArtist("周杰伦");
        com.homektv.domain.Song uncachedSong = new com.homektv.domain.Song();
        uncachedSong.setId(2L);
        uncachedSong.setArtist("未刮削歌手");

        List<com.homektv.contract.SongDto> dtos = List.of(
                com.homektv.contract.SongDto.from(cachedSong),
                com.homektv.contract.SongDto.from(uncachedSong));

        List<com.homektv.contract.SongDto> resolved = new ArtistProfileService(jdbc).resolveSongAvatars(dtos);

        assertThat(resolved.get(0).artistAvatarUrl())
                .isEqualTo("/api/artists/avatar?key=%E5%91%A8%E6%9D%B0%E4%BC%A6");
        assertThat(resolved.get(1).artistAvatarUrl()).isNull();
    }

    @Test
    void resolveAvatarUrlsForCreditsKeepsFallbackUrlsWhenDatabaseLookupFails() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        org.mockito.Mockito.doThrow(new DataAccessResourceFailureException("db unavailable"))
                .when(jdbc).query(
                        org.mockito.ArgumentMatchers.contains("avatar_path IS NOT NULL"),
                        any(RowCallbackHandler.class),
                        org.mockito.ArgumentMatchers.any(Object[].class));

        Map<String, String> resolved = new ArtistProfileService(jdbc)
                .resolveAvatarUrlsForCredits(List.of("周杰伦"));

        assertThat(resolved).containsEntry("周杰伦", "/api/artists/avatar?key=%E5%91%A8%E6%9D%B0%E4%BC%A6");
    }

    @Test
    void avatarProgressSummaryOnlyReportsBlockedReasonWhenAllEnabledProvidersAreUnavailable() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("COUNT(DISTINCT artist_key)"), eq(Long.class)))
                .thenReturn(15_194L);
        when(jdbc.query(org.mockito.ArgumentMatchers.contains("job.last_error"), any(RowMapper.class)))
                .thenReturn(List.of(Map.of("artistKey", "a", "provider", "AUTO", "lastError", "音乐平台处于冷却或限额状态")));

        var configService = mock(com.homektv.musicsource.MusicSourceConfigService.class);
        when(configService.getConfig()).thenReturn(new com.homektv.musicsource.MusicSourceConfig(
                true, java.util.Set.of(com.homektv.musicsource.MusicProvider.QQ, com.homektv.musicsource.MusicProvider.ITUNES),
                20, 5, 6, 1, 2500, 0.95));
        var rateLimiter = mock(com.homektv.musicsource.ProviderRequestRateLimiter.class);
        java.time.Instant future = java.time.Instant.now().plusSeconds(900);
        // Only ITUNES is cooling down while QQ is still runnable -> no false global blockedReason.
        when(rateLimiter.snapshotStates()).thenReturn(Map.of(
                com.homektv.musicsource.MusicProvider.QQ,
                new com.homektv.musicsource.ProviderRequestRateLimiter.RateSnapshot(true, java.time.Instant.now(), null),
                com.homektv.musicsource.MusicProvider.ITUNES,
                new com.homektv.musicsource.ProviderRequestRateLimiter.RateSnapshot(false, future, future)));

        ArtistProfileService service = new ArtistProfileService(jdbc);
        service.setMusicSourceDependencies(configService, rateLimiter, null);

        Map<String, Object> partialSummary = service.avatarProgressSummary();
        assertThat(partialSummary).doesNotContainKey("blockedReason");
        assertThat(partialSummary.get("recentErrors")).asList().hasSize(1);

        // Both QQ and ITUNES are blocked -> real global blockedReason is reported.
        when(rateLimiter.snapshotStates()).thenReturn(Map.of(
                com.homektv.musicsource.MusicProvider.QQ,
                new com.homektv.musicsource.ProviderRequestRateLimiter.RateSnapshot(false, future, future),
                com.homektv.musicsource.MusicProvider.ITUNES,
                new com.homektv.musicsource.ProviderRequestRateLimiter.RateSnapshot(false, future, future)));
        Map<String, Object> blockedSummary = service.avatarProgressSummary();
        assertThat(String.valueOf(blockedSummary.get("blockedReason"))).contains("冷却或限额");
    }

    private static ResultSet profileRow() throws Exception {
        ResultSet row = mock(ResultSet.class);
        when(row.getString("artist_key")).thenReturn("zhoujielun");
        when(row.getString("display_name")).thenReturn("周杰伦");
        when(row.getString("artist_kind")).thenReturn("PERSON");
        when(row.getString("avatar_path")).thenReturn(null);
        when(row.getString("avatar_provider")).thenReturn(null);
        when(row.getString("avatar_external_id")).thenReturn(null);
        when(row.getString("avatar_status")).thenReturn("PENDING");
        return row;
    }
}
