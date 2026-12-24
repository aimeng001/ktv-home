package com.homektv.library;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Internal persistent watermark store for scan-gated startup backfills and one-time
 * legacy reconciliations. Isolated from the user-editable settings API/table.
 */
@Component
public class RuntimeBootstrapWatermarkStore {
    public static final String ARTIST_PROFILE_BOOTSTRAP = "artist_profile_bootstrap";
    public static final String ARTIST_CREDITS_RECONCILED = "artist_credits_reconciled";
    public static final String LIBRARY_CATALOG_STATS = "library_catalog_stats";

    private final JdbcTemplate jdbc;

    public RuntimeBootstrapWatermarkStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean isUpToDate(String key) {
        Watermark current = find(key).orElse(null);
        if (current == null) return false;
        ScanEpoch epoch = currentScanEpoch();
        return current.scanGeneration() == epoch.generation()
                && current.metadataPolicyVersion() == epoch.metadataPolicyVersion();
    }

    public boolean isCompleted(String key) {
        return find(key).isPresent();
    }

    public void markCurrent(String key) {
        ScanEpoch epoch = currentScanEpoch();
        jdbc.update("""
                INSERT INTO runtime_bootstrap_watermarks(
                    watermark_key, scan_generation, metadata_policy_version, completed_at)
                VALUES (?, ?, ?, CURRENT_TIMESTAMP)
                ON CONFLICT (watermark_key) DO UPDATE SET
                    scan_generation = EXCLUDED.scan_generation,
                    metadata_policy_version = EXCLUDED.metadata_policy_version,
                    completed_at = EXCLUDED.completed_at
                """, key, epoch.generation(), epoch.metadataPolicyVersion());
    }

    Optional<Watermark> find(String key) {
        try {
            return Optional.ofNullable(jdbc.queryForObject("""
                    SELECT scan_generation, metadata_policy_version
                    FROM runtime_bootstrap_watermarks
                    WHERE watermark_key = ?
                    """, (rs, row) -> new Watermark(
                    rs.getLong("scan_generation"),
                    rs.getInt("metadata_policy_version")), key));
        } catch (EmptyResultDataAccessException missing) {
            return Optional.empty();
        }
    }

    ScanEpoch currentScanEpoch() {
        try {
            ScanEpoch epoch = jdbc.queryForObject("""
                    SELECT generation, metadata_policy_version
                    FROM library_scan_state
                    WHERE library_key = ?
                    """, (rs, row) -> new ScanEpoch(
                    rs.getLong("generation"),
                    rs.getInt("metadata_policy_version")), LibraryScanStateStore.ACTIVE_LIBRARY_KEY);
            return epoch == null ? new ScanEpoch(0L, LibraryScanStateStore.METADATA_POLICY_VERSION) : epoch;
        } catch (EmptyResultDataAccessException missing) {
            return new ScanEpoch(0L, LibraryScanStateStore.METADATA_POLICY_VERSION);
        } catch (DataAccessException unavailable) {
            return new ScanEpoch(-1L, -1);
        }
    }

    record Watermark(long scanGeneration, int metadataPolicyVersion) {}
    record ScanEpoch(long generation, int metadataPolicyVersion) {}
}
