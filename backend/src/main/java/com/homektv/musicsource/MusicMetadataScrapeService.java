package com.homektv.musicsource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homektv.domain.Song;
import com.homektv.repo.SongRepository;
import com.homektv.common.ApiException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class MusicMetadataScrapeService {
    private static final int ALL_MODE_PAGE_SIZE = 500;
    private static final Set<String> ITEM_STATUSES = Set.of(
            "PENDING", "PROCESSING", "AUTO_APPLIED", "REVIEW", "MANUAL_APPLIED", "FAILED");
    private final JdbcTemplate jdbc;
    private final SongRepository songRepository;
    private final MusicSourceConfigService configService;
    private final MusicMetadataScrapeWorker worker;
    private final MusicMetadataApplyService applyService;
    private final ObjectMapper mapper;
    private final AtomicBoolean hasActiveReclaimWork = new AtomicBoolean(true);
    private final AtomicBoolean reclaimScheduled = new AtomicBoolean(false);
    private volatile ScheduledFuture<?> pendingReclaim;
    private volatile boolean shuttingDown = false;
    private TaskScheduler taskScheduler;
    private long recoveryDelayMs = 30_000L;
    @PersistenceContext
    private EntityManager entityManager;

    @Autowired(required = false)
    void setTaskScheduler(@Qualifier("taskScheduler") TaskScheduler taskScheduler) {
        this.taskScheduler = taskScheduler;
        if (hasActiveReclaimWork.get()) {
            scheduleReclaimIfActive();
        }
    }

    @Autowired(required = false)
    void setRecoveryDelayMs(@Value("${home-ktv.metadata-scrape.recovery-delay-ms:30000}") long recoveryDelayMs) {
        this.recoveryDelayMs = Math.max(5_000L, recoveryDelayMs);
    }

    @jakarta.annotation.PreDestroy
    void shutdown() {
        shuttingDown = true;
        ScheduledFuture<?> current = this.pendingReclaim;
        this.pendingReclaim = null;
        if (current != null && !current.isDone()) {
            current.cancel(false);
        }
        reclaimScheduled.set(false);
    }

    public MusicMetadataScrapeService(JdbcTemplate jdbc, SongRepository songRepository,
                                      MusicSourceConfigService configService, MusicMetadataScrapeWorker worker,
                                      MusicMetadataApplyService applyService, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.songRepository = songRepository;
        this.configService = configService;
        this.worker = worker;
        this.applyService = applyService;
        this.mapper = mapper;
    }

    void setEntityManager(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Transactional
    public Map<String, Object> start(boolean all, List<Long> requestedIds, Double requestedThreshold) {
        MusicSourceConfig config = configService.getConfig();
        if (!config.enabled() || config.providers().isEmpty())
            throw new ApiException("MUSIC_SOURCES_NOT_CONFIGURED", "请先在系统设置中启用元数据刮削平台");
        // Serialize the active-batch check across application instances. A
        // plain COUNT followed by INSERT allows two containers to start at
        // the same time and duplicate external requests.
        jdbc.queryForObject("SELECT id FROM music_metadata_scrape_lock WHERE id=1 FOR UPDATE", Short.class);
        Integer active = jdbc.queryForObject(
                "SELECT COUNT(*) FROM music_metadata_scrape_batches WHERE status IN ('RUNNING','PAUSED')", Integer.class);
        if (active != null && active > 0)
            throw new ApiException("METADATA_SCRAPE_ACTIVE", "已有刮削任务正在运行或暂停，请先完成当前任务");
        double threshold = requestedThreshold == null ? config.autoApplyThreshold() : requestedThreshold;
        if (threshold < 0.5 || threshold > 1)
            throw new ApiException("METADATA_SCRAPE_THRESHOLD_INVALID", "自动写入阈值必须在 0.5 到 1 之间");
        String batchId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO music_metadata_scrape_batches(id,mode,status,auto_apply_threshold,skipped_existing,started_at,updated_at)
                VALUES (?,?, 'RUNNING',?,0,now(),now())
                """, batchId, all ? "ALL" : "SELECTED", threshold);

        int inserted;
        int skippedExisting;
        if (all) {
            InsertionStats stats = insertAllSongsInBoundedPages(batchId);
            inserted = stats.inserted();
            skippedExisting = stats.skippedExisting();
        } else {
            List<Long> ids = requestedIds == null ? List.of() : requestedIds.stream()
                    .filter(java.util.Objects::nonNull).filter(id -> id > 0).distinct().limit(500).toList();
            if (ids.isEmpty()) throw new ApiException("METADATA_SCRAPE_EMPTY", "请选择至少一首歌曲");
            List<Song> requestedSongs = songRepository.findAllById(ids);
            List<Song> unrecognizedSongs = requestedSongs.stream()
                    .filter(s -> "unrecognized".equalsIgnoreCase(s.getStatus()))
                    .toList();
            if (!requestedSongs.isEmpty() && unrecognizedSongs.size() == requestedSongs.size()) {
                throw new ApiException("UNRECOGNIZED_SONGS_CANNOT_SCRAPE", "选中的歌曲尚未完成基础识别，请先在【曲库管理】中执行【元数据重解析】纠正歌手歌名后再发起刮削");
            }
            Set<Long> alreadyScraped = alreadyScrapedSongIds(requestedSongs.stream().map(Song::getId).toList());
            List<Song> selectableSongs = requestedSongs.stream()
                    .filter(song -> !alreadyScraped.contains(song.getId()))
                    .filter(song -> !"unrecognized".equalsIgnoreCase(song.getStatus()))
                    .toList();
            Set<Long> readySongIds = readySongIds(selectableSongs.stream().map(Song::getId).toList());
            List<Song> notReadySongs = selectableSongs.stream()
                    .filter(song -> !readySongIds.contains(song.getId()))
                    .toList();
            if (!notReadySongs.isEmpty()) {
                throw new ApiException("METADATA_SCRAPE_SONG_NOT_READY",
                        "所选歌曲中有 " + notReadySongs.size() + " 首尚未完成媒体探测，请等待曲库扫描完成后再刮削");
            }
            List<Song> songs = selectableSongs.stream()
                    .filter(song -> readySongIds.contains(song.getId()))
                    .toList();
            skippedExisting = alreadyScraped.size();
            if (!requestedSongs.isEmpty() && songs.isEmpty()) {
                if (!unrecognizedSongs.isEmpty()) {
                    throw new ApiException("METADATA_SCRAPE_SKIPPED_UNRECOGNIZED_AND_COMPLETED",
                            "所选歌曲中包含 " + unrecognizedSongs.size() + " 首未识别与 " + alreadyScraped.size() + " 首已刮削歌曲，无可执行刮削任务");
                }
                throw new ApiException("METADATA_SCRAPE_ALREADY_COMPLETED", "所选歌曲均已刮削，请从 KTV 曲库的单曲“元数据刮削”入口重新刮削");
            }
            if (songs.isEmpty()) throw new ApiException("METADATA_SCRAPE_EMPTY", "KTV 曲库中没有可刮削歌曲");
            insertItems(batchId, songs);
            inserted = songs.size();
            jdbc.update("UPDATE music_metadata_scrape_batches SET mode=?,skipped_existing=?,updated_at=now() WHERE id=?",
                    songs.size() == 1 ? "SINGLE" : "SELECTED", skippedExisting, batchId);
        }
        if (inserted == 0) {
            throw new ApiException("METADATA_SCRAPE_EMPTY", "KTV 曲库中没有可刮削歌曲");
        }
        jdbc.update("UPDATE music_metadata_scrape_batches SET skipped_existing=?,updated_at=now() WHERE id=?",
                skippedExisting, batchId);
        dispatchAfterCommit(batchId);
        return details(batchId, "", 0, 20);
    }

    private InsertionStats insertAllSongsInBoundedPages(String batchId) {
        long lastSongId = 0;
        int inserted = 0;
        int skippedExisting = 0;
        while (true) {
            List<Long> ids = jdbc.query("""
                    SELECT DISTINCT song_id
                    FROM song_files
                    WHERE valid=true
                      AND probe_pending=false
                      AND media_type IS NOT NULL
                      AND TRIM(media_type) <> ''
                      AND LOWER(TRIM(media_type)) <> 'pending_probe'
                      AND song_id>?
                    ORDER BY song_id
                    LIMIT ?
                    """, (rs, index) -> rs.getLong(1), lastSongId, ALL_MODE_PAGE_SIZE);
            if (ids.isEmpty()) break;

            List<Song> requestedSongs = songRepository.findAllById(ids);
            Set<Long> alreadyScraped = alreadyScrapedSongIds(requestedSongs.stream().map(Song::getId).toList());
            List<Song> songs = requestedSongs.stream()
                    .filter(song -> !alreadyScraped.contains(song.getId()))
                    .filter(song -> !"unrecognized".equalsIgnoreCase(song.getStatus()))
                    .toList();
            skippedExisting += alreadyScraped.size();
            insertItems(batchId, songs);
            inserted += songs.size();
            lastSongId = ids.getLast();
            if (entityManager != null) {
                entityManager.clear();
            }
        }
        return new InsertionStats(inserted, skippedExisting);
    }

    private void insertItems(String batchId, List<Song> songs) {
        if (songs.isEmpty()) return;
        jdbc.batchUpdate("""
                INSERT INTO music_metadata_scrape_items(batch_id,song_id,original_title,original_artist,status,updated_at)
                VALUES (?,?,?,?, 'PENDING',now())
                """, songs.stream()
                .map(song -> new Object[]{batchId, song.getId(), song.getTitle(), song.getArtist()})
                .toList());
    }

    private Set<Long> readySongIds(List<Long> songIds) {
        if (songIds.isEmpty()) return Set.of();
        String placeholders = String.join(",", java.util.Collections.nCopies(songIds.size(), "?"));
        String sql = """
                SELECT DISTINCT song_id
                FROM song_files
                WHERE song_id IN (%s)
                  AND valid=true
                  AND probe_pending=false
                  AND media_type IS NOT NULL
                  AND TRIM(media_type) <> ''
                  AND LOWER(TRIM(media_type)) <> 'pending_probe'
                """.formatted(placeholders);
        return new LinkedHashSet<>(jdbc.query(sql, (rs, index) -> rs.getLong(1), songIds.toArray()));
    }

    private record InsertionStats(int inserted, int skippedExisting) {}

    private static final String BATCH_SUMMARY_COLUMNS = """
            id,mode,status,auto_apply_threshold,skipped_existing,created_at,started_at,finished_at,updated_at,
            total_count,auto_applied_count,manual_applied_count,review_count,failed_count,pending_count,processing_count
            """;
    private static final String ITEM_LIST_COLUMNS = """
            id,song_id,original_title,original_artist,status,provider,external_id,match_score,error_message,result_json
            """;

    public Map<String, Object> latest() {
        double defaultThreshold = defaultAutoApplyThreshold();
        Map<String, Object> batch = jdbc.query(
                "SELECT " + BATCH_SUMMARY_COLUMNS + " FROM music_metadata_scrape_batches ORDER BY created_at DESC LIMIT 1",
                rs -> rs.next() ? batchRow(rs) : null);
        if (batch == null) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("exists", false);
            empty.put("defaultAutoApplyThreshold", defaultThreshold);
            return empty;
        }
        Map<String, Object> response = detailsForBatch(batch, "", 0, 20);
        response.put("defaultAutoApplyThreshold", defaultThreshold);
        return response;
    }

    public Map<String, Object> details(String batchId, String status, int page, int size) {
        String filter = normalizeStatusFilter(status);
        Map<String, Object> batch = jdbc.query(
                "SELECT " + BATCH_SUMMARY_COLUMNS + " FROM music_metadata_scrape_batches WHERE id=?",
                rs -> rs.next() ? batchRow(rs) : null, batchId);
        if (batch == null) throw new ApiException("METADATA_SCRAPE_NOT_FOUND", "刮削任务不存在");
        return detailsForBatch(batch, filter, page, size);
    }

    private Map<String, Object> detailsForBatch(Map<String, Object> batch, String filter, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, Math.min(size, 100));
        String batchId = (String) batch.get("batchId");
        long filtered = filteredCount(batch, filter);
        List<Map<String, Object>> items = filter.isEmpty()
                ? jdbc.query("SELECT " + ITEM_LIST_COLUMNS + " FROM music_metadata_scrape_items WHERE batch_id=? ORDER BY id DESC LIMIT ? OFFSET ?",
                (rs, index) -> itemSummaryRow(rs), batchId, safeSize, safePage * safeSize)
                : jdbc.query("SELECT " + ITEM_LIST_COLUMNS + " FROM music_metadata_scrape_items WHERE batch_id=? AND status=? ORDER BY id DESC LIMIT ? OFFSET ?",
                (rs, index) -> itemSummaryRow(rs), batchId, filter, safeSize, safePage * safeSize);
        batch.put("exists", true);
        batch.put("items", items);
        batch.put("page", safePage);
        batch.put("totalPages", Math.max(1, (int) Math.ceil(filtered / (double) safeSize)));
        return batch;
    }

    private static String normalizeStatusFilter(String status) {
        String filter = status == null ? "" : status.strip().toUpperCase();
        if (!filter.isEmpty() && !ITEM_STATUSES.contains(filter))
            throw new ApiException("METADATA_SCRAPE_STATUS_INVALID", "刮削状态筛选无效");
        return filter;
    }

    private static long filteredCount(Map<String, Object> batch, String filter) {
        return switch (filter) {
            case "" -> ((Number) batch.get("total")).longValue();
            case "AUTO_APPLIED" -> ((Number) batch.get("autoApplied")).longValue();
            case "MANUAL_APPLIED" -> ((Number) batch.get("manualApplied")).longValue();
            case "REVIEW" -> ((Number) batch.get("review")).longValue();
            case "FAILED" -> ((Number) batch.get("failed")).longValue();
            case "PENDING" -> ((Number) batch.get("pending")).longValue();
            case "PROCESSING" -> ((Number) batch.get("processing")).longValue();
            default -> 0L;
        };
    }

    private double defaultAutoApplyThreshold() {
        try {
            MusicSourceConfig config = configService.getConfig();
            return config == null ? 0.95 : config.autoApplyThreshold();
        } catch (RuntimeException ex) {
            return 0.95;
        }
    }

    @Transactional
    public Map<String, Object> pause(String batchId) {
        requireBatch(batchId);
        jdbc.update("UPDATE music_metadata_scrape_batches SET status='PAUSED',updated_at=now() WHERE id=? AND status='RUNNING'", batchId);
        return details(batchId, "", 0, 20);
    }

    @Transactional
    public Map<String, Object> cancel(String batchId) {
        jdbc.queryForObject("SELECT id FROM music_metadata_scrape_lock WHERE id=1 FOR UPDATE", Short.class);
        requireBatch(batchId);
        jdbc.update("""
                UPDATE music_metadata_scrape_batches
                SET status='CANCELLED', finished_at=COALESCE(finished_at, now()), updated_at=now()
                WHERE id=? AND status IN ('RUNNING','PAUSED')
                """, batchId);
        jdbc.update("""
                UPDATE music_metadata_scrape_items
                SET status='PENDING', lease_owner=NULL, lease_until=NULL, claim_token=NULL, updated_at=now()
                WHERE batch_id=? AND status='PROCESSING'
                """, batchId);
        return details(batchId, "", 0, 20);
    }

    @Transactional
    public Map<String, Object> resume(String batchId) {
        jdbc.queryForObject("SELECT id FROM music_metadata_scrape_lock WHERE id=1 FOR UPDATE", Short.class);
        requireBatch(batchId);
        MusicSourceConfig config = configService.getConfig();
        if (!config.enabled() || config.providers().isEmpty())
            throw new ApiException("MUSIC_SOURCES_NOT_CONFIGURED", "请先启用元数据刮削平台");
        Integer otherActive = jdbc.queryForObject(
                "SELECT COUNT(*) FROM music_metadata_scrape_batches WHERE status IN ('RUNNING','PAUSED') AND id<>?",
                Integer.class, batchId);
        if (otherActive != null && otherActive > 0)
            throw new ApiException("METADATA_SCRAPE_ACTIVE", "已有其他刮削任务正在运行或暂停，请先完成当前任务");
        int changed = jdbc.update("UPDATE music_metadata_scrape_batches SET status='RUNNING',finished_at=NULL,updated_at=now() WHERE id=? AND status='PAUSED'", batchId);
        if (changed == 0) throw new ApiException("METADATA_SCRAPE_NOT_PAUSED", "当前任务不是暂停状态");
        jdbc.update("""
                UPDATE music_metadata_scrape_items
                SET status='PENDING',lease_owner=NULL,lease_until=NULL,claim_token=NULL,updated_at=now()
                WHERE batch_id=? AND status='PROCESSING'
                """, batchId);
        dispatchAfterCommit(batchId);
        return details(batchId, "", 0, 20);
    }

    @Transactional
    public Map<String, Object> retryItem(String batchId, long itemId) {
        jdbc.queryForObject("SELECT id FROM music_metadata_scrape_lock WHERE id=1 FOR UPDATE", Short.class);
        requireItem(batchId, itemId);
        MusicSourceConfig config = configService.getConfig();
        if (!config.enabled() || config.providers().isEmpty())
            throw new ApiException("MUSIC_SOURCES_NOT_CONFIGURED", "请先启用元数据刮削平台");
        Integer otherActive = jdbc.queryForObject(
                "SELECT COUNT(*) FROM music_metadata_scrape_batches WHERE status IN ('RUNNING','PAUSED') AND id<>?",
                Integer.class, batchId);
        if (otherActive != null && otherActive > 0)
            throw new ApiException("METADATA_SCRAPE_ACTIVE", "已有其他刮削任务正在运行或暂停，请先完成或取消后再重试");
        jdbc.update("""
                UPDATE music_metadata_scrape_items SET status='PENDING',provider=NULL,external_id=NULL,match_score=NULL,
                result_json=NULL,error_message=NULL,started_at=NULL,finished_at=NULL,
                lease_owner=NULL,lease_until=NULL,claim_token=NULL,updated_at=now()
                WHERE id=? AND batch_id=? AND status IN ('REVIEW','FAILED')
                """, itemId, batchId);
        jdbc.update("UPDATE music_metadata_scrape_batches SET status='RUNNING',finished_at=NULL,updated_at=now() WHERE id=?", batchId);
        dispatchAfterCommit(batchId);
        return details(batchId, "", 0, 20);
    }

    public Map<String, Object> applyItem(String batchId, long itemId, Set<String> fields, Map<String, String> overrides,
                                         String requestedProvider, String requestedExternalId, boolean completeOnly) {
        Map<String, Object> item = requireItem(batchId, itemId);
        Number songIdValue = (Number) item.get("songId");
        Long songId = songIdValue == null ? null : songIdValue.longValue();
        String provider = requestedProvider == null || requestedProvider.isBlank() ? (String) item.get("provider") : requestedProvider;
        String externalId = requestedExternalId == null || requestedExternalId.isBlank() ? (String) item.get("externalId") : requestedExternalId;
        if (songId == null) throw new ApiException("METADATA_SCRAPE_NO_SONG", "该记录没有关联歌曲");
        boolean manualOnly = provider == null || provider.isBlank() || externalId == null || externalId.isBlank();
        if (completeOnly) {
            provider = null;
            externalId = null;
        } else if (manualOnly) {
            applyService.applyManual(songId, new MusicMetadataApplyService.ApplyRequest(fields, overrides));
            provider = null;
            externalId = null;
        } else {
            applyService.apply(songId, MusicProvider.parse(provider), externalId,
                    new MusicMetadataApplyService.ApplyRequest(fields, overrides));
            provider = MusicProvider.parse(provider).name();
        }
        jdbc.update("""
                UPDATE music_metadata_scrape_items SET status='MANUAL_APPLIED',provider=?,external_id=?,error_message=NULL,finished_at=now(),updated_at=now()
                WHERE id=? AND batch_id=?
                """, provider, externalId, itemId, batchId);
        return details(batchId, "", 0, 20);
    }

    private Set<Long> alreadyScrapedSongIds(List<Long> songIds) {
        if (songIds.isEmpty()) return Set.of();
        String placeholders = String.join(",", java.util.Collections.nCopies(songIds.size(), "?"));
        String sql = """
                SELECT song_id FROM music_metadata_scrape_items
                WHERE status IN ('AUTO_APPLIED','REVIEW','MANUAL_APPLIED')
                  AND song_id IN (%s)
                UNION
                SELECT song_id FROM song_external_matches
                WHERE status='APPLIED'
                  AND song_id IN (%s)
                """.formatted(placeholders, placeholders);
        List<Object> params = new ArrayList<>(songIds.size() * 2);
        params.addAll(songIds);
        params.addAll(songIds);
        return new LinkedHashSet<>(jdbc.query(sql, (rs, index) -> rs.getLong(1), params.toArray()));
    }

    void scheduledReclaimExpiredItems() {
        if (!hasActiveReclaimWork.get() || shuttingDown) {
            return;
        }
        reclaimExpiredItems();
        if (hasActiveReclaimWork.get()) {
            scheduleReclaimIfActive();
        }
    }

    private void scheduleReclaimIfActive() {
        TaskScheduler scheduler = this.taskScheduler;
        if (shuttingDown || !hasActiveReclaimWork.get() || scheduler == null
                || !reclaimScheduled.compareAndSet(false, true)) return;
        try {
            pendingReclaim = scheduler.schedule(() -> {
                reclaimScheduled.set(false);
                scheduledReclaimExpiredItems();
            }, Instant.now().plusMillis(recoveryDelayMs));
        } catch (RuntimeException rejected) {
            reclaimScheduled.set(false);
        }
    }

    @Transactional
    public int reclaimExpiredItems() {
        Boolean hasActive = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM music_metadata_scrape_batches
                    WHERE status = 'RUNNING' OR processing_count > 0
                )
                """, Boolean.class);
        if (!Boolean.TRUE.equals(hasActive)) {
            hasActiveReclaimWork.set(false);
            return 0;
        }
        hasActiveReclaimWork.set(true);
        return jdbc.update("""
                UPDATE music_metadata_scrape_items
                SET status='PENDING',lease_owner=NULL,lease_until=NULL,claim_token=NULL,updated_at=now()
                WHERE status='PROCESSING'
                  AND (lease_until IS NULL OR lease_until < now())
                """);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverInterruptedBatches() {
        hasActiveReclaimWork.set(true);
        reclaimExpiredItems();
        int reclaimedRunning = jdbc.update("""
                UPDATE music_metadata_scrape_items item
                SET status='PENDING', lease_owner=NULL, lease_until=NULL, claim_token=NULL, updated_at=now()
                WHERE item.status='PROCESSING'
                  AND EXISTS (
                      SELECT 1 FROM music_metadata_scrape_batches batch
                      WHERE batch.id = item.batch_id AND batch.status = 'RUNNING'
                  )
                """);
        List<String> runningBatchIds = jdbc.queryForList(
                "SELECT id FROM music_metadata_scrape_batches WHERE status='RUNNING' ORDER BY created_at ASC",
                String.class);
        if (runningBatchIds.isEmpty()) return;

        MusicSourceConfig config = null;
        try {
            config = configService.getConfig();
        } catch (RuntimeException ignored) {}

        if (config == null || !config.enabled() || config.providers() == null || config.providers().isEmpty()) {
            jdbc.update("UPDATE music_metadata_scrape_batches SET status='PAUSED',updated_at=now() WHERE status='RUNNING'");
            return;
        }
        for (String batchId : runningBatchIds) {
            org.slf4j.LoggerFactory.getLogger(MusicMetadataScrapeService.class)
                    .info("容器启动恢复：自动续跑中断的歌曲元数据刮削批次 {}（释放 {} 条进行中租约）",
                            batchId, reclaimedRunning);
            worker.process(batchId);
        }
    }

    private Map<String, Object> requireItem(String batchId, long itemId) {
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM music_metadata_scrape_items WHERE id=? AND batch_id=?",
                (rs, index) -> itemRow(rs), itemId, batchId);
        if (rows.isEmpty()) throw new ApiException("METADATA_SCRAPE_ITEM_NOT_FOUND", "刮削记录不存在");
        return rows.getFirst();
    }

    private void requireBatch(String batchId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM music_metadata_scrape_batches WHERE id=?", Integer.class, batchId);
        if (count == null || count == 0) throw new ApiException("METADATA_SCRAPE_NOT_FOUND", "刮削任务不存在");
    }

    private void dispatchAfterCommit(String batchId) {
        hasActiveReclaimWork.set(true);
        scheduleReclaimIfActive();
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            worker.process(batchId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() { worker.process(batchId); }
        });
    }

    private Map<String, Object> batchRow(ResultSet rs) throws java.sql.SQLException {
        long total = rs.getLong("total_count");
        long autoApplied = rs.getLong("auto_applied_count");
        long manualApplied = rs.getLong("manual_applied_count");
        long review = rs.getLong("review_count");
        long failed = rs.getLong("failed_count");
        long pending = rs.getLong("pending_count");
        long processing = rs.getLong("processing_count");
        long completed = autoApplied + manualApplied + review + failed;

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("batchId", rs.getString("id"));
        row.put("mode", rs.getString("mode"));
        row.put("status", rs.getString("status"));
        row.put("autoApplyThreshold", rs.getDouble("auto_apply_threshold"));
        row.put("skippedExisting", rs.getInt("skipped_existing"));
        row.put("createdAt", rs.getObject("created_at", OffsetDateTime.class));
        row.put("startedAt", rs.getObject("started_at", OffsetDateTime.class));
        row.put("finishedAt", rs.getObject("finished_at", OffsetDateTime.class));
        row.put("updatedAt", rs.getObject("updated_at", OffsetDateTime.class));
        row.put("total", total);
        row.put("completed", completed);
        row.put("autoApplied", autoApplied);
        row.put("manualApplied", manualApplied);
        row.put("review", review);
        row.put("failed", failed);
        row.put("pending", pending);
        row.put("processing", processing);
        return row;
    }

    private Map<String, Object> itemSummaryRow(ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getLong("id"));
        row.put("songId", rs.getObject("song_id", Long.class));
        row.put("title", rs.getString("original_title"));
        row.put("artist", rs.getString("original_artist"));
        row.put("status", rs.getString("status"));
        row.put("provider", rs.getString("provider"));
        row.put("externalId", rs.getString("external_id"));
        row.put("score", rs.getObject("match_score", Double.class));
        row.put("error", rs.getString("error_message"));
        String result = rs.getString("result_json");
        try { row.put("result", result == null ? null : mapper.readTree(result)); }
        catch (Exception ignored) { row.put("result", null); }
        return row;
    }

    private Map<String, Object> itemRow(ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> row = itemSummaryRow(rs);
        row.put("startedAt", rs.getObject("started_at", OffsetDateTime.class));
        row.put("finishedAt", rs.getObject("finished_at", OffsetDateTime.class));
        return row;
    }

    public com.homektv.common.BackgroundJobSummary jobStatus() {
        try {
            Map<String, Object> row = jdbc.query("""
                    SELECT id,status,total_count,auto_applied_count,manual_applied_count,review_count,
                           failed_count,pending_count,processing_count
                    FROM music_metadata_scrape_batches
                    ORDER BY created_at DESC
                    LIMIT 1
                    """, rs -> {
                if (!rs.next()) return null;
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("batchId", rs.getString("id"));
                out.put("status", rs.getString("status"));
                out.put("total", rs.getLong("total_count"));
                out.put("completed", rs.getLong("auto_applied_count") + rs.getLong("manual_applied_count")
                        + rs.getLong("review_count") + rs.getLong("failed_count"));
                out.put("failed", rs.getLong("failed_count"));
                out.put("pending", rs.getLong("pending_count"));
                out.put("processing", rs.getLong("processing_count"));
                return out;
            });
            if (row == null) {
                return new com.homektv.common.BackgroundJobSummary(
                        "metadata-scrape", "在线元数据刮削", "IDLE", false, 0, 0, 0, 0, true, true, Map.of());
            }
            long total = ((Number) row.get("total")).longValue();
            long pending = ((Number) row.get("pending")).longValue();
            long processing = ((Number) row.get("processing")).longValue();
            long failed = ((Number) row.get("failed")).longValue();
            long completed = ((Number) row.get("completed")).longValue();
            String status = String.valueOf(row.getOrDefault("status", "IDLE"));
            boolean running = "RUNNING".equalsIgnoreCase(status);
            return new com.homektv.common.BackgroundJobSummary(
                    "metadata-scrape", "在线元数据刮削", status, running, total, completed, failed, pending + processing,
                    true, true, Map.of("batchId", String.valueOf(row.getOrDefault("batchId", ""))));
        } catch (Exception ex) {
            return new com.homektv.common.BackgroundJobSummary(
                    "metadata-scrape", "在线元数据刮削", "UNKNOWN", false, 0, 0, 0, 0, true, true, Map.of());
        }
    }
}
