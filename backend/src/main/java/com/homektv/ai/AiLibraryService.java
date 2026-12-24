package com.homektv.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homektv.domain.AiAnalysisTask;
import com.homektv.domain.Playlist;
import com.homektv.domain.PlaylistSong;
import com.homektv.domain.Song;
import com.homektv.repo.AiAnalysisTaskRepository;
import com.homektv.repo.PlaylistRepository;
import com.homektv.repo.PlaylistSongRepository;
import com.homektv.repo.SongRepository;
import com.homektv.repo.MediaImportRecordRepository;
import com.homektv.domain.MediaImportRecord;
import com.homektv.common.ApiException;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import com.homektv.library.AssetWriter;
import com.homektv.library.AssetCleanupService;
import com.homektv.musicsource.CoverImageNormalizer;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import java.io.IOException;

import java.util.*;
import java.util.function.Consumer;

/**
 * AI 歌库服务 —— 管理 AI 分析任务、AI 歌单生成与分类结果应用。
 *
 * AI library service — manages AI analysis tasks, AI-generated playlists, and classification result application.
 */
@Service
public class AiLibraryService {
    private static final List<String> ACTIVE_STATUSES = List.of("pending", "processing", "review");
    private static final int SONG_PAGE_SIZE = 500;
    /** Bound synchronous worker handoff well below aiBulkExecutor's 1000-item queue; excess stays pending for scheduled draining. */
    static final int MAX_IMMEDIATE_DISPATCH = 200;
    private static final int MAX_PLAYLIST_CANDIDATES = 5000;
    public static final int MAX_PLAYLIST_SONGS = 100;

    private final AiAnalysisTaskRepository taskRepository;
    private final SongRepository songRepository;
    private final PlaylistRepository playlistRepository;
    private final PlaylistSongRepository playlistSongRepository;
    private final AiAnalysisWorker worker;
    private final ObjectMapper objectMapper;
    private final AiConfigService configService;
    private final AssetWriter assetWriter;
    private AssetCleanupService assetCleanupService;
    private CoverImageNormalizer coverImageNormalizer;
    private ThreadPoolTaskExecutor aiBulkExecutor;
    private final AiClassificationApplier classificationApplier;
    private final OpenAiCompatibleClient aiClient;
    private final MediaImportRecordRepository importRecordRepository;
    private final AiTaskDispatchFailureRecorder dispatchFailureRecorder;
    private volatile com.homektv.resource.PlaybackPressureMonitor playbackPressureMonitor;
    private final java.util.concurrent.atomic.AtomicBoolean hasPendingBacklog =
            new java.util.concurrent.atomic.AtomicBoolean(true);
    private final java.util.concurrent.atomic.AtomicBoolean drainScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile java.util.concurrent.ScheduledFuture<?> pendingDrain;
    private volatile boolean shuttingDown = false;
    private TaskScheduler taskScheduler;
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;
    private com.homektv.library.ArtistProfileService artistProfileService;
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlaybackPressureMonitor(com.homektv.resource.PlaybackPressureMonitor playbackPressureMonitor) {
        this.playbackPressureMonitor = playbackPressureMonitor;
        if (playbackPressureMonitor != null) {
            playbackPressureMonitor.addChangeListener(() -> {
                if (!playbackPressureMonitor.isPlaybackBusy() && hasPendingBacklog.get()) {
                    schedulePendingDrain();
                }
            });
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTaskScheduler(@Qualifier("taskScheduler") TaskScheduler taskScheduler) {
        this.taskScheduler = taskScheduler;
    }

    @EventListener(ApplicationReadyEvent.class)
    void startPendingDrainAfterReady() {
        if (hasPendingBacklog.get()) {
            schedulePendingDrain();
        }
    }

    @jakarta.annotation.PreDestroy
    void shutdown() {
        shuttingDown = true;
        java.util.concurrent.ScheduledFuture<?> current = this.pendingDrain;
        this.pendingDrain = null;
        if (current != null && !current.isDone()) {
            current.cancel(false);
        }
        drainScheduled.set(false);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setArtistProfileService(com.homektv.library.ArtistProfileService artistProfileService) {
        this.artistProfileService = artistProfileService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setJdbcTemplate(org.springframework.jdbc.core.JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public AiLibraryService(AiAnalysisTaskRepository taskRepository, SongRepository songRepository,
                            PlaylistRepository playlistRepository, PlaylistSongRepository playlistSongRepository,
                            AiAnalysisWorker worker, ObjectMapper objectMapper, AiConfigService configService,
                            AssetWriter assetWriter, AiClassificationApplier classificationApplier,
                            OpenAiCompatibleClient aiClient, MediaImportRecordRepository importRecordRepository,
                            AiTaskDispatchFailureRecorder dispatchFailureRecorder) {
        this.taskRepository = taskRepository;
        this.songRepository = songRepository;
        this.playlistRepository = playlistRepository;
        this.playlistSongRepository = playlistSongRepository;
        this.worker = worker;
        this.objectMapper = objectMapper;
        this.configService = configService;
        this.assetWriter = assetWriter;
        this.classificationApplier = classificationApplier;
        this.aiClient = aiClient;
        this.importRecordRepository = importRecordRepository;
        this.dispatchFailureRecorder = dispatchFailureRecorder;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setAssetCleanupService(AssetCleanupService assetCleanupService) {
        this.assetCleanupService = assetCleanupService;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setCoverImageNormalizer(CoverImageNormalizer coverImageNormalizer) {
        this.coverImageNormalizer = coverImageNormalizer;
    }

    @Autowired(required = false)
    void setAiBulkExecutor(@Qualifier("aiBulkExecutor") ThreadPoolTaskExecutor aiBulkExecutor) {
        this.aiBulkExecutor = aiBulkExecutor;
    }

    /**
     * 为指定歌曲创建 AI 分析任务；若该歌曲已有进行中的任务则抛出异常。
     *
     * Creates an AI analysis task for the given song; throws if an active task already exists.
     *
     * @param songId 歌曲 ID / song ID
     * @return 创建的 AI 分析任务 / the created AI analysis task
     */
    public AiAnalysisTask createTask(Long songId) {
        songRepository.findById(songId).orElseThrow(() -> new ApiException("SONG_NOT_FOUND", "歌曲不存在"));
        if (taskRepository.existsBySongIdAndStatusIn(songId, ACTIVE_STATUSES)) {
            throw new ApiException("AI_TASK_EXISTS", "该歌曲已有待处理的 AI 任务");
        }
        AiAnalysisTask task = new AiAnalysisTask();
        task.setSongId(songId);
        AiConfigService.ResolvedConfig config = configService.resolve();
        task.setModel(configService.isConfigured() ? config.bulkModel() : "LOCAL");
        task.setModelRole(configService.isConfigured() ? "BULK" : "LOCAL");
        task.setTargetType("SONG");
        task.setTargetId(songId);
        try {
            task = taskRepository.saveAndFlush(task);
        } catch (DataIntegrityViolationException conflict) {
            if (taskRepository.findFirstBySongIdAndStatusInOrderByCreatedAtDesc(songId, ACTIVE_STATUSES).isPresent()) {
                throw new ApiException("AI_TASK_EXISTS", "该歌曲已有待处理的 AI 任务");
            }
            throw conflict;
        }
        dispatchAfterCommit(task.getId());
        return task;
    }

    public AiAnalysisTask createImportTask(Long recordId) {
        importRecordRepository.findById(recordId)
                .orElseThrow(() -> new ApiException("IMPORT_RECORD_NOT_FOUND", "导入记录不存在"));
        if (taskRepository.existsByTargetTypeAndTargetIdAndStatusIn("IMPORT_RECORD", recordId, ACTIVE_STATUSES))
            throw new ApiException("AI_TASK_EXISTS", "该导入记录已有待处理的 AI 任务");
        AiConfigService.ResolvedConfig config = configService.resolve();
        AiAnalysisTask task = new AiAnalysisTask();
        task.setTargetType("IMPORT_RECORD");
        task.setTargetId(recordId);
        task.setSongId(null);
        task.setModel(configService.isConfigured() ? config.bulkModel() : "LOCAL");
        task.setModelRole(configService.isConfigured() ? "BULK" : "LOCAL");
        try {
            task = taskRepository.saveAndFlush(task);
        } catch (DataIntegrityViolationException conflict) {
            if (taskRepository.existsByTargetTypeAndTargetIdAndStatusIn("IMPORT_RECORD", recordId, ACTIVE_STATUSES)) {
                throw new ApiException("AI_TASK_EXISTS", "该导入记录已有待处理的 AI 任务");
            }
            throw conflict;
        }
        dispatchAfterCommit(task.getId());
        return task;
    }

    /**
     * 为所有尚未分析的歌曲批量创建 AI 分类任务，上限受参数控制（最大 500）。
     *
     * Batch-creates AI classification tasks for all unanalyzed songs, capped by the parameter (max 500).
     *
     * @param limit 任务数量上限 / maximum number of tasks
     * @return 创建的任务列表 / list of created tasks
     */
    public List<AiAnalysisTask> createUnclassifiedTasks(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        List<AiAnalysisTask> result = new ArrayList<>();
        for (int pageNumber = 0; result.size() < safeLimit; pageNumber++) {
            Page<Song> page = songPage(pageNumber);
            if (page == null || page.isEmpty()) break;
            for (Song song : page.getContent()) {
                if (result.size() >= safeLimit) break;
                if (song.getAiAnalyzedAt() == null
                        && !taskRepository.existsBySongIdAndStatusIn(song.getId(), ACTIVE_STATUSES)) {
                    result.add(createTask(song.getId()));
                }
            }
            if (!page.hasNext()) break;
        }
        return result;
    }

    public Map<String, Object> createTasksBatch(List<Long> songIds) {
        List<Long> cleanIds = songIds == null ? List.of() : songIds.stream()
                .filter(Objects::nonNull)
                .filter(id -> id > 0)
                .distinct()
                .limit(SONG_PAGE_SIZE)
                .toList();
        if (cleanIds.isEmpty()) {
            return Map.of("created", 0, "skipped", 0, "dispatchRejected", 0);
        }
        List<Song> songs = songRepository.findAllById(cleanIds);
        int skipped = cleanIds.size() - songs.size();
        if (songs.isEmpty()) {
            return Map.of("created", 0, "skipped", skipped, "dispatchRejected", 0);
        }
        AiConfigService.ResolvedConfig config = configService.resolve();
        List<Long> foundIds = songs.stream().map(Song::getId).toList();
        Set<Long> activeSongIds = new HashSet<>(taskRepository.findSongIdsBySongIdInAndStatusIn(foundIds, ACTIVE_STATUSES));
        List<AiAnalysisTask> newTasks = new ArrayList<>();
        for (Song song : songs) {
            if (activeSongIds.contains(song.getId())) {
                skipped++;
                continue;
            }
            newTasks.add(buildSongTask(song.getId(), null, config));
        }
        BatchWriteResult writeResult = persistAndDispatchBatch(newTasks, MAX_IMMEDIATE_DISPATCH);
        return Map.of("created", writeResult.created(),
                "skipped", skipped + writeResult.skippedExisting(),
                "dispatchRejected", writeResult.dispatchRejected());
    }

    /** Create a repair batch for every existing song, including already analyzed songs. */
    public Map<String, Object> createRepairBatch() {
        String batchId = UUID.randomUUID().toString();
        AiConfigService.ResolvedConfig config = configService.resolve();
        int created = 0;
        int skippedExisting = 0;
        int dispatchRejected = 0;
        int dispatchBudget = MAX_IMMEDIATE_DISPATCH;
        for (int pageNumber = 0; ; pageNumber++) {
            Page<Song> page = songPage(pageNumber);
            if (page == null || page.isEmpty()) break;
            List<Song> pageSongs = page.getContent();
            List<Long> pageIds = pageSongs.stream().map(Song::getId).toList();
            Set<Long> activeSongIds = new HashSet<>(taskRepository.findSongIdsBySongIdInAndStatusIn(pageIds, ACTIVE_STATUSES));
            List<AiAnalysisTask> newTasks = new ArrayList<>();
            for (Song song : pageSongs) {
                if (activeSongIds.contains(song.getId())) {
                    skippedExisting++;
                    continue;
                }
                newTasks.add(buildSongTask(song.getId(), batchId, config));
            }
            BatchWriteResult pageResult = persistAndDispatchBatch(newTasks, dispatchBudget);
            created += pageResult.created();
            skippedExisting += pageResult.skippedExisting();
            dispatchRejected += pageResult.dispatchRejected();
            dispatchBudget = Math.max(0, dispatchBudget - pageResult.dispatchedAttempted());
            if (entityManager != null) entityManager.clear();
            if (!page.hasNext()) break;
        }
        return Map.of("batchId", batchId, "created", created, "skippedExisting", skippedExisting,
                "dispatchRejected", dispatchRejected);
    }

    private AiAnalysisTask buildSongTask(Long songId, String batchId, AiConfigService.ResolvedConfig config) {
        AiAnalysisTask task = new AiAnalysisTask();
        task.setSongId(songId);
        task.setTargetId(songId);
        task.setTargetType("SONG");
        task.setBatchId(batchId);
        task.setModel(configService.isConfigured() ? config.bulkModel() : "LOCAL");
        task.setModelRole(configService.isConfigured() ? "BULK" : "LOCAL");
        return task;
    }

    private BatchWriteResult persistAndDispatchBatch(List<AiAnalysisTask> newTasks, int dispatchBudget) {
        if (newTasks.isEmpty()) {
            return new BatchWriteResult(0, 0, 0, 0);
        }
        int created = 0;
        int skippedExisting = 0;
        int dispatchRejected = 0;
        int attempted = 0;
        try {
            List<AiAnalysisTask> persisted = taskRepository.saveAllAndFlush(newTasks);
            if (!persisted.isEmpty()) {
                hasPendingBacklog.set(true);
            }
            for (AiAnalysisTask task : persisted) {
                if (attempted < dispatchBudget) {
                    attempted++;
                    if (!dispatchAfterCommit(task.getId())) dispatchRejected++;
                }
                created++;
            }
            return new BatchWriteResult(created, 0, dispatchRejected, attempted);
        } catch (DataIntegrityViolationException batchConflict) {
            for (AiAnalysisTask task : newTasks) {
                try {
                    AiAnalysisTask saved = taskRepository.saveAndFlush(task);
                    hasPendingBacklog.set(true);
                    if (attempted < dispatchBudget) {
                        attempted++;
                        if (!dispatchAfterCommit(saved.getId())) dispatchRejected++;
                    }
                    created++;
                } catch (DataIntegrityViolationException conflict) {
                    // The pre-check closes the common case. The partial unique index
                    // remains the concurrency authority when two batches race.
                    if (taskRepository.existsBySongIdAndStatusIn(task.getSongId(), ACTIVE_STATUSES)) {
                        skippedExisting++;
                    } else {
                        throw conflict;
                    }
                }
            }
            return new BatchWriteResult(created, skippedExisting, dispatchRejected, attempted);
        }
    }

    private record BatchWriteResult(int created, int skippedExisting, int dispatchRejected, int dispatchedAttempted) {}

    /** Feeds pending backlog tasks into aiBulkExecutor without overflowing its bounded queue. */
    public void drainPendingTasks() {
        if (!hasPendingBacklog.get() || shuttingDown) return;
        if (playbackPressureMonitor != null && playbackPressureMonitor.isPlaybackBusy()) return;
        int allowance = availablePendingDispatchAllowance();
        if (allowance <= 0) {
            schedulePendingDrain();
            return;
        }
        List<AiAnalysisTask> pending = taskRepository.findTop100ByStatusOrderByCreatedAtAscIdAsc("pending");
        if (pending == null || pending.isEmpty()) {
            hasPendingBacklog.set(false);
            return;
        }
        int limit = Math.min(allowance, pending.size());
        for (int index = 0; index < limit; index++) {
            AiAnalysisTask task = pending.get(index);
            if (task == null || task.getId() == null) continue;
            try {
                worker.analyze(task.getId());
            } catch (TaskRejectedException rejected) {
                // Keep remaining backlog as pending rather than marking thousands failed.
                hasPendingBacklog.set(true);
                schedulePendingDrain();
                break;
            }
        }
        if (hasPendingBacklog.get() && pending.size() >= limit && limit > 0) {
            schedulePendingDrain();
        }
    }

    private void schedulePendingDrain() {
        TaskScheduler scheduler = this.taskScheduler;
        if (shuttingDown || !hasPendingBacklog.get() || scheduler == null
                || !drainScheduled.compareAndSet(false, true)) return;
        try {
            pendingDrain = scheduler.schedule(() -> {
                drainScheduled.set(false);
                drainPendingTasks();
            }, java.time.Instant.now().plusSeconds(60));
        } catch (RuntimeException rejected) {
            drainScheduled.set(false);
        }
    }

    private int availablePendingDispatchAllowance() {
        if (aiBulkExecutor == null) return 100;
        int remaining = aiBulkExecutor.getThreadPoolExecutor().getQueue().remainingCapacity();
        // Keep headroom for interactive single-song requests.
        return Math.max(0, Math.min(100, remaining - 100));
    }

    /**
     * Async workers must not observe a status change that is only flushed but
     * later rolled back. Calls made outside a transaction retain the legacy
     * immediate dispatch behavior.
     */
    private boolean dispatchAfterCommit(Long taskId) {
        hasPendingBacklog.set(true);
        if (!TransactionSynchronizationManager.isSynchronizationActive()
                || !TransactionSynchronizationManager.isActualTransactionActive()) {
            return dispatch(taskId);
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                dispatch(taskId);
            }
        });
        return true;
    }

    private boolean dispatch(Long taskId) {
        try {
            worker.analyze(taskId);
            return true;
        } catch (TaskRejectedException rejected) {
            dispatchFailureRecorder.markQueueRejected(taskId);
            schedulePendingDrain();
            return false;
        }
    }
    @Transactional
    public Map<String, Object> pauseRepairBatch(String batchId) {
        if (!taskRepository.existsByBatchId(batchId)) throw new ApiException("AI_BATCH_NOT_FOUND", "修复批次不存在");
        taskRepository.pauseBatch(batchId);
        return repairProgress(batchId);
    }

    @Transactional
    public Map<String, Object> cancelRepairBatch(String batchId) {
        if (!taskRepository.existsByBatchId(batchId)) throw new ApiException("AI_BATCH_NOT_FOUND", "修复批次不存在");
        taskRepository.cancelBatch(batchId);
        return repairProgress(batchId);
    }

    public com.homektv.common.BackgroundJobSummary jobStatus() {
        try {
            Map<String, Object> latest = latestRepairBatch();
            if (!Boolean.TRUE.equals(latest.get("exists"))) {
                return new com.homektv.common.BackgroundJobSummary(
                        "ai-analysis", "AI 分析/修复", "IDLE", false, 0, 0, 0, 0, true, true, Map.of());
            }
            long total = ((Number) latest.getOrDefault("total", 0)).longValue();
            long completed = ((Number) latest.getOrDefault("completed", 0)).longValue();
            long failed = ((Number) latest.getOrDefault("failed", 0)).longValue();
            long paused = ((Number) latest.getOrDefault("paused", 0)).longValue();
            boolean running = Boolean.TRUE.equals(latest.get("running"));
            long pending = Math.max(0L, total - completed - paused);
            String status = running ? "RUNNING" : (paused > 0 ? "PAUSED" : "COMPLETED");
            return new com.homektv.common.BackgroundJobSummary(
                    "ai-analysis", "AI 分析/修复", status, running, total, completed, failed, pending,
                    true, true, Map.of("batchId", String.valueOf(latest.getOrDefault("batchId", "")), "paused", paused));
        } catch (Exception ex) {
            return new com.homektv.common.BackgroundJobSummary(
                    "ai-analysis", "AI 分析/修复", "UNKNOWN", false, 0, 0, 0, 0, true, true, Map.of());
        }
    }

    @Transactional
    public Map<String, Object> resumeRepairBatch(String batchId) {
        if (!taskRepository.existsByBatchId(batchId)) throw new ApiException("AI_BATCH_NOT_FOUND", "修复批次不存在");
        List<Long> targetIds = taskRepository.findIdsByBatchIdAndStatus(batchId, "paused");
        if (!targetIds.isEmpty()) {
            hasPendingBacklog.set(true);
            taskRepository.resetBatchStatusToPending(batchId, "paused");
            int limit = Math.min(targetIds.size(), MAX_IMMEDIATE_DISPATCH);
            for (int index = 0; index < limit; index++) dispatchAfterCommit(targetIds.get(index));
        }
        return Map.of("batchId", batchId, "resumed", targetIds.size());
    }

    @Transactional
    public Map<String, Object> retryFailedRepairBatch(String batchId) {
        if (!taskRepository.existsByBatchId(batchId)) throw new ApiException("AI_BATCH_NOT_FOUND", "修复批次不存在");
        List<Long> targetIds = taskRepository.findIdsByBatchIdAndStatus(batchId, "failed");
        if (!targetIds.isEmpty()) {
            hasPendingBacklog.set(true);
            taskRepository.resetBatchStatusToPending(batchId, "failed");
            int limit = Math.min(targetIds.size(), MAX_IMMEDIATE_DISPATCH);
            for (int index = 0; index < limit; index++) dispatchAfterCommit(targetIds.get(index));
        }
        return Map.of("batchId", batchId, "retried", targetIds.size());
    }

    @Transactional(readOnly = true)
    public Map<String, Object> repairProgress(String batchId) {
        List<AiAnalysisTaskRepository.BatchStatusCountProjection> counts = taskRepository.countStatusesByBatchId(batchId);
        long total = 0;
        long completed = 0;
        long failed = 0;
        long review = 0;
        long paused = 0;
        boolean running = false;
        for (AiAnalysisTaskRepository.BatchStatusCountProjection row : counts) {
            if (row == null || row.getStatus() == null || row.getTaskCount() == null) continue;
            long count = row.getTaskCount();
            total += count;
            switch (row.getStatus()) {
                case "auto_applied", "applied" -> completed += count;
                case "review" -> {
                    completed += count;
                    review += count;
                }
                case "failed" -> {
                    completed += count;
                    failed += count;
                }
                case "paused" -> paused += count;
                case "pending", "processing" -> running = true;
                default -> {}
            }
        }
        return Map.of("batchId", batchId, "total", Math.toIntExact(total), "completed", completed,
                "failed", failed, "review", review, "paused", paused, "running", running);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> latestRepairBatch() {
        return taskRepository.findFirstByBatchIdIsNotNullOrderByCreatedAtDescIdDesc()
                .map(AiAnalysisTask::getBatchId)
                .filter(id -> id != null && !id.isBlank())
                .map(id -> {
                    Map<String, Object> out = new java.util.LinkedHashMap<>(repairProgress(id));
                    out.put("exists", true);
                    return out;
                })
                .orElseGet(() -> Map.of("exists", false));
    }

    /** Preview an AI-curated playlist. No playlist or playlist-song rows are written here. */
    public Map<String, Object> previewPlaylist(String instruction, int limit) {
        try {
            configService.requireConfigured();
        } catch (ApiException missingConfiguration) {
            throw new ApiException("AI_PLAYLIST_REQUIRES_MODEL", "自然语言主题歌单没有可靠的本地替代方案，请先配置 AI 模型");
        }
        if (instruction == null || instruction.isBlank()) throw new ApiException("INVALID_ARGUMENT", "请描述想要的歌单");
        int maximum = playlistLimit(limit);
        List<Song> candidates = playlistCandidates();
        if (candidates.isEmpty()) throw new ApiException("PLAYLIST_CANDIDATES_EMPTY", "KTV 曲库中没有可用于生成歌单的歌曲");
        int selectionMaximum = Math.min(maximum, candidates.size());
        List<Map<String, Object>> candidateValues = candidates.stream().map(this::playlistCandidate).toList();
        String candidateJson = json(candidateValues);
        long metadataEnrichedCount = candidateValues.stream()
                .filter(value -> Boolean.TRUE.equals(value.get("metadataScraped"))).count();
        JsonNode intent = aiClient.completeJsonPromptOnly("BULK",
                "你是家庭 KTV 歌单需求分析器。只返回 JSON，不要 Markdown。输出 intent（自然语言策划意图）、languages(string[]), genres(string[]), themes(string[]), eras(string[]), artists(string[]), mood(string), diversity(string), maxSongs(number)。不要选择歌曲，不要编造歌曲 ID。",
                "用户策划要求：" + instruction + "\n歌单歌曲上限：" + selectionMaximum
                        + "。这是上限，不要求凑满，可以生成更少歌曲。", 900);
        String selectionPrompt = "策划意图：" + intent + "\n最多选择 " + selectionMaximum
                + " 首。这是数量上限，不是必须达到的数量；只选真正符合要求的歌曲，可以少于上限。"
                + "metadataScraped=true 表示专辑、发行时间、别名等字段已经过外部平台刮削或人工复核，"
                + "metadataSources 表示各字段的可信来源，应优先作为选曲依据。只能从候选中返回 ID，按播放顺序排列；"
                + "候选外、重复或无效 ID 都不要返回。候选：" + candidateJson;
        String selectionSystemPrompt =
                "你是家庭 KTV 歌单策划器。根据结构化策划意图以及候选歌曲的可信刮削元数据选歌。"
                        + "优先使用 metadataSources 标记的可信字段，并结合专辑、发行时间、别名、时长、语种、演唱形式、曲风和主题判断；"
                        + "缺失字段只能谨慎推断。只返回紧凑 JSON：name(string), description(string), songIds(number[]), confidence(number)。"
                        + "不要输出逐首理由。songIds 只能来自候选，去重，不超过上限；不要求凑满上限。";
        String reasoningModel = configService.resolve().reasoningModel();
        boolean reasoningUsed = false;
        JsonNode selection;
        try {
            selection = aiClient.completeJsonPromptOnly("BULK", selectionSystemPrompt, selectionPrompt, 3200);
        } catch (OpenAiCompatibleClient.AiProviderException failure) {
            if (reasoningModel == null || reasoningModel.isBlank()
                    || !Set.of("AI_JSON_INVALID", "AI_EMPTY_RESPONSE").contains(failure.getCode())) throw failure;
            selection = aiClient.completeJsonPromptOnly("REASONING", selectionSystemPrompt, selectionPrompt, 6000);
            reasoningUsed = true;
        }
        JsonNode playlistResult = playlistResult(selection);
        if (!reasoningUsed && !hasPlaylistSelection(playlistResult) && reasoningModel != null && !reasoningModel.isBlank()) {
            selection = aiClient.completeJsonPromptOnly("REASONING", selectionSystemPrompt, selectionPrompt, 6000);
            playlistResult = playlistResult(selection);
        }
        Set<Long> allowed = candidates.stream().map(Song::getId).collect(java.util.stream.Collectors.toSet());
        List<Long> ids = playlistSongIds(playlistResult, allowed, selectionMaximum);
        Map<Long, Song> songsById = candidates.stream().collect(java.util.stream.Collectors.toMap(Song::getId, song -> song));
        List<Map<String, Object>> selectedSongs = ids.stream().map(songsById::get).filter(Objects::nonNull)
                .map(song -> Map.<String, Object>of("id", song.getId(), "title", song.getTitle(), "artist", song.getArtist()))
                .toList();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("name", firstText(playlistResult, "name", "playlistName", "title", "AI 歌单"));
        response.put("description", firstText(playlistResult, "description", "summary", "reason", ""));
        response.put("songIds", ids);
        response.put("songs", selectedSongs);
        response.put("reasons", firstNode(playlistResult, "reasons", "selectionReasons"));
        response.put("intent", intent);
        response.put("limit", maximum);
        response.put("selectedCount", ids.size());
        response.put("candidateCount", candidates.size());
        response.put("metadataEnrichedCount", metadataEnrichedCount);
        return response;
    }

    private int playlistLimit(int requested) {
        return Math.max(1, Math.min(requested, MAX_PLAYLIST_SONGS));
    }

    JsonNode playlistResult(JsonNode result) {
        if (result == null || result.isMissingNode() || result.isNull()) return objectMapper.createObjectNode();
        for (String key : List.of("playlist", "result", "data")) {
            JsonNode nested = result.path(key);
            if (nested.isObject() && hasPlaylistSelection(nested)) return nested;
        }
        return result;
    }

    List<Long> playlistSongIds(JsonNode result, Set<Long> allowed, int maximum) {
        JsonNode values = firstNode(result, "songIds", "selectedSongIds", "ids", "songs", "selectedSongs", "tracks");
        List<Long> ids = new ArrayList<>();
        if (!values.isArray()) return ids;
        for (JsonNode value : values) {
            long id = value.isObject() ? firstLong(value, "id", "songId", "song_id") : value.asLong(-1);
            if (allowed.contains(id) && !ids.contains(id) && ids.size() < maximum) ids.add(id);
        }
        return ids;
    }

    private boolean hasPlaylistSelection(JsonNode node) {
        return List.of("songIds", "selectedSongIds", "ids", "songs", "selectedSongs", "tracks")
                .stream().anyMatch(node::has);
    }

    private JsonNode firstNode(JsonNode node, String... keys) {
        if (node != null) for (String key : keys) if (node.has(key) && !node.path(key).isNull()) return node.path(key);
        return objectMapper.createArrayNode();
    }

    private long firstLong(JsonNode node, String... keys) {
        for (String key : keys) if (node.has(key)) return node.path(key).asLong(-1);
        return -1;
    }

    private String firstText(JsonNode node, String first, String second, String third, String fallback) {
        for (String key : List.of(first, second, third)) {
            String value = node.path(key).asText("").strip();
            if (!value.isBlank()) return value;
        }
        return fallback;
    }

    Map<String, Object> playlistCandidate(Song song) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", song.getId());
        value.put("title", Objects.toString(song.getTitle(), ""));
        value.put("artist", Objects.toString(song.getArtist(), ""));
        putText(value, "language", song.getLanguage(), "未知");
        putText(value, "vocalForm", song.getVocalForm(), "未知");
        putText(value, "album", song.getAlbum(), null);
        putText(value, "releaseDate", song.getReleaseDate(), null);
        putValues(value, "aliases", song.getAliases());
        putValues(value, "tags", song.getTags());
        putValues(value, "genres", song.getAiGenres());
        putValues(value, "themes", song.getAiThemes());
        putText(value, "era", song.getAiEra(), null);
        if (song.getDurationMs() > 0) value.put("durationSeconds", Math.round(song.getDurationMs() / 1000.0));
        Map<String, String> sources = trustedMetadataSources(song.getMetadataProvenance());
        value.put("metadataScraped", !sources.isEmpty());
        if (!sources.isEmpty()) value.put("metadataSources", sources);
        return value;
    }

    private Map<String, String> trustedMetadataSources(String provenanceJson) {
        if (provenanceJson == null || provenanceJson.isBlank()) return Map.of();
        try {
            JsonNode provenance = objectMapper.readTree(provenanceJson);
            Map<String, String> sources = new LinkedHashMap<>();
            provenance.fields().forEachRemaining(field -> {
                JsonNode evidence = field.getValue();
                String source = evidence.path("source").asText("").strip();
                if (evidence.path("trusted").asBoolean(false) && !source.isBlank()) sources.put(field.getKey(), source);
            });
            return sources;
        } catch (JsonProcessingException ignored) {
            return Map.of();
        }
    }

    private void putText(Map<String, Object> target, String key, String value, String ignoredValue) {
        if (value == null || value.isBlank() || Objects.equals(value, ignoredValue)) return;
        target.put(key, value);
    }

    private void putValues(Map<String, Object> target, String key, String[] values) {
        if (values == null) return;
        List<String> present = Arrays.stream(values).filter(Objects::nonNull).map(String::strip)
                .filter(value -> !value.isBlank()).distinct().toList();
        if (!present.isEmpty()) target.put(key, present);
    }

    private String json(Object value) {
        try { return objectMapper.writeValueAsString(value == null ? "" : value); }
        catch (JsonProcessingException e) { return "\"\""; }
    }

    /**
     * 列出最近的 AI 分析任务（最新 100 条）。
     *
     * Lists the most recent AI analysis tasks (up to 100).
     *
     * @return AI 分析任务列表 / list of AI analysis tasks
     */
    public List<AiAnalysisTask> listTasks() {
        List<AiAnalysisTask> tasks = taskRepository.findTop100ByOrderByCreatedAtDesc();
        Map<Long, Song> songs = new HashMap<>();
        songRepository.findAllById(tasks.stream().map(AiAnalysisTask::getSongId).filter(Objects::nonNull).toList())
                .forEach(song -> songs.put(song.getId(), song));
        Map<Long, MediaImportRecord> imports = new HashMap<>();
        importRecordRepository.findAllById(tasks.stream()
                        .filter(task -> "IMPORT_RECORD".equals(task.getTargetType()))
                        .map(AiAnalysisTask::getTargetId).filter(Objects::nonNull).toList())
                .forEach(record -> imports.put(record.getId(), record));
        tasks.forEach(task -> {
            if ("IMPORT_RECORD".equals(task.getTargetType())) {
                MediaImportRecord record = imports.get(task.getTargetId());
                if (record != null) {
                    task.setTargetTitle(firstNonBlank(record.getParsedTitle(), record.getSourceFilename(), "导入记录"));
                    task.setTargetArtist(firstNonBlank(record.getParsedArtist(), "待识别歌手"));
                }
            } else {
                Song song = songs.get(task.getSongId());
                if (song != null) {
                    task.setTargetTitle(firstNonBlank(song.getTitle(), "未命名歌曲"));
                    task.setTargetArtist(firstNonBlank(song.getArtist(), "未知歌手"));
                }
            }
        });
        return tasks;
    }

    private String firstNonBlank(String... values) {
        for (String value : values) if (value != null && !value.isBlank()) return value;
        return "";
    }

    /**
     * 列出所有歌单，返回含歌曲数量、手动数量等摘要信息的列表。
     *
     * Lists all playlists with summary info including song count and manual count.
     *
     * @return 歌单摘要列表 / list of playlist summaries
     */
    public List<Map<String, Object>> listPlaylists() {
        List<Playlist> playlists = playlistRepository.findAllByOrderByUpdatedAtDesc();
        if (playlists == null || playlists.isEmpty()) return List.of();

        Map<Long, PlaylistCounts> counts = new HashMap<>();
        List<Long> ids = playlists.stream().map(Playlist::getId).filter(Objects::nonNull).toList();
        for (int offset = 0; offset < ids.size(); offset += 500) {
            List<Long> batch = ids.subList(offset, Math.min(offset + 500, ids.size()));
            List<PlaylistSongRepository.PlaylistSummaryProjection> rows =
                    playlistSongRepository.summarizeByPlaylistIdIn(batch);
            if (rows == null) continue;
            for (PlaylistSongRepository.PlaylistSummaryProjection row : rows) {
                if (row != null && row.getPlaylistId() != null) {
                    counts.put(row.getPlaylistId(), new PlaylistCounts(
                            valueOrZero(row.getSongCount()), valueOrZero(row.getManualCount())));
                }
            }
        }

        return playlists.stream().map(playlist -> {
            PlaylistCounts summary = counts.getOrDefault(playlist.getId(), PlaylistCounts.EMPTY);
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("id", playlist.getId());
            value.put("name", playlist.getName());
            value.put("description", playlist.getDescription());
            value.put("theme", playlist.getTheme());
            value.put("coverUrl", playlist.getCoverPath() == null ? null : "/api/playlists/" + playlist.getId() + "/cover");
            value.put("publicVisible", playlist.isPublicVisible());
            value.put("aiGenerated", playlist.isAiGenerated());
            value.put("songCount", summary.songCount());
            value.put("manualCount", summary.manualCount());
            value.put("updatedAt", playlist.getUpdatedAt());
            return value;
        }).toList();
    }

    private static long valueOrZero(Long value) {
        return value == null ? 0L : value;
    }

    private record PlaylistCounts(long songCount, long manualCount) {
        private static final PlaylistCounts EMPTY = new PlaylistCounts(0, 0);
    }

    /**
     * 获取歌单详情，包含歌曲列表及每首歌的标题、歌手等信息。
     *
     * Gets playlist details including the song list with title, artist, etc.
     *
     * @param playlistId 歌单 ID / playlist ID
     * @return 歌单详情 map / playlist detail map
     */
    public Map<String, Object> playlistDetail(Long playlistId) {
        Playlist playlist = requirePlaylist(playlistId);
        List<PlaylistSong> playlistRows = playlistSongRepository.findByPlaylistIdOrderBySortOrder(playlistId);
        List<Long> songIds = playlistRows.stream().map(PlaylistSong::getSongId).filter(Objects::nonNull).distinct().toList();
        Map<Long, Song> songById = new LinkedHashMap<>();
        if (!songIds.isEmpty()) {
            Iterable<Song> batch = songRepository.findAllById(songIds);
            if (batch != null) batch.forEach(s -> songById.put(s.getId(), s));
            if (songById.isEmpty()) {
                for (Long songId : songIds) {
                    songRepository.findById(songId).ifPresent(s -> songById.put(s.getId(), s));
                }
            }
        }
        Map<String, String> avatarUrls = artistProfileService == null || songById.isEmpty()
                ? null
                : artistProfileService.resolveAvatarUrlsForCredits(
                        songById.values().stream().map(Song::getArtist).filter(Objects::nonNull).toList());
        List<Map<String, Object>> songs = playlistRows.stream()
                .map(item -> {
                    Song song = songById.get(item.getSongId());
                    Map<String, Object> value = new LinkedHashMap<>();
                    value.put("songId", item.getSongId());
                    value.put("title", song == null ? "歌曲已删除" : song.getTitle());
                    value.put("artist", song == null ? "" : song.getArtist());
                    value.put("coverUrl", song != null && song.getCoverPath() != null ? "/api/cover/" + song.getId() : null);
                    value.put("artistAvatarUrl", song == null ? null
                            : avatarUrls != null
                                ? (song.getArtist() == null ? null : avatarUrls.get(song.getArtist()))
                                : com.homektv.common.ArtistAvatarUrl.forCredit(song.getArtist()));
                    value.put("manual", item.isManual());
                    value.put("sortOrder", item.getSortOrder());
                    return value;
                }).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", playlist.getId());
        result.put("name", playlist.getName());
        result.put("description", playlist.getDescription());
        result.put("theme", playlist.getTheme());
        result.put("coverPath", playlist.getCoverPath());
        result.put("coverUrl", playlist.getCoverPath() == null ? null : "/api/playlists/" + playlist.getId() + "/cover");
        result.put("publicVisible", playlist.isPublicVisible());
        result.put("aiGenerated", playlist.isAiGenerated());
        result.put("aiRule", playlist.getAiRule());
        result.put("songs", songs);
        return result;
    }

    /**
     * 创建或更新歌单；名称为空时抛出异常。
     *
     * Creates or updates a playlist; throws when the name is blank.
     *
     * @param playlistId 歌单 ID，为 null 时新建 / playlist ID, create new when null
     * @param name 歌单名称 / playlist name
     * @param description 描述 / description
     * @param theme 主题标签 / theme tag
     * @param publicVisible 是否公开可见 / whether publicly visible
     * @return 保存后的歌单实体 / the saved playlist entity
     */
    @Transactional
    public Playlist savePlaylist(Long playlistId, String name, String description, String theme, boolean publicVisible) {
        if (name == null || name.isBlank()) throw new ApiException("INVALID_ARGUMENT", "歌单名称不能为空");
        Playlist playlist = playlistId == null ? new Playlist() : requirePlaylist(playlistId);
        playlist.setName(name.trim());
        playlist.setDescription(description == null ? "" : description.trim());
        playlist.setTheme(theme == null || theme.isBlank() ? null : theme.trim());
        playlist.setPublicVisible(publicVisible);
        return playlistRepository.save(playlist);
    }

    /**
     * 将 AI 预览结果作为一个原子操作保存为歌单。
     * 先验证全部歌曲，再创建歌单和关联，避免前端逐首请求留下半成品。
     */
    @Transactional
    public Playlist savePlaylistFromPreview(String name, String description, String theme,
                                             boolean publicVisible, List<Long> songIds) {
        if (name == null || name.isBlank()) {
            throw new ApiException("INVALID_ARGUMENT", "歌单名称不能为空");
        }
        if (songIds == null || songIds.isEmpty()) {
            throw new ApiException("INVALID_ARGUMENT", "至少选择一首歌曲");
        }

        LinkedHashSet<Long> uniqueIds = new LinkedHashSet<>();
        for (Long songId : songIds) {
            if (songId == null || songId <= 0) {
                throw new ApiException("INVALID_ARGUMENT", "歌曲 ID 无效");
            }
            uniqueIds.add(songId);
        }
        if (uniqueIds.size() > MAX_PLAYLIST_SONGS) {
            throw new ApiException("PLAYLIST_SONG_LIMIT", "每个歌单最多包含 " + MAX_PLAYLIST_SONGS + " 首歌曲");
        }

        List<Long> orderedIds = List.copyOf(uniqueIds);
        Map<Long, Song> songs = songRepository.findAllById(orderedIds).stream()
                .collect(java.util.stream.Collectors.toMap(Song::getId, song -> song));
        Long missing = orderedIds.stream().filter(id -> !songs.containsKey(id)).findFirst().orElse(null);
        if (missing != null) {
            throw new ApiException("SONG_NOT_FOUND", "歌曲不存在：" + missing);
        }

        String normalizedName = name.trim();
        playlistRepository.lockGeneratedName(normalizedName);
        Playlist playlist = new Playlist();
        playlist.setName(normalizedName);
        playlist.setDescription(description == null ? "" : description.trim());
        playlist.setTheme(theme == null || theme.isBlank() ? "AI 策划" : theme.trim());
        playlist.setPublicVisible(publicVisible);
        playlist.setAiGenerated(true);
        playlist.setAiRule(write(Map.of("source", "AI_PREVIEW")));
        Playlist saved = playlistRepository.save(playlist);

        List<PlaylistSong> items = new ArrayList<>(orderedIds.size());
        for (int index = 0; index < orderedIds.size(); index++) {
            PlaylistSong item = new PlaylistSong();
            item.setPlaylistId(saved.getId());
            item.setSongId(orderedIds.get(index));
            item.setSortOrder(index);
            item.setManual(false);
            items.add(item);
        }
        playlistSongRepository.saveAll(items);
        return saved;
    }

    /**
     * 删除指定歌单。
     *
     * Deletes the specified playlist.
     *
     * @param playlistId 歌单 ID / playlist ID
     */
    @Transactional
    public void deletePlaylist(Long playlistId) {
        Playlist playlist = requirePlaylist(playlistId);
        String oldCoverPath = playlist.getCoverPath();
        playlistRepository.delete(playlist);
        if (assetCleanupService != null) {
            assetCleanupService.afterCommitIfUnreferenced(oldCoverPath);
        }
    }

    /**
     * 向歌单中添加一首歌曲；已存在的歌曲会被忽略。
     *
     * Adds a song to the playlist; silently ignored if the song is already present.
     *
     * @param playlistId 歌单 ID / playlist ID
     * @param songId 歌曲 ID / song ID
     * @return 更新后的歌单详情 / updated playlist detail
     */
    @Transactional
    public Map<String, Object> addPlaylistSong(Long playlistId, Long songId) {
        requirePlaylist(playlistId);
        Song song = songRepository.findById(songId).orElseThrow(() -> new ApiException("SONG_NOT_FOUND", "歌曲不存在"));
        playlistSongRepository.lockPlaylist(playlistId);
        List<PlaylistSong> current = playlistSongRepository.findByPlaylistIdOrderBySortOrder(playlistId);
        if (current.stream().anyMatch(item -> item.getSongId().equals(songId))) return playlistDetail(playlistId);
        if (current.size() >= MAX_PLAYLIST_SONGS) {
            throw new ApiException("PLAYLIST_SONG_LIMIT", "每个歌单最多包含 " + MAX_PLAYLIST_SONGS + " 首歌曲");
        }
        int sortOrder = current.stream().mapToInt(PlaylistSong::getSortOrder).max().orElse(-1) + 1;
        playlistSongRepository.insertManualIfAbsent(playlistId, song.getId(), sortOrder);
        return playlistDetail(playlistId);
    }

    /**
     * 从歌单中移除指定歌曲。
     *
     * Removes the specified song from the playlist.
     *
     * @param playlistId 歌单 ID / playlist ID
     * @param songId 歌曲 ID / song ID
     */
    @Transactional
    public void removePlaylistSong(Long playlistId, Long songId) {
        requirePlaylist(playlistId);
        playlistSongRepository.lockPlaylist(playlistId);
        playlistSongRepository.deleteByPlaylistIdAndSongId(playlistId, songId);
    }

    /**
     * 上传歌单封面图片（仅支持 JPG、PNG、WebP，最大 5MB）。
     *
     * Uploads a cover image for the playlist (JPG/PNG/WebP only, max 5MB).
     *
     * @param playlistId 歌单 ID / playlist ID
     * @param file 上传的图片文件 / uploaded image file
     * @return 更新后的歌单实体 / updated playlist entity
     */
    @Transactional
    public Playlist uploadPlaylistCover(Long playlistId, MultipartFile file) {
        Playlist playlist = requirePlaylist(playlistId);
        if (file == null || file.isEmpty()) throw new ApiException("INVALID_IMAGE", "请选择封面图片");
        if (file.getSize() > 5 * 1024 * 1024) throw new ApiException("IMAGE_TOO_LARGE", "封面图片不能超过 5MB");
        String contentType = file.getContentType() == null ? "" : file.getContentType().toLowerCase();
        String extension = switch (contentType) {
            case "image/png" -> "png";
            case "image/webp" -> "webp";
            case "image/jpeg", "image/jpg" -> "jpg";
            default -> throw new ApiException("INVALID_IMAGE", "仅支持 JPG、PNG 或 WebP 图片");
        };
        try {
            String oldCoverPath = playlist.getCoverPath();
            byte[] image = file.getBytes();
            String outputExtension = extension;
            if (coverImageNormalizer != null) {
                image = normalizeUploadedImage(image);
                outputExtension = "jpg";
            }
            playlist.setCoverPath(assetWriter.writePlaylistCover(playlistId, image, outputExtension));
            Playlist saved = playlistRepository.save(playlist);
            if (assetCleanupService != null) {
                assetCleanupService.afterCommitIfUnreferenced(oldCoverPath);
            }
            return saved;
        } catch (IOException e) {
            throw new ApiException("IMAGE_WRITE_FAILED", "封面保存失败");
        }
    }

    private byte[] normalizeUploadedImage(byte[] source) {
        if (coverImageNormalizer == null) return source;
        try {
            return coverImageNormalizer.normalize(source);
        } catch (ApiException failure) {
            throw new ApiException("INVALID_IMAGE", "封面图片无法识别或尺寸过大");
        }
    }

    /**
     * 重新排列歌单中歌曲的顺序。
     *
     * Reorders the songs within the playlist.
     *
     * @param playlistId 歌单 ID / playlist ID
     * @param songIds   按新顺序排列的歌曲 ID 列表 / ordered song ID list
     * @return 更新后的歌单详情 / updated playlist detail
     */
    @Transactional
    public Map<String, Object> reorderPlaylistSongs(Long playlistId, List<Long> songIds) {
        requirePlaylist(playlistId);
        playlistSongRepository.lockPlaylist(playlistId);
        List<PlaylistSong> current = playlistSongRepository.findByPlaylistIdOrderBySortOrder(playlistId);
        if (songIds == null || songIds.size() != current.size() || new HashSet<>(songIds).size() != current.size()) {
            throw new ApiException("INVALID_PLAYLIST_ORDER", "排序歌曲列表不完整或包含重复项");
        }
        Map<Long, PlaylistSong> bySongId = new HashMap<>();
        current.forEach(item -> bySongId.put(item.getSongId(), item));
        for (int index = 0; index < songIds.size(); index++) {
            PlaylistSong item = bySongId.get(songIds.get(index));
            if (item == null) throw new ApiException("INVALID_PLAYLIST_ORDER", "排序中包含不属于该歌单的歌曲");
            item.setSortOrder(index);
        }
        playlistSongRepository.saveAll(current);
        return playlistDetail(playlistId);
    }

    /**
     * 重新执行失败的 AI 分析任务。
     *
     * Retries a failed AI analysis task.
     *
     * @param taskId 任务 ID / task ID
     * @return 重置后的任务 / the reset task
     */
    public AiAnalysisTask retry(Long taskId) {
        AiAnalysisTask task = requireTask(taskId);
        if ("pending".equals(task.getStatus()) || "processing".equals(task.getStatus())) {
            throw new ApiException("INVALID_AI_TASK", "任务正在处理中，不能重复分析");
        }
        task.setStatus("pending");
        task.setErrorMessage(null);
        taskRepository.save(task);
        dispatchAfterCommit(task.getId());
        return task;
    }

    /**
     * 应用 AI 分类结果到歌曲，可传入覆盖值。
     *
     * Applies AI classification results to the song, with optional override.
     *
     * @param taskId 任务 ID / task ID
     * @param override 覆盖的分类结果，为 null 时使用任务中的结果 / override classification, uses task result when null
     * @return 更新后的歌曲实体 / updated song entity
     */
    @Transactional
    public Object apply(Long taskId, AiSongClassification override) {
        AiAnalysisTask task = requireTask(taskId);
        if (!"review".equals(task.getStatus())) throw new ApiException("INVALID_AI_TASK", "任务不处于待确认状态");
        AiSongClassification result = override == null ? parse(task.getResultJson()) : override;
        Object target;
        if ("IMPORT_RECORD".equals(task.getTargetType())) {
            MediaImportRecord record = importRecordRepository.findById(task.getTargetId())
                    .orElseThrow(() -> new ApiException("IMPORT_RECORD_NOT_FOUND", "导入记录不存在"));
            if (result.title() == null || result.title().isBlank())
                throw new ApiException("AI_RESULT_INVALID", "歌名不能为空");
            record.setParsedTitle(result.title().trim());
            record.setParsedArtist(result.artist() == null ? "" : result.artist().trim());
            record.setReason("人工确认 AI 文件身份：" + (result.reason() == null ? "" : result.reason()));
            target = importRecordRepository.save(record);
        } else {
            target = classificationApplier.apply(task.getSongId(), result);
        }
        task.setStatus("applied");
        task.setResultJson(write(result));
        taskRepository.save(task);
        return target;
    }

    /**
     * 根据 AI 标签自动生成歌单，将匹配标签的歌曲填入，并保留手动添加的曲目。
     *
     * Generates a playlist by AI tag — fills in matching songs while preserving manually added ones.
     *
     * @param name 歌单名称 / playlist name
     * @param tag  AI 分类标签 / AI classification tag
     * @param limit 匹配歌曲数量上限 / max matching songs
     * @return 生成/更新后的歌单实体 / the generated or updated playlist entity
     */
    @Transactional
    public Playlist generatePlaylist(String name, String tag, int limit) {
        if (name == null || name.isBlank() || tag == null || tag.isBlank()) {
            throw new ApiException("INVALID_ARGUMENT", "歌单名称和 AI 标签不能为空");
        }
        String normalizedName = name.trim();
        String normalizedTag = tag.trim();
        playlistRepository.lockGeneratedName(normalizedName);
        Playlist playlist = playlistRepository.findByName(normalizedName).orElseGet(Playlist::new);
        playlist.setName(normalizedName);
        playlist.setTheme(normalizedTag);
        playlist.setDescription("由 AI 标签「" + normalizedTag + "」自动生成");
        playlist.setAiGenerated(true);
        playlist.setAiRule(write(Map.of("tag", normalizedTag, "limit", playlistLimit(limit))));
        playlist = playlistRepository.save(playlist);

        playlistSongRepository.deleteByPlaylistIdAndManualFalse(playlist.getId());
        Set<Long> existing = new HashSet<>();
        int order = 0;
        for (PlaylistSong item : playlistSongRepository.findByPlaylistIdOrderBySortOrder(playlist.getId())) {
            existing.add(item.getSongId());
            order = Math.max(order, item.getSortOrder() + 1);
        }
        int maximum = playlistLimit(limit);
        if (jdbcTemplate != null) {
            long afterId = 0L;
            while (existing.size() < maximum) {
                List<Song> batch = songRepository.findTop500ByIdGreaterThanOrderByIdAsc(afterId);
                if (batch == null || batch.isEmpty()) break;
                for (Song song : batch) {
                    if (song == null || song.getId() == null) continue;
                    afterId = Math.max(afterId, song.getId());
                    if (existing.size() >= maximum) break;
                    if (!matches(song, normalizedTag) || existing.contains(song.getId())) continue;
                    PlaylistSong item = new PlaylistSong();
                    item.setPlaylistId(playlist.getId());
                    item.setSongId(song.getId());
                    item.setSortOrder(order++);
                    item.setManual(false);
                    playlistSongRepository.save(item);
                    existing.add(song.getId());
                }
                if (entityManager != null) {
                    entityManager.flush();
                    entityManager.clear();
                }
                if (batch.size() < SONG_PAGE_SIZE) break;
            }
            return playlist;
        }
        for (int pageNumber = 0; existing.size() < maximum; pageNumber++) {
            Page<Song> page = songPage(pageNumber);
            if (page == null || page.isEmpty()) break;
            for (Song song : page.getContent()) {
                if (existing.size() >= maximum) break;
                if (!matches(song, normalizedTag) || existing.contains(song.getId())) continue;
                PlaylistSong item = new PlaylistSong();
                item.setPlaylistId(playlist.getId());
                item.setSongId(song.getId());
                item.setSortOrder(order++);
                item.setManual(false);
                playlistSongRepository.save(item);
                existing.add(song.getId());
            }
            if (entityManager != null) {
                entityManager.flush();
                entityManager.clear();
            }
            if (!page.hasNext()) break;
        }
        return playlist;
    }

    private Page<Song> songPage(int pageNumber) {
        return songRepository.findAll(PageRequest.of(pageNumber, SONG_PAGE_SIZE,
                Sort.by(Sort.Direction.ASC, "id")));
    }

    private void forEachSong(Consumer<Song> consumer) {
        if (jdbcTemplate != null) {
            long afterId = 0L;
            while (true) {
                List<Song> batch = songRepository.findTop500ByIdGreaterThanOrderByIdAsc(afterId);
                if (batch == null || batch.isEmpty()) return;
                for (Song song : batch) {
                    if (song == null) continue;
                    if (song.getId() != null) afterId = Math.max(afterId, song.getId());
                    consumer.accept(song);
                }
                if (entityManager != null) entityManager.clear();
                if (batch.size() < SONG_PAGE_SIZE) return;
            }
        }
        for (int pageNumber = 0; ; pageNumber++) {
            Page<Song> page = songPage(pageNumber);
            if (page == null || page.isEmpty()) return;
            page.getContent().stream().filter(Objects::nonNull).forEach(consumer);
            if (entityManager != null) entityManager.clear();
            if (!page.hasNext()) return;
        }
    }

    /** Keep playlist preview memory bounded while retaining the old top-5000 rule. */
    private List<Song> playlistCandidates() {
        Comparator<Song> preferred = Comparator.comparingInt(Song::getPlayCount).reversed()
                .thenComparing(song -> song.getAiAnalyzedAt() == null);
        PlaylistCandidateCollector collector = new PlaylistCandidateCollector(preferred);
        forEachSong(collector::accept);
        return collector.finish();
    }

    // 判断歌曲是否匹配指定 AI 标签 / Checks whether a song matches the given AI tag
    private boolean matches(Song song, String tag) {
        return equalsAny(tag, song.getAiLanguage(), song.getAiEra(), song.getAiAgeRange(), song.getAiVocalForm())
                || contains(tag, song.getAiGenres()) || contains(tag, song.getAiThemes()) || contains(tag, song.getTags());
    }

    // 忽略大小写判断 tag 是否等于任一给定值 / Case-insensitive check if tag equals any of the given values
    private boolean equalsAny(String tag, String... values) {
        return Arrays.stream(values).filter(Objects::nonNull).anyMatch(tag::equalsIgnoreCase);
    }

    // 忽略大小写判断 tag 是否存在于数组中 / Case-insensitive check if tag exists in array
    private boolean contains(String tag, String[] values) {
        return values != null && Arrays.stream(values).anyMatch(tag::equalsIgnoreCase);
    }

    // 查找任务，不存在则抛异常 / Find task by ID or throw
    private AiAnalysisTask requireTask(Long id) { return taskRepository.findById(id).orElseThrow(() -> new ApiException("AI_TASK_NOT_FOUND", "AI 任务不存在")); }
    // 查找歌单，不存在则抛异常 / Find playlist by ID or throw
    private Playlist requirePlaylist(Long id) { return playlistRepository.findById(id).orElseThrow(() -> new ApiException("PLAYLIST_NOT_FOUND", "歌单不存在")); }
    // 将 JSON 字符串解析为分类结果对象 / Parse JSON string to classification object
    private AiSongClassification parse(String json) {
        try { return objectMapper.readValue(json, AiSongClassification.class); }
        catch (JsonProcessingException e) { throw new ApiException("AI_RESULT_INVALID", "AI 结果无法解析"); }
    }
    // 将对象序列化为 JSON 字符串 / Serialize object to JSON string
    private String write(Object value) {
        try { return objectMapper.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException("JSON 序列化失败", e); }
    }

    private static final class PlaylistCandidateCollector {
        private final Comparator<Song> preferred;
        private final List<Song> first = new ArrayList<>(MAX_PLAYLIST_CANDIDATES);
        private PriorityQueue<Song> top;

        private PlaylistCandidateCollector(Comparator<Song> preferred) {
            this.preferred = preferred;
        }

        private void accept(Song song) {
            if (top == null && first.size() < MAX_PLAYLIST_CANDIDATES) {
                first.add(song);
                return;
            }
            if (top == null) {
                top = new PriorityQueue<>(MAX_PLAYLIST_CANDIDATES + 1, preferred.reversed());
                top.addAll(first);
                first.clear();
            }
            top.offer(song);
            if (top.size() > MAX_PLAYLIST_CANDIDATES) top.poll();
        }

        private List<Song> finish() {
            if (top == null) return List.copyOf(first);
            return top.stream().sorted(preferred).toList();
        }
    }
}
