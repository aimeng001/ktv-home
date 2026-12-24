package com.homektv.musicsource;

import com.homektv.resource.PlaybackPressureMonitor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class ExternalTrackCachePurgeService {
    private static final Logger log = LoggerFactory.getLogger(ExternalTrackCachePurgeService.class);
    private static final int PURGE_BATCH_SIZE = 5_000;
    private static final Duration SUGGESTED_MATCH_TTL = Duration.ofDays(14);
    private final JdbcTemplate jdbc;
    private final AtomicBoolean dormant = new AtomicBoolean(false);
    private final AtomicReference<Instant> nextCheckAt = new AtomicReference<>();
    private volatile PlaybackPressureMonitor playbackPressureMonitor;

    public ExternalTrackCachePurgeService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Autowired(required = false)
    void setPlaybackPressureMonitor(PlaybackPressureMonitor playbackPressureMonitor) {
        this.playbackPressureMonitor = playbackPressureMonitor;
    }

    public void wake() {
        nextCheckAt.set(null);
        dormant.set(false);
    }

    @Scheduled(fixedDelayString = "${home-ktv.metadata-cache.purge-delay-ms:3600000}")
    void scheduledPurgeExpired() {
        if (dormant.get()) {
            return;
        }
        Instant scheduledAt = nextCheckAt.get();
        if (scheduledAt != null && Instant.now().isBefore(scheduledAt)) {
            return;
        }
        if (playbackPressureMonitor != null && playbackPressureMonitor.isPlaybackBusy()) {
            return;
        }
        purgeExpired();
    }

    public PurgeResult purgeExpired() {
        if (playbackPressureMonitor != null && playbackPressureMonitor.isPlaybackBusy()) {
            return new PurgeResult(0, 0);
        }
        purgeExpiredSuggestedMatches();
        int searchCacheRows = deleteInBatches("""
                DELETE FROM music_source_search_cache
                WHERE cache_key IN (
                    SELECT cache_key FROM music_source_search_cache
                    WHERE expires_at <= now()
                    LIMIT ?
                )
                """);
        int trackRows = deleteInBatches("""
                DELETE FROM music_source_tracks
                WHERE (provider, external_id) IN (
                    SELECT t.provider, t.external_id
                    FROM music_source_tracks t
                    WHERE t.expires_at <= now()
                      AND NOT EXISTS (
                          SELECT 1
                          FROM song_external_matches m
                          WHERE m.provider = t.provider
                            AND m.external_id = t.external_id
                      )
                    LIMIT ?
                )
                """);
        refreshNextCheckSchedule();
        return new PurgeResult(searchCacheRows, trackRows);
    }

    private void refreshNextCheckSchedule() {
        try {
            Instant earliest = null;
            earliest = earlier(earliest, queryMinInstant(
                    "SELECT MIN(expires_at) FROM music_source_search_cache"));
            earliest = earlier(earliest, queryMinInstant("""
                    SELECT MIN(t.expires_at)
                    FROM music_source_tracks t
                    WHERE NOT EXISTS (
                        SELECT 1 FROM song_external_matches m
                        WHERE m.provider = t.provider AND m.external_id = t.external_id
                    )
                    """));
            try {
                Instant suggestedMin = queryMinInstant(
                        "SELECT MIN(updated_at) FROM song_external_matches WHERE status = 'SUGGESTED'");
                if (suggestedMin != null) {
                    earliest = earlier(earliest, suggestedMin.plus(SUGGESTED_MATCH_TTL));
                }
            } catch (org.springframework.jdbc.BadSqlGrammarException ex) {
                log.debug("skipped suggested match schedule check: {}", ex.getMessage());
            }
            if (earliest == null) {
                nextCheckAt.set(null);
                dormant.set(true);
            } else {
                nextCheckAt.set(earliest);
                dormant.set(false);
            }
        } catch (RuntimeException failure) {
            log.debug("skipped external track cache schedule refresh: {}", failure.getMessage());
            nextCheckAt.set(null);
            dormant.set(false);
        }
    }

    private Instant queryMinInstant(String sql) {
        Timestamp ts = jdbc.queryForObject(sql, Timestamp.class);
        return ts == null ? null : ts.toInstant();
    }

    private static Instant earlier(Instant current, Instant candidate) {
        if (candidate == null) return current;
        if (current == null || candidate.isBefore(current)) return candidate;
        return current;
    }

    int purgeExpiredSuggestedMatches() {
        try {
            java.sql.Timestamp cutoff = java.sql.Timestamp.from(java.time.Instant.now().minus(java.time.Duration.ofDays(14)));
            return deleteInBatches("""
                    DELETE FROM song_external_matches
                    WHERE id IN (
                        SELECT id FROM song_external_matches
                        WHERE status = 'SUGGESTED'
                          AND updated_at <= ?
                        LIMIT ?
                    )
                    """, cutoff);
        } catch (org.springframework.jdbc.BadSqlGrammarException ex) {
            log.debug("skipped suggested match purge: {}", ex.getMessage());
            return 0;
        }
    }

    private int deleteInBatches(String sql, Object... args) {
        int total = 0;
        Object[] params = new Object[args.length + 1];
        System.arraycopy(args, 0, params, 0, args.length);
        params[args.length] = PURGE_BATCH_SIZE;
        while (true) {
            int deleted = jdbc.update(sql, params);
            total += deleted;
            if (deleted < PURGE_BATCH_SIZE) break;
        }
        return total;
    }

    public record PurgeResult(int searchCacheRows, int trackRows) { }
}
