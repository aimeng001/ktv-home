package com.homektv;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class FlywayMigrationIntegrityTest {

    private static final Pattern MIGRATION_FILE_PATTERN = Pattern.compile("^V(\\d+)__(.+)\\.sql$");
    private static final int CURRENT_LATEST_VERSION = 81;

    @Test
    void allMigrationVersionsFromOneToLatestArePresentAndContiguous() throws Exception {
        Path migrationDirectory = migrationDirectory();
        Map<Integer, String> versionToFileName = new TreeMap<>();

        try (var files = Files.list(migrationDirectory)) {
            List<Path> sqlFiles = files
                    .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".sql"))
                    .toList();

            for (Path sqlFile : sqlFiles) {
                String fileName = sqlFile.getFileName().toString();
                Matcher matcher = MIGRATION_FILE_PATTERN.matcher(fileName);
                assertThat(matcher.matches())
                        .as("Migration file %s must follow standard naming V<version>__<description>.sql", fileName)
                        .isTrue();

                int version = Integer.parseInt(matcher.group(1));
                String previous = versionToFileName.put(version, fileName);
                assertThat(previous)
                        .as("Duplicate migration version detected: %d in both %s and %s", version, previous, fileName)
                        .isNull();
            }
        }

        assertThat(versionToFileName.keySet())
                .as("Migrations must start from V1 and reach V%d continuously without gaps", CURRENT_LATEST_VERSION)
                .containsExactlyElementsOf(generateExpectedVersions(CURRENT_LATEST_VERSION));
    }

    @Test
    void migrationFilesAreNonEmptyAndPreserveKnownContracts() throws Exception {
        Path migrationDirectory = migrationDirectory();

        for (int i = 1; i <= CURRENT_LATEST_VERSION; i++) {
            Path file = findMigrationPath(migrationDirectory, i);
            assertThat(file)
                    .as("Migration file for V%d must exist", i)
                    .isNotNull();

            String content = Files.readString(file);
            assertThat(content)
                    .as("Migration V%d (%s) must not be empty", i, file.getFileName())
                    .isNotBlank();
        }

        Path v53Path = findMigrationPath(migrationDirectory, 53);
        String v53Content = Files.readString(v53Path).toLowerCase(Locale.ROOT);
        assertThat(v53Content).contains("alter column catalog_number type varchar(10)")
                .doesNotContain("set catalog_number = catalog_number::bigint");

        // 固化 V24 必须包含 song_artists 表创建
        Path v24Path = findMigrationPath(migrationDirectory, 24);
        String v24Content = Files.readString(v24Path);
        assertThat(v24Content).contains("CREATE TABLE song_artists");

        Path v46Path = findMigrationPath(migrationDirectory, 46);
        String v46Content = Files.readString(v46Path);
        assertThat(v46Content).contains("library_catalog_revision", "root_identity");

        Path v54Path = findMigrationPath(migrationDirectory, 54);
        String v54Content = Files.readString(v54Path);
        assertThat(v54Content).contains("iktv_reference_songs", "iktv_song_match_work",
                        "iktv_song_match_results", "songs_enqueue_iktv_match_identity_update",
                        "current_setting('homektv.reference_fusion'")
                .doesNotContain("INSERT INTO songs", "DELETE FROM songs", "UPDATE song_files SET");

        Path v55Path = findMigrationPath(migrationDirectory, 55);
        String v55Content = Files.readString(v55Path);
        assertThat(v55Content).contains("CREATE TABLE iktv_song_categories",
                        "FOREIGN KEY (snapshot_version, reference_song_id)",
                        "classification_changed")
                .doesNotContain("ALTER TABLE songs", "UPDATE songs SET tags");

        Path v56Path = findMigrationPath(migrationDirectory, 56);
        String v56Content = Files.readString(v56Path);
        assertThat(v56Content).contains("CREATE TABLE iktv_artist_reference_snapshots",
                        "CREATE TABLE iktv_reference_artists", "artist_key", "source_sha256",
                        "PRIMARY KEY (snapshot_version, artist_key)")
                .doesNotContain("ALTER TABLE songs", "INSERT INTO songs");

        Path v57Path = findMigrationPath(migrationDirectory, 57);
        String v57Content = Files.readString(v57Path);
        assertThat(v57Content).contains("publication_state", "iktv_song_match_batch_item_categories",
                        "iktv_song_match_batch_publications", "previous_categories", "applied_categories",
                        "iktv_reference_fusion_control", "UPDATE songs song", "item.catalog_number_changed",
                        "item.applied_catalog_number", "metadata_locks", "LEGACY_BATCH_REQUEUED_FOR_SAFE_STAGING",
                        "STALE_GENERATION", "HOME_SOURCE_CHANGED_AFTER_STAGING")
                .doesNotContain("DELETE FROM songs", "DELETE FROM song_files", "UPDATE song_files SET",
                        "DELETE FROM iktv_song_categories");

        Path v58Path = findMigrationPath(migrationDirectory, 58);
        String v58Content = Files.readString(v58Path);
        assertThat(v58Content).contains("idx_song_artists_key_lower", "idx_songs_ok_norm_artist")
                .doesNotContain("DELETE FROM songs", "UPDATE songs");

        Path v63Path = findMigrationPath(migrationDirectory, 63);
        String v63Content = Files.readString(v63Path);
        assertThat(v63Content).contains("ck_artist_avatar_job_provider", "'FALLBACK'", "priority", "tier");

        Path v64Path = findMigrationPath(migrationDirectory, 64);
        String v64Content = Files.readString(v64Path);
        assertThat(v64Content).contains(
                "idx_artist_directory_stats_admin_order",
                "idx_artist_directory_stats_admin_filter",
                "idx_artist_avatar_jobs_recent_errors");

        Path v65Path = findMigrationPath(migrationDirectory, 65);
        String v65Content = Files.readString(v65Path);
        assertThat(v65Content).contains(
                "idx_songs_unrecognized_id",
                "idx_song_files_role_pending_path");

        Path v66Path = findMigrationPath(migrationDirectory, 66);
        String v66Content = Files.readString(v66Path);
        assertThat(v66Content).contains(
                "idx_songs_title_lower_trgm",
                "idx_songs_artist_lower_trgm",
                "idx_metadata_scrape_items_song_status",
                "idx_metadata_scrape_items_batch_id_desc");

        Path v67Path = findMigrationPath(migrationDirectory, 67);
        String v67Content = Files.readString(v67Path);
        assertThat(v67Content).contains("idx_songs_ok_effective_vocal_form");

        Path v68Path = findMigrationPath(migrationDirectory, 68);
        String v68Content = Files.readString(v68Path);
        assertThat(v68Content).contains("audio_codec", "video_codec");

        Path v69Path = findMigrationPath(migrationDirectory, 69);
        String v69Content = Files.readString(v69Path);
        assertThat(v69Content).contains("AUTO_INITIAL", "artist_avatar_jobs");

        Path v70Path = findMigrationPath(migrationDirectory, 70);
        String v70Content = Files.readString(v70Path);
        assertThat(v70Content).contains("artist_directory_stats", "region", "idx_artist_avatar_jobs_pending_order");

        Path v71Path = findMigrationPath(migrationDirectory, 71);
        String v71Content = Files.readString(v71Path);
        assertThat(v71Content).contains("'ALIAS'", "idx_songs_title_lower", "idx_song_external_matches_suggested_purge");

        Path v72Path = findMigrationPath(migrationDirectory, 72);
        String v72Content = Files.readString(v72Path);
        assertThat(v72Content).contains(
                "DROP INDEX IF EXISTS idx_playback_variants_status_lease",
                "DROP INDEX IF EXISTS idx_song_search_terms_lower_btree",
                "DROP TRIGGER IF EXISTS trg_songs_full_tag_search_terms_insert");

        Path v76Path = findMigrationPath(migrationDirectory, 76);
        String v76Content = Files.readString(v76Path);
        assertThat(v76Content).contains(
                "tried_providers", "'AUTO'", "'KUWO'", "'ITUNES'", "fallbackProviders");

        Path v79Path = findMigrationPath(migrationDirectory, 79);
        String v79Content = Files.readString(v79Path);
        assertThat(v79Content).contains("avatar_crop_version", "idx_artist_profiles_avatar_recrop");

        Path v80Path = findMigrationPath(migrationDirectory, 80);
        String v80Content = Files.readString(v80Path);
        assertThat(v80Content).contains(
                "total_count",
                "auto_applied_count",
                "manual_applied_count",
                "review_count",
                "failed_count",
                "pending_count",
                "processing_count",
                "trg_scrape_items_counters_insert",
                "trg_scrape_items_counters_update",
                "trg_scrape_items_counters_delete")
                .doesNotContain("DELETE FROM music_metadata_scrape_items", "TRUNCATE");

        Path v81Path = findMigrationPath(migrationDirectory, 81);
        String v81Content = Files.readString(v81Path);
        assertThat(v81Content).contains(
                "CREATE TABLE IF NOT EXISTS runtime_bootstrap_watermarks",
                "watermark_key",
                "scan_generation",
                "metadata_policy_version",
                "completed_at");
    }

    private Path findMigrationPath(Path migrationDirectory, int version) throws Exception {
        try (var files = Files.list(migrationDirectory)) {
            return files
                    .filter(path -> {
                        String name = path.getFileName().toString();
                        Matcher matcher = MIGRATION_FILE_PATTERN.matcher(name);
                        return matcher.matches() && Integer.parseInt(matcher.group(1)) == version;
                    })
                    .findFirst()
                    .orElse(null);
        }
    }

    private List<Integer> generateExpectedVersions(int latest) {
        return java.util.stream.IntStream.rangeClosed(1, latest).boxed().toList();
    }

    private Path migrationDirectory() throws Exception {
        URI resource = getClass().getClassLoader().getResource("db/migration").toURI();
        return Paths.get(resource);
    }
}
