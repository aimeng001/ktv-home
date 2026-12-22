package com.homektv.library;
import com.homektv.common.ArtistAvatarUrl;
import com.homektv.common.ArtistCreditParser;
import com.homektv.common.ArtistKindClassifier;
import com.homektv.common.ArtistKind;
import com.homektv.contract.SongDetailDto;
import com.homektv.contract.SongDto;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Stores application-owned artist profiles without touching source media. */
@Service
public class ArtistProfileService {
    private static final Logger log = LoggerFactory.getLogger(ArtistProfileService.class);
    private static final int PROFILE_PAGE_SIZE = 500;
    private static final int AVATAR_KEY_CACHE_CAPACITY = 4096;
    private static final long AVATAR_KEY_CACHE_TTL_NANOS = 30_000_000_000L;

    private static final int PROFILE_CACHE_CAPACITY = 2048;
    private static final long PROFILE_CACHE_TTL_NANOS = 60_000_000_000L;

    private record CachedAvatarKey(boolean cached, String version, long expiresAtNanos) {}
    private record CachedProfile(Optional<Profile> profile, long expiresAtNanos) {}

    private final JdbcTemplate jdbc;
    private final ArtistDirectoryProjectionService directoryProjection;
    private volatile AssetWriter assetWriter;
    private volatile com.homektv.musicsource.MusicSourceConfigService musicSourceConfigService;
    private volatile com.homektv.musicsource.ProviderRequestRateLimiter rateLimiter;
    private volatile com.homektv.musicsource.ArtistAvatarFallbackChain fallbackChain;
    private final Map<String, CachedAvatarKey> avatarKeyCache = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedAvatarKey> eldest) {
                    return size() > AVATAR_KEY_CACHE_CAPACITY;
                }
            });
    private final Map<String, CachedProfile> profileCache = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedProfile> eldest) {
                    return size() > PROFILE_CACHE_CAPACITY;
                }
            });

    public ArtistProfileService(JdbcTemplate jdbc) {
        this(jdbc, null);
    }

    @Autowired
    public ArtistProfileService(JdbcTemplate jdbc, ArtistDirectoryProjectionService directoryProjection) {
        this.jdbc = jdbc;
        this.directoryProjection = directoryProjection;
    }

    @Autowired(required = false)
    void setAssetWriter(AssetWriter assetWriter) {
        this.assetWriter = assetWriter;
    }

    @Autowired(required = false)
    void setMusicSourceDependencies(com.homektv.musicsource.MusicSourceConfigService musicSourceConfigService,
                                    com.homektv.musicsource.ProviderRequestRateLimiter rateLimiter,
                                    com.homektv.musicsource.ArtistAvatarFallbackChain fallbackChain) {
        this.musicSourceConfigService = musicSourceConfigService;
        this.rateLimiter = rateLimiter;
        this.fallbackChain = fallbackChain;
    }

    /** Creates missing profiles only; reviewed metadata is never overwritten by a scan. */
    @Transactional
    public void ensureProfiles(Collection<String> names) {
        List<ProfileSeed> seeds = names == null ? List.of() : ArtistCreditParser.normalize(names).stream()
                .map(name -> new ProfileSeed(
                        ArtistCreditParser.key(name),
                        name,
                        ArtistKindClassifier.classify(name).name(),
                        PinyinUtil.fullPinyin(name),
                        PinyinUtil.initials(name)))
                .filter(seed -> !seed.artistKey().isBlank())
                .toList();
        if (seeds.isEmpty()) return;
        try {
            jdbc.batchUpdate("""
                    INSERT INTO artist_profiles(
                        artist_key, display_name, artist_kind, pinyin, initials,
                        gender, gender_status, avatar_status, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, '未知', 'UNREVIEWED', 'PENDING', now(), now())
                    ON CONFLICT (artist_key) DO NOTHING
                    """, seeds, seeds.size(), (statement, seed) -> {
                statement.setString(1, seed.artistKey());
                statement.setString(2, seed.displayName());
                statement.setString(3, seed.artistKind());
                statement.setString(4, seed.pinyin());
                statement.setString(5, seed.initials());
            });
        } catch (DataAccessException failure) {
            // The song index remains usable during a rolling deployment where
            // the new migration has not reached this process yet.
            log.warn("artist profile upsert skipped: {}", failure.getMessage());
        }
    }

    /** Idempotently backfills profiles from independent credits and legacy song values. */
    public int backfillFromSongs() {
        try {
            int processed = 0;
            String lastName = "";
            while (true) {
                List<String> names = jdbc.query("""
                        SELECT artist_name
                        FROM (
                            SELECT sa.artist_name
                            FROM song_artists sa
                            JOIN songs s ON s.id = sa.song_id
                            WHERE s.status = 'ok'
                              AND trim(sa.artist_name) <> ''
                            UNION
                            SELECT s.artist
                            FROM songs s
                            WHERE s.status = 'ok'
                              AND trim(coalesce(s.artist, '')) <> ''
                              AND NOT EXISTS (SELECT 1 FROM song_artists sa WHERE sa.song_id = s.id)
                        ) names
                        WHERE artist_name > ?
                          AND NOT EXISTS (
                              SELECT 1
                              FROM artist_profiles profile
                              WHERE profile.artist_key = lower(regexp_replace(
                                  trim(names.artist_name), '[[:space:]]+', '', 'g'))
                          )
                        ORDER BY artist_name
                        LIMIT ?
                        """, (rs, index) -> rs.getString(1), lastName, PROFILE_PAGE_SIZE);
                if (names == null || names.isEmpty()) return processed;
                ensureProfiles(names);
                processed += names.size();
                String nextName = names.getLast();
                // The database's ORDER BY/collation is authoritative here. The
                // next query uses the exact last value with a strict `>`
                // boundary, so a Java collation comparison must not terminate
                // a valid page early.
                if (nextName == null || nextName.equals(lastName) || names.size() < PROFILE_PAGE_SIZE) {
                    return processed;
                }
                lastName = nextName;
            }
        } catch (DataAccessException failure) {
            log.warn("artist profile backfill skipped: {}", failure.getMessage());
            return 0;
        }
    }

    /**
     * Removes orphaned artist_profiles rows whose display name parses into
     * multiple independent credits and is no longer referenced by any valid song.
     */
    public int pruneObsoleteCombinedProfiles() {
        try {
            List<ProfileCandidate> orphans = jdbc.query("""
                    SELECT p.artist_key, p.display_name
                    FROM artist_profiles p
                    WHERE NOT EXISTS (
                        SELECT 1
                        FROM song_artists sa
                        JOIN songs s ON s.id = sa.song_id
                        WHERE sa.artist_key = p.artist_key
                          AND s.status = 'ok'
                    )
                      AND NOT EXISTS (
                        SELECT 1
                        FROM songs s
                        WHERE s.status = 'ok'
                          AND lower(regexp_replace(trim(s.artist), '[[:space:]]+', '', 'g')) = p.artist_key
                          AND NOT EXISTS (SELECT 1 FROM song_artists sa2 WHERE sa2.song_id = s.id)
                    )
                    """, (rs, index) -> new ProfileCandidate(
                    rs.getString("artist_key"),
                    rs.getString("display_name")));
            if (orphans == null || orphans.isEmpty()) return 0;

            List<String> keysToDelete = orphans.stream()
                    .filter(candidate -> candidate.displayName() != null
                            && ArtistCreditParser.parse(candidate.displayName()).size() > 1)
                    .map(ProfileCandidate::artistKey)
                    .filter(key -> key != null && !key.isBlank())
                    .toList();
            if (keysToDelete.isEmpty()) return 0;

            jdbc.batchUpdate(
                    "DELETE FROM artist_profiles WHERE artist_key = ?",
                    keysToDelete,
                    keysToDelete.size(),
                    (statement, artistKey) -> statement.setString(1, artistKey));
            log.info("pruned {} obsolete combined artist profile(s)", keysToDelete.size());
            return keysToDelete.size();
        } catch (DataAccessException failure) {
            log.warn("obsolete combined profile cleanup skipped: {}", failure.getMessage());
            return 0;
        }
    }

    private record ProfileCandidate(String artistKey, String displayName) {}

    public Optional<Profile> find(String artistKey) {
        if (artistKey == null || artistKey.isBlank()) return Optional.empty();
        long now = System.nanoTime();
        CachedProfile cached = profileCache.get(artistKey);
        if (cached != null && now < cached.expiresAtNanos()) {
            return cached.profile();
        }
        List<Profile> rows = jdbc.query("""
                SELECT artist_key, display_name, artist_kind, avatar_path,
                       avatar_provider, avatar_external_id, avatar_status
                FROM artist_profiles WHERE artist_key=?
                """, (rs, index) -> new Profile(
                rs.getString("artist_key"), rs.getString("display_name"),
                rs.getString("artist_kind"), rs.getString("avatar_path"),
                rs.getString("avatar_provider"), rs.getString("avatar_external_id"),
                rs.getString("avatar_status")), artistKey);
        Optional<Profile> found = rows.stream().findFirst();
        profileCache.put(artistKey, new CachedProfile(found, now + PROFILE_CACHE_TTL_NANOS));
        return found;
    }

    @Transactional
    public boolean setAvatarReady(String artistKey, String provider, String path) {
        return setAvatarReady(artistKey, provider, path, 1);
    }

    @Transactional
    public boolean setAvatarReady(String artistKey, String provider, String path, int cropVersion) {
        int safeCropVersion = Math.max(0, cropVersion);
        boolean changed = jdbc.update("""
                UPDATE artist_profiles
                SET avatar_path=?, avatar_provider=?, avatar_status='READY',
                    avatar_error=NULL, avatar_crop_version=?, updated_at=now()
                WHERE artist_key=?
                """, path, provider, safeCropVersion, artistKey) > 0;
        if (changed) {
            evictCachedAvatarKey(artistKey);
            try {
                jdbc.update("""
                        UPDATE artist_avatar_jobs
                        SET status='SKIPPED', last_error='已获取有效头像', updated_at=now()
                        WHERE artist_key=? AND status='PENDING'
                        """, artistKey);
            } catch (DataAccessException ignored) {}
            if (directoryProjection != null) {
                directoryProjection.updateAvatarPathAfterCommit(artistKey, path);
            }
        }
        return changed;
    }

    public List<Profile> unresolvedProfiles(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 50_000));
        try {
            return jdbc.query("""
                    SELECT artist_key, display_name, artist_kind, avatar_path,
                           avatar_provider, avatar_external_id, avatar_status
                    FROM artist_profiles
                    WHERE artist_kind IN ('PERSON', 'GROUP')
                      AND (avatar_path IS NULL OR trim(avatar_path) = '' OR avatar_status <> 'READY')
                    ORDER BY updated_at, artist_key
                    LIMIT ?
                    """, (rs, index) -> new Profile(
                    rs.getString("artist_key"), rs.getString("display_name"),
                    rs.getString("artist_kind"), rs.getString("avatar_path"),
                    rs.getString("avatar_provider"), rs.getString("avatar_external_id"),
                    rs.getString("avatar_status")), safeLimit);
        } catch (DataAccessException failure) {
            log.debug("unresolved artist profiles lookup unavailable: {}", failure.getMessage());
            return List.of();
        }
    }

    @Transactional
    public boolean markAvatarReadyIfClaimed(String artistKey, String provider, String externalId, String path,
                                            long jobId, String claimToken) {
        boolean changed = jdbc.update("""
                UPDATE artist_profiles
                SET avatar_path=?, avatar_provider=?, avatar_external_id=?,
                    avatar_status='READY', avatar_error=NULL, avatar_crop_version=1, updated_at=now()
                WHERE artist_key=?
                AND EXISTS (
                    SELECT 1 FROM artist_avatar_jobs job
                    WHERE job.id=? AND job.artist_key=artist_profiles.artist_key
                        AND job.status='PROCESSING' AND job.claim_token=?::uuid
                )
                """, path, provider, externalId, artistKey, jobId, claimToken) > 0;
        if (changed) {
            evictCachedAvatarKey(artistKey);
            if (directoryProjection != null) {
                directoryProjection.updateAvatarPathAfterCommit(artistKey, path);
            }
        }
        return changed;
    }

    @Transactional
    public void setGender(String displayName, String gender) {
        String artistKey = ArtistCreditParser.key(displayName);
        if (artistKey.isBlank() || gender == null || gender.isBlank()) return;
        ensureProfiles(List.of(displayName));
        int updated = jdbc.update("""
                UPDATE artist_profiles
                SET gender=?, gender_status='MANUAL', updated_at=now()
                WHERE artist_key=?
                """, gender, artistKey);
        if (updated > 0 && directoryProjection != null) {
            directoryProjection.updateGenderAfterCommit(artistKey, gender, !"未知".equals(gender));
        }
    }

    @Transactional
    public boolean markAvatarStatusIfClaimed(String artistKey, String status, String error,
                                             long jobId, String claimToken) {
        return jdbc.update("""
                UPDATE artist_profiles
                SET avatar_status=?, avatar_error=?, avatar_attempts=avatar_attempts+1, updated_at=now()
                WHERE artist_key=?
                  AND EXISTS (
                      SELECT 1 FROM artist_avatar_jobs job
                      WHERE job.id=? AND job.artist_key=artist_profiles.artist_key
                        AND job.status='PROCESSING' AND job.claim_token=?::uuid
                  )
                """, status, error, artistKey, jobId, claimToken) > 0;
    }

    public List<String> pendingAvatarKeys(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 10_000));
        try {
            return jdbc.query("""
                    SELECT artist_profiles.artist_key FROM artist_profiles
                    LEFT JOIN artist_directory_stats dir ON dir.artist_key = artist_profiles.artist_key
                    WHERE artist_profiles.artist_kind IN ('PERSON', 'GROUP')
                      AND artist_profiles.avatar_status IN ('PENDING', 'RETRY')
                      AND NOT EXISTS (
                          SELECT 1 FROM artist_avatar_jobs job
                          WHERE job.artist_key = artist_profiles.artist_key
                      )
                    ORDER BY COALESCE(dir.song_count, 0) DESC, artist_profiles.updated_at, artist_profiles.artist_key
                    LIMIT ?
                    """, (rs, index) -> rs.getString(1), safeLimit);
        } catch (DataAccessException failure) {
            log.debug("pending artist avatar lookup unavailable: {}", failure.getMessage());
            return List.of();
        }
    }

    /** Returns song-count priority map for scheduling popular artists ahead of rare entries. */
    public Map<String, Integer> artistSongPriorities(Collection<String> artistKeys) {
        if (artistKeys == null || artistKeys.isEmpty()) return Map.of();
        try {
            List<String> keys = artistKeys.stream()
                    .filter(k -> k != null && !k.isBlank())
                    .distinct()
                    .limit(10_000)
                    .toList();
            if (keys.isEmpty()) return Map.of();
            Map<String, Integer> result = new LinkedHashMap<>();
            for (int start = 0; start < keys.size(); start += PROFILE_PAGE_SIZE) {
                List<String> batch = keys.subList(start, Math.min(keys.size(), start + PROFILE_PAGE_SIZE));
                String placeholders = String.join(",", java.util.Collections.nCopies(batch.size(), "?"));
                jdbc.query(
                        "SELECT artist_key, song_count FROM artist_directory_stats WHERE artist_key IN (" + placeholders + ")",
                        rs -> {
                            result.put(rs.getString("artist_key"), Math.max(0, rs.getInt("song_count")));
                        },
                        batch.toArray());
            }
            return result;
        } catch (DataAccessException failure) {
            return Map.of();
        }
    }

    /** Requeues one artist profile for fresh avatar scraping (clearing terminal error state). */
    @Transactional
    public boolean resetSingleArtistForScrape(String artistKey) {
        if (artistKey == null || artistKey.isBlank()) return false;
        int updated = jdbc.update("""
                UPDATE artist_profiles
                SET avatar_path=NULL, avatar_provider=NULL, avatar_external_id=NULL,
                    avatar_status='PENDING', avatar_error=NULL, avatar_crop_version=0, updated_at=now()
                WHERE artist_key=? AND artist_kind IN ('PERSON', 'GROUP')
                """, artistKey);
        if (updated > 0) {
            evictCachedAvatarKey(artistKey);
            if (directoryProjection != null) {
                directoryProjection.updateAvatarPathAfterCommit(artistKey, null);
            }
        }
        return updated > 0;
    }

    static final int MISSING_AVATAR_GUARD_MIN_READY = 20;
    static final double MISSING_AVATAR_GUARD_MAX_RATIO = 0.50d;

    /**
     * Repairs stale READY artist profiles whose cached avatar files are missing on disk
     * (e.g. after upgrading a container whose data directory was previously ephemeral),
     * guarded by a mount-glitch circuit breaker to avoid wiping progress when /data is mis-mounted.
     */
    public int requeueMissingCachedAvatars(AssetWriter assets) {
        if (assets == null || !assets.isCacheStorageAvailable()) return 0;
        final int pageSize = 1000;
        int totalReady = 0;
        List<String> allMissingKeys = new java.util.ArrayList<>();
        String lastKey = "";
        try {
            while (true) {
                List<MissingAvatarCandidate> candidates = jdbc.query("""
                        SELECT artist_key, avatar_path
                        FROM artist_profiles
                        WHERE artist_kind IN ('PERSON', 'GROUP')
                          AND avatar_status = 'READY'
                          AND avatar_path IS NOT NULL
                          AND trim(avatar_path) <> ''
                          AND artist_key > ?
                        ORDER BY artist_key
                        LIMIT ?
                        """, (rs, index) -> new MissingAvatarCandidate(
                        rs.getString("artist_key"), rs.getString("avatar_path")), lastKey, pageSize);
                if (candidates == null || candidates.isEmpty()) break;
                totalReady += candidates.size();
                String nextKey = candidates.getLast().artistKey();
                candidates.stream()
                        .filter(candidate -> !assets.isReadableCache(candidate.avatarPath()))
                        .map(MissingAvatarCandidate::artistKey)
                        .forEach(allMissingKeys::add);
                if (nextKey == null || nextKey.equals(lastKey) || candidates.size() < pageSize) break;
                lastKey = nextKey;
            }
            if (allMissingKeys.isEmpty()) return 0;

            double missingRatio = totalReady > 0 ? (double) allMissingKeys.size() / totalReady : 0d;
            if (totalReady >= MISSING_AVATAR_GUARD_MIN_READY && missingRatio >= MISSING_AVATAR_GUARD_MAX_RATIO) {
                log.warn("检测到歌手头像缺图异常熔断（READY 共 {} 位，缺失 {}/{} = {}%），疑似 /data 卷挂载错位或权限异常，已跳过重置以保留既有刮削进度，请检查 KTV_DATA_PATH={}",
                        totalReady, allMissingKeys.size(), totalReady, Math.round(missingRatio * 100),
                        assets.dataRootForCleanup());
                return 0;
            }

            int resetCount = 0;
            for (int start = 0; start < allMissingKeys.size(); start += pageSize) {
                List<String> batch = allMissingKeys.subList(start, Math.min(allMissingKeys.size(), start + pageSize));
                jdbc.batchUpdate("""
                        UPDATE artist_profiles
                        SET avatar_path=NULL, avatar_status='PENDING', avatar_error=NULL, avatar_crop_version=0, updated_at=now()
                        WHERE artist_key=? AND avatar_status='READY'
                        """, batch, batch.size(), (statement, key) -> statement.setString(1, key));
                try {
                    jdbc.batchUpdate("""
                            DELETE FROM artist_avatar_jobs
                            WHERE artist_key=? AND status IN ('SKIPPED', 'FAILED', 'REVIEW')
                            """, batch, batch.size(), (statement, key) -> statement.setString(1, key));
                } catch (DataAccessException ignored) {}
                try {
                    jdbc.batchUpdate("""
                            UPDATE artist_directory_stats
                            SET avatar_path=NULL, updated_at=now()
                            WHERE artist_key=?
                            """, batch, batch.size(), (statement, key) -> statement.setString(1, key));
                } catch (DataAccessException ignored) {}
                resetCount += batch.size();
            }
            if (resetCount > 0) {
                avatarKeyCache.clear();
                profileCache.clear();
                log.info("reset {} stale READY artist avatar(s) with missing cache files", resetCount);
            }
            return resetCount;
        } catch (DataAccessException failure) {
            log.debug("missing artist avatar verification skipped: {}", failure.getMessage());
            return 0;
        }
    }

    private record MissingAvatarCandidate(String artistKey, String avatarPath) {}

    /**
     * Checks previously cached NetEase avatars and resets flat grey silhouette placeholders
     * so the repaired pipeline can re-scrape real artist portraits.
     */
    public int requeueSuspectNeteasePlaceholders(AssetWriter assets, int limit) {
        if (assets == null || !assets.isCacheStorageAvailable()) return 0;
        int safeLimit = Math.max(1, Math.min(limit, 1000));
        try {
            List<Profile> candidates = jdbc.query("""
                    SELECT artist_key, display_name, artist_kind, avatar_path,
                           avatar_provider, avatar_external_id, avatar_status
                    FROM artist_profiles
                    WHERE artist_kind IN ('PERSON', 'GROUP')
                      AND avatar_status = 'READY'
                      AND avatar_provider = 'NETEASE'
                      AND avatar_path IS NOT NULL
                    ORDER BY updated_at ASC
                    LIMIT ?
                    """, (rs, index) -> new Profile(
                    rs.getString("artist_key"), rs.getString("display_name"),
                    rs.getString("artist_kind"), rs.getString("avatar_path"),
                    rs.getString("avatar_provider"), rs.getString("avatar_external_id"),
                    rs.getString("avatar_status")), safeLimit);
            int resetCount = 0;
            for (Profile profile : candidates) {
                var path = assets.readableCachePath(profile.avatarPath()).orElse(null);
                // Missing cache files are governed by requeueMissingCachedAvatars + circuit breaker, not wiped here.
                if (path != null && !com.homektv.musicsource.AvatarImageQualityValidator.isUsableCachedAvatarFile(path)) {
                    if (resetSingleArtistForScrape(profile.artistKey())) {
                        assets.deleteReadableCache(profile.avatarPath());
                        jdbc.update("DELETE FROM artist_avatar_jobs WHERE artist_key=?", profile.artistKey());
                        resetCount++;
                    }
                }
            }
            if (resetCount > 0) {
                log.info("reset {} suspect NetEase placeholder artist avatar(s) for re-scraping", resetCount);
            }
            return resetCount;
        } catch (DataAccessException failure) {
            log.debug("placeholder avatar verification skipped: {}", failure.getMessage());
            return 0;
        }
    }

    public List<Profile> findPendingRecropProfiles(int limit, int targetCropVersion) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        try {
            return jdbc.query("""
                    SELECT p.artist_key, p.display_name, p.artist_kind, p.avatar_path,
                           p.avatar_provider, p.avatar_external_id, p.avatar_status
                    FROM artist_profiles p
                    LEFT JOIN artist_directory_stats dir ON dir.artist_key = p.artist_key
                    WHERE p.artist_kind IN ('PERSON', 'GROUP')
                      AND p.avatar_status = 'READY'
                      AND p.avatar_path IS NOT NULL
                      AND trim(p.avatar_path) <> ''
                      AND p.avatar_crop_version < ?
                    ORDER BY COALESCE(dir.song_count, 0) DESC, p.updated_at ASC, p.artist_key ASC
                    LIMIT ?
                    """, (rs, index) -> new Profile(
                    rs.getString("artist_key"), rs.getString("display_name"),
                    rs.getString("artist_kind"), rs.getString("avatar_path"),
                    rs.getString("avatar_provider"), rs.getString("avatar_external_id"),
                    rs.getString("avatar_status")), targetCropVersion, safeLimit);
        } catch (DataAccessException failure) {
            log.debug("pending avatar recrop lookup unavailable: {}", failure.getMessage());
            return List.of();
        }
    }

    @Transactional
    public boolean markAvatarRecropped(String artistKey, String expectedOldPath, String newPath, int cropVersion) {
        if (artistKey == null || expectedOldPath == null || newPath == null) return false;
        boolean changed = jdbc.update("""
                UPDATE artist_profiles
                SET avatar_path=?, avatar_crop_version=?, updated_at=now()
                WHERE artist_key=? AND avatar_status='READY' AND avatar_path=?
                """, newPath, cropVersion, artistKey, expectedOldPath) > 0;
        if (changed) {
            evictCachedAvatarKey(artistKey);
            if (directoryProjection != null && !newPath.equals(expectedOldPath)) {
                directoryProjection.updateAvatarPathAfterCommit(artistKey, newPath);
            }
        }
        return changed;
    }

    @Transactional
    public boolean markAvatarCropVersionIfUnchanged(String artistKey, String expectedPath, int cropVersion) {
        if (artistKey == null || expectedPath == null) return false;
        return jdbc.update("""
                UPDATE artist_profiles
                SET avatar_crop_version=?, updated_at=now()
                WHERE artist_key=? AND avatar_path=?
                """, cropVersion, artistKey, expectedPath) > 0;
    }

    public long countProfilesUsingAvatarPath(String avatarPath) {
        if (avatarPath == null || avatarPath.isBlank()) return 0L;
        try {
            Long count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM artist_profiles WHERE avatar_path=?",
                    Long.class, avatarPath);
            return count == null ? 0L : count;
        } catch (DataAccessException failure) {
            return 1L;
        }
    }

    public Map<String, Object> avatarProgressSummary() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            jdbc.query("""
                    SELECT
                        COUNT(*) FILTER (WHERE artist_kind IN ('PERSON', 'GROUP')) AS total_artists,
                        COUNT(*) FILTER (WHERE artist_kind IN ('PERSON', 'GROUP') AND avatar_status = 'READY'
                                         AND avatar_path IS NOT NULL AND trim(avatar_path) <> '') AS ready_count,
                        COUNT(*) FILTER (WHERE artist_kind IN ('PERSON', 'GROUP') AND avatar_status = 'AUTO_INITIAL') AS auto_initial_count,
                        COUNT(*) FILTER (WHERE artist_kind IN ('PERSON', 'GROUP') AND avatar_status IN ('PENDING', 'RETRY')) AS pending_count,
                        COUNT(*) FILTER (WHERE artist_kind IN ('PERSON', 'GROUP') AND avatar_status IN ('REVIEW', 'FAILED')
                                         AND (avatar_path IS NULL OR trim(avatar_path) = '')) AS unresolved_count
                    FROM artist_profiles
                    """, rs -> {
                out.put("totalArtists", rs.getLong("total_artists"));
                out.put("readyCount", rs.getLong("ready_count"));
                out.put("autoInitialCount", rs.getLong("auto_initial_count"));
                out.put("pendingCount", rs.getLong("pending_count"));
                out.put("unresolvedCount", rs.getLong("unresolved_count"));
            });
            Long queuedJobs = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM artist_avatar_jobs WHERE status IN ('PENDING', 'PROCESSING')",
                    Long.class);
            out.put("queuedJobs", queuedJobs == null ? 0L : queuedJobs);

            Long queuedArtists = jdbc.queryForObject(
                    "SELECT COUNT(DISTINCT artist_key) FROM artist_avatar_jobs WHERE status IN ('PENDING', 'PROCESSING')",
                    Long.class);
            out.put("queuedArtists", queuedArtists == null ? 0L : queuedArtists);

            try {
                Long recropPendingCount = jdbc.queryForObject("""
                        SELECT COUNT(*)
                        FROM artist_profiles
                        WHERE artist_kind IN ('PERSON', 'GROUP')
                          AND avatar_status = 'READY'
                          AND avatar_path IS NOT NULL
                          AND trim(avatar_path) <> ''
                          AND avatar_crop_version < 1
                        """, Long.class);
                out.put("recropPendingCount", recropPendingCount == null ? 0L : recropPendingCount);
            } catch (DataAccessException ignored) {
                out.put("recropPendingCount", 0L);
            }

            List<Map<String, Object>> recentErrors = jdbc.query("""
                    SELECT job.artist_key, job.provider, job.last_error, job.updated_at
                    FROM artist_avatar_jobs job
                    JOIN artist_profiles p ON p.artist_key = job.artist_key
                    WHERE job.last_error IS NOT NULL AND trim(job.last_error) <> ''
                      AND p.avatar_status NOT IN ('READY', 'AUTO_INITIAL')
                      AND (
                          (job.status IN ('FAILED', 'REVIEW')
                           AND NOT EXISTS (
                               SELECT 1 FROM artist_avatar_jobs active
                               WHERE active.artist_key = job.artist_key
                                 AND active.status IN ('PENDING', 'PROCESSING')
                           ))
                          OR job.status = 'PENDING'
                      )
                    ORDER BY CASE WHEN job.status IN ('FAILED', 'REVIEW') THEN 0 ELSE 1 END,
                             job.updated_at DESC
                    LIMIT 5
                    """, (rs, index) -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("artistKey", rs.getString("artist_key"));
                row.put("provider", rs.getString("provider"));
                row.put("lastError", rs.getString("last_error"));
                return row;
            });
            out.put("recentErrors", recentErrors);
        } catch (DataAccessException failure) {
            out.putIfAbsent("totalArtists", 0L);
            out.putIfAbsent("readyCount", 0L);
            out.putIfAbsent("autoInitialCount", 0L);
            out.putIfAbsent("pendingCount", 0L);
            out.putIfAbsent("unresolvedCount", 0L);
            out.putIfAbsent("queuedJobs", 0L);
            out.putIfAbsent("queuedArtists", 0L);
            out.putIfAbsent("recropPendingCount", 0L);
            out.putIfAbsent("recentErrors", List.of());
        }
        if (assetWriter != null) {
            var cache = assetWriter.artistCoverCacheSummary();
            out.put("cacheUsedBytes", cache.usedBytes());
            out.put("cacheLimitBytes", cache.limitBytes());
            out.put("cacheFull", cache.full());
            long queued = ((Number) out.getOrDefault("queuedArtists", 0L)).longValue();
            if (cache.full() && queued > 0) {
                out.put("blockedReason", ArtistAvatarWorker.CAPACITY_FULL_MESSAGE);
            }
        }
        if (!out.containsKey("blockedReason")) {
            long queued = ((Number) out.getOrDefault("queuedArtists", 0L)).longValue();
            if (queued > 0) {
                String liveBlock = resolveLiveAvatarBlocker();
                if (liveBlock != null) {
                    out.put("blockedReason", liveBlock);
                }
            }
        }
        return out;
    }

    private String resolveLiveAvatarBlocker() {
        if (musicSourceConfigService == null) {
            return null;
        }
        com.homektv.musicsource.MusicSourceConfig config;
        try {
            config = musicSourceConfigService.getConfig();
        } catch (RuntimeException failure) {
            return null;
        }
        if (config == null) {
            return null;
        }
        if (!config.enabled()) {
            return "音乐元数据服务未启用，无法在线刮削头像";
        }
        var providers = config.providers();
        if (providers == null || providers.isEmpty()) {
            if (fallbackChain != null && !fallbackChain.hasRunnableBudget()) {
                return "未启用在线音乐平台，且兜底图源不可用或今日配额已满";
            }
            return null;
        }
        if (rateLimiter != null) {
            var snapshots = rateLimiter.snapshotStates();
            boolean anyPrimaryAvailable = false;
            for (var provider : providers) {
                var snapshot = snapshots.get(provider);
                if (snapshot == null || snapshot.availableNow()) {
                    anyPrimaryAvailable = true;
                    break;
                }
            }
            if (!anyPrimaryAvailable) {
                return "所有已启用的音乐平台均处于冷却或限额状态，等待恢复或可重置冷却";
            }
        }
        return null;
    }

    /** Profiles that may be retried after an explicit provider configuration change. */
    public List<String> unresolvedAvatarKeys(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 10_000));
        try {
            return jdbc.query("""
                    SELECT artist_profiles.artist_key FROM artist_profiles
                    LEFT JOIN artist_directory_stats dir ON dir.artist_key = artist_profiles.artist_key
                    WHERE artist_profiles.artist_kind IN ('PERSON', 'GROUP')
                      AND (artist_profiles.avatar_status IN ('PENDING', 'RETRY', 'REVIEW', 'SKIPPED', 'FAILED', 'AUTO_INITIAL')
                           OR artist_profiles.avatar_path IS NULL OR trim(artist_profiles.avatar_path) = '')
                      AND (artist_profiles.avatar_status <> 'READY' OR artist_profiles.avatar_path IS NULL)
                    ORDER BY COALESCE(dir.song_count, 0) DESC, artist_profiles.updated_at, artist_profiles.artist_key
                    LIMIT ?
                    """, (rs, index) -> rs.getString(1), safeLimit);
        } catch (DataAccessException failure) {
            log.debug("unresolved artist avatar lookup unavailable: {}", failure.getMessage());
            return List.of();
        }
    }

    public record Profile(String artistKey, String displayName, String artistKind,
                          String avatarPath, String avatarProvider,
                          String avatarExternalId, String avatarStatus) {}

    public record AvatarDiagnostic(String avatarStatus, String avatarProvider, String avatarError) {}

    public Map<String, AvatarDiagnostic> avatarDiagnostics(Collection<String> artistKeys) {
        if (artistKeys == null || artistKeys.isEmpty()) return Map.of();
        try {
            List<String> keys = artistKeys.stream()
                    .filter(k -> k != null && !k.isBlank())
                    .distinct()
                    .limit(PROFILE_PAGE_SIZE)
                    .toList();
            if (keys.isEmpty()) return Map.of();
            String placeholders = String.join(",", java.util.Collections.nCopies(keys.size(), "?"));
            Map<String, AvatarDiagnostic> out = new LinkedHashMap<>();
            jdbc.query(
                    "SELECT artist_key, avatar_status, avatar_provider, avatar_error FROM artist_profiles WHERE artist_key IN ("
                            + placeholders + ")",
                    rs -> {
                        out.put(rs.getString("artist_key"), new AvatarDiagnostic(
                                rs.getString("avatar_status"),
                                rs.getString("avatar_provider"),
                                rs.getString("avatar_error")));
                    },
                    keys.toArray());
            return out;
        } catch (DataAccessException failure) {
            return Map.of();
        }
    }

    private void evictCachedAvatarKey(String artistKey) {
        if (artistKey != null && !artistKey.isBlank()) {
            avatarKeyCache.remove(artistKey);
            profileCache.remove(artistKey);
        }
    }

    public Optional<java.util.Set<String>> findCachedAvatarKeys(Collection<String> artistKeys) {
        return findCachedAvatarVersions(artistKeys).map(Map::keySet);
    }

    /** Returns artistKey -> version token (empty string when version metadata is unavailable). */
    public Optional<Map<String, String>> findCachedAvatarVersions(Collection<String> artistKeys) {
        if (artistKeys == null || artistKeys.isEmpty()) return Optional.of(Map.of());
        List<String> keys = artistKeys.stream()
                .filter(k -> k != null && !k.isBlank())
                .distinct()
                .toList();
        if (keys.isEmpty()) return Optional.of(Map.of());
        long now = System.nanoTime();
        Map<String, String> cached = new java.util.HashMap<>();
        java.util.List<String> keysToQuery = new java.util.ArrayList<>();
        for (String key : keys) {
            CachedAvatarKey entry = avatarKeyCache.get(key);
            if (entry != null && now < entry.expiresAtNanos()) {
                if (entry.cached()) cached.put(key, entry.version());
            } else {
                keysToQuery.add(key);
            }
        }
        if (keysToQuery.isEmpty()) {
            return Optional.of(cached);
        }
        try {
            Map<String, String> freshlyCached = new java.util.HashMap<>();
            for (int start = 0; start < keysToQuery.size(); start += PROFILE_PAGE_SIZE) {
                List<String> batch = keysToQuery.subList(start, Math.min(keysToQuery.size(), start + PROFILE_PAGE_SIZE));
                String placeholders = String.join(",", java.util.Collections.nCopies(batch.size(), "?"));
                jdbc.query(
                        "SELECT artist_key, avatar_path, avatar_crop_version FROM artist_profiles WHERE artist_key IN (" + placeholders
                                + ") AND avatar_path IS NOT NULL AND trim(avatar_path) <> ''",
                        rs -> {
                            String key = rs.getString("artist_key");
                            if (key != null && !key.isBlank()) {
                                String version = "";
                                try {
                                    String avatarPath = rs.getString("avatar_path");
                                    int cropVersion = rs.getInt("avatar_crop_version");
                                    String token = ArtistAvatarUrl.versionToken(avatarPath, cropVersion);
                                    if (token != null) version = token;
                                } catch (java.sql.SQLException ignored) {
                                    // Legacy mock ResultSets may only expose artist_key.
                                }
                                freshlyCached.put(key, version);
                            }
                        },
                        batch.toArray());
            }
            long expiresAt = System.nanoTime() + AVATAR_KEY_CACHE_TTL_NANOS;
            for (String key : keysToQuery) {
                String version = freshlyCached.get(key);
                boolean hasAvatar = version != null;
                avatarKeyCache.put(key, new CachedAvatarKey(hasAvatar, hasAvatar ? version : "", expiresAt));
                if (hasAvatar) cached.put(key, version);
            }
            return Optional.of(cached);
        } catch (DataAccessException failure) {
            return Optional.empty();
        }
    }

    /** Batch-filters SongDto artistAvatarUrl to only artists that actually have a cached avatar. */
    public List<SongDto> resolveSongAvatars(List<SongDto> songs) {
        if (songs == null || songs.isEmpty()) return songs;
        List<String> keys = songs.stream()
                .filter(Objects::nonNull)
                .filter(dto -> dto.artistAvatarUrl() != null && !dto.artistAvatarUrl().isBlank())
                .map(dto -> ArtistAvatarUrl.primaryArtistKey(dto.artist()))
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (keys.isEmpty()) return songs;
        Optional<Map<String, String>> cachedOpt = findCachedAvatarVersions(keys);
        if (cachedOpt.isEmpty()) return songs;
        Map<String, String> cached = cachedOpt.get();
        return songs.stream()
                .map(dto -> {
                    if (dto == null || dto.artistAvatarUrl() == null || dto.artistAvatarUrl().isBlank()) return dto;
                    String key = ArtistAvatarUrl.primaryArtistKey(dto.artist());
                    if (key != null && cached.containsKey(key)) {
                        String version = cached.get(key);
                        if (version != null && !version.isEmpty()) {
                            return dto.withArtistAvatarUrl(ArtistAvatarUrl.forKey(key, version));
                        }
                        return dto;
                    }
                    return dto.withArtistAvatarUrl(null);
                })
                .toList();
    }

    /** Filters one SongDetailDto artistAvatarUrl so uncached artists stay null instead of 404ing. */
    public SongDetailDto resolveSongDetailAvatar(SongDetailDto detail) {
        if (detail == null || detail.artistAvatarUrl() == null || detail.artistAvatarUrl().isBlank()) return detail;
        String key = ArtistAvatarUrl.primaryArtistKey(detail.artist());
        if (key == null) return detail.withArtistAvatarUrl(null);
        Optional<Map<String, String>> cachedOpt = findCachedAvatarVersions(List.of(key));
        if (cachedOpt.isEmpty()) return detail;
        Map<String, String> cached = cachedOpt.get();
        if (!cached.containsKey(key)) return detail.withArtistAvatarUrl(null);
        String version = cached.get(key);
        return (version != null && !version.isEmpty())
                ? detail.withArtistAvatarUrl(ArtistAvatarUrl.forKey(key, version))
                : detail;
    }

    /** Batch-resolves verified artist avatar URLs keyed by artistKey for arbitrary song credits. */
    public Map<String, String> resolveAvatarUrlsForCredits(Collection<String> credits) {
        if (credits == null || credits.isEmpty()) return Map.of();
        Map<String, String> keyByCredit = new LinkedHashMap<>();
        List<String> keys = new java.util.ArrayList<>();
        for (String credit : credits) {
            if (credit == null || credit.isBlank() || keyByCredit.containsKey(credit)) continue;
            String key = ArtistAvatarUrl.primaryArtistKey(credit);
            if (key != null) {
                keyByCredit.put(credit, key);
                keys.add(key);
            }
        }
        if (keys.isEmpty()) return Map.of();
        Optional<Map<String, String>> cachedOpt = findCachedAvatarVersions(keys);
        Map<String, String> cached = cachedOpt.orElse(null);
        Map<String, String> out = new LinkedHashMap<>();
        for (var entry : keyByCredit.entrySet()) {
            String key = entry.getValue();
            if (cached == null) {
                out.put(entry.getKey(), ArtistAvatarUrl.forKey(key));
            } else if (cached.containsKey(key)) {
                String version = cached.get(key);
                out.put(entry.getKey(), ArtistAvatarUrl.forKey(key, version));
            }
        }
        return out;
    }

    private record ProfileSeed(String artistKey, String displayName, String artistKind,
                               String pinyin, String initials) {}
}
