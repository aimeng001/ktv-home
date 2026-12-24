package com.homektv.ws;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homektv.queue.PlaybackService;
import com.homektv.queue.PlaybackTransitionResult;
import com.homektv.queue.PositionUpdateResult;
import com.homektv.queue.FinishResult;
import com.homektv.queue.RoomHostService;
import com.homektv.queue.SnapshotService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.context.event.EventListener;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * KTV WebSocket 处理器（P1.13/P1.15/P1.16，详设§4.1/§4.2）。
 * - 连接建立即推送 sync_full 全量快照
 * - 接收 TV 上行 progress → 转发广播给 H5（歌词/进度同步）
 * - 接收 ping → 回 pong（心跳）
 *
 * KTV WebSocket handler (P1.13/P1.15/P1.16, detailed design §4.1/§4.2).
 * - Pushes a sync_full full snapshot upon connection establishment.
 * - Receives progress messages from TV → broadcasts to H5 clients (lyrics/progress sync).
 * - Receives ping → replies with pong (heartbeat).
 */
@Component
public class KtvWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(KtvWebSocketHandler.class);
    static final int MAX_MESSAGE_BYTES = WsProtocolLimits.MAX_MESSAGE_BYTES;
    private static final int MAX_PLAYBACK_REASON_BYTES = 8 * 1024;

    private final WsBroadcaster broadcaster;
    private final SnapshotService snapshotService;
    private final PlaybackService playbackService;
    private final TvOfflineWatcher tvOfflineWatcher;
    private final ActivePlayerRegistry playerRegistry;
    private final WebPlayerCoordinator webPlayerCoordinator;
    private final RoomHostService roomHostService;
    private final ObjectMapper mapper;
    private org.springframework.scheduling.TaskScheduler realtimeScheduler;
    private long leaseReconcileMs = 10_000L;
    private final java.util.concurrent.atomic.AtomicBoolean leaseSweepScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile java.util.concurrent.ScheduledFuture<?> pendingLeaseSweep;
    private volatile boolean shuttingDown = false;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRealtimeScheduler(
            @org.springframework.beans.factory.annotation.Qualifier("realtimeScheduler")
            org.springframework.scheduling.TaskScheduler realtimeScheduler) {
        this.realtimeScheduler = realtimeScheduler;
        scheduleLeaseSweepIfActive();
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setLeaseReconcileMs(
            @org.springframework.beans.factory.annotation.Value("${app.playback.lease-reconcile-ms:10000}")
            long leaseReconcileMs) {
        this.leaseReconcileMs = Math.max(1_000L, leaseReconcileMs);
    }

    @jakarta.annotation.PreDestroy
    void shutdown() {
        shuttingDown = true;
        java.util.concurrent.ScheduledFuture<?> current = this.pendingLeaseSweep;
        this.pendingLeaseSweep = null;
        if (current != null && !current.isDone()) {
            current.cancel(false);
        }
        leaseSweepScheduled.set(false);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public KtvWebSocketHandler(WsBroadcaster broadcaster, SnapshotService snapshotService,
                               PlaybackService playbackService, TvOfflineWatcher tvOfflineWatcher,
                               ActivePlayerRegistry playerRegistry,
                               WebPlayerCoordinator webPlayerCoordinator,
                               RoomHostService roomHostService,
                               ObjectMapper mapper) {
        this.broadcaster = broadcaster;
        this.snapshotService = snapshotService;
        this.playbackService = playbackService;
        this.tvOfflineWatcher = tvOfflineWatcher;
        this.playerRegistry = playerRegistry;
        this.webPlayerCoordinator = webPlayerCoordinator != null ? webPlayerCoordinator : new WebPlayerCoordinator();
        this.roomHostService = roomHostService;
        this.mapper = mapper;
    }

    public KtvWebSocketHandler(WsBroadcaster broadcaster, SnapshotService snapshotService,
                               PlaybackService playbackService, TvOfflineWatcher tvOfflineWatcher,
                               ActivePlayerRegistry playerRegistry,
                               WebPlayerCoordinator webPlayerCoordinator,
                               ObjectMapper mapper) {
        this(broadcaster, snapshotService, playbackService, tvOfflineWatcher, playerRegistry,
                webPlayerCoordinator, null, mapper);
    }

    public KtvWebSocketHandler(WsBroadcaster broadcaster, SnapshotService snapshotService,
                               PlaybackService playbackService, TvOfflineWatcher tvOfflineWatcher,
                               ActivePlayerRegistry playerRegistry, ObjectMapper mapper) {
        this(broadcaster, snapshotService, playbackService, tvOfflineWatcher, playerRegistry,
                new WebPlayerCoordinator(), null, mapper);
    }

    /**
     * 连接建立后注册会话并推送全量快照；若为 TV 端则触发上线监听。
     *
     * Registers the session and pushes a full snapshot upon connection
     * establishment; triggers online watcher if the client is a TV.
     *
     * @param session WebSocket 会话 / WebSocket session
     */
    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        boolean tvClient = isTv(session);
        boolean tvWasOnline = tvClient && broadcaster.isTvOnline();
        // Linearize the reconnect with the offline watcher before the session
        // becomes visible to isTvOnline(). A running old timer then either
        // finishes before this connection is accepted or observes its new epoch.
        if (tvClient) {
            tvOfflineWatcher.onTvConnected();
        }
        broadcaster.register(session);
        if (tvClient) {
            preemptActiveWebPlayer();
            ActivePlayerRegistry.Assignment assignment = playerRegistry.register(
                    session.getId(), playerHello(session));
            sendRole(session, assignment);
            scheduleLeaseSweepIfActive();
            assignment.replacedSessionId().ifPresent(broadcaster::disconnect);
            if (assignment.role() == ActivePlayerRegistry.Role.STANDBY) {
                if (!tvWasOnline) broadcastObserverSnapshot();
                return;
            }
            playbackService.startAutoPlayIfIdle();
        }
        // 连接/重连即推全量快照（详设§4.1）
        var snapshot = snapshotService.snapshot();
        broadcaster.sendTo(session, WsEvent.of(WsEvent.SYNC_FULL, snapshot));
        if (tvClient && !tvWasOnline) {
            broadcaster.broadcastObservers(WsEvent.of(WsEvent.PLAYER_STATE, snapshot));
        }
        log.debug("WS 连接建立: {}，当前在线 {}", session.getId(), broadcaster.sessionCount());
    }

    /**
     * 处理上行消息：ping/pong 心跳、TV 播放进度广播、曲目完成/播放错误切歌。
     *
     * Handles incoming messages: ping/pong heartbeat, TV playback progress
     * broadcast, track finished / play-error skip and broadcast.
     *
     * @param session WebSocket 会话 / WebSocket session
     * @param message 文本消息 / text message
     */
    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        Integer wireBytes = WebSocketUtf8Budget.countAtMost(message.getPayload(), MAX_MESSAGE_BYTES);
        if (wireBytes == null) {
            log.warn("拒绝超大 WebSocket 消息: session={}, utf8Bytes>{}", session.getId(), MAX_MESSAGE_BYTES);
            if (session.isOpen()) session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        JsonNode node = mapper.readTree(message.getPayload());
        String type = node.path("type").asText("");

        if (("progress".equals(type) || "finished".equals(type) || "play_error".equals(type))
                && !authorizesPlaybackReport(session, node)) {
            return;
        }

        switch (type) {
            case "ping" -> handlePing(session, node);
            case "web_player_claim" -> handleWebPlayerClaim(session, node);
            case "web_player_release" -> handleWebPlayerRelease(session);
            case "web_player_status" -> handleWebPlayerStatus(session);
            case "progress" -> {
                // TV 上行播放进度 → 转发给所有端（详设§4.2 progress）
                long positionMs = node.path("payload").path("position_ms").asLong(0);
                long queueId = node.path("payload").path("queue_id").asLong();
                PositionUpdateResult result;
                if (node.path("payload").has("seek_sequence")) {
                    long seekSequence = node.path("payload").path("seek_sequence").asLong(0);
                    result = playbackService.updatePosition(queueId, positionMs, seekSequence);
                } else {
                    result = playbackService.updatePosition(queueId, positionMs);
                }
                if (result == null || !result.accepted()) {
                    return;
                }
                if (result.state() != null && result.state().getPositionMs() > 0) {
                    // Valid progress update keeps playback healthy
                }
                java.util.Map<String, Object> progress = new java.util.LinkedHashMap<>();
                progress.put("position_ms", result.state().getPositionMs());
                progress.put("queue_id", queueId);
                progress.put("seek_sequence", result.state().getSeekSequence());
                broadcaster.broadcastPlaybackExcept(session.getId(), WsEvent.of(WsEvent.PROGRESS, progress));
            }
            case "finished" -> {
                // TV 上报当前曲目播放完成 → 推进队列并广播
                long queueId = node.path("payload").path("queue_id").asLong();
                FinishResult result = playbackService.onFinished(queueId);
                broadcaster.sendTo(session, WsEvent.of(WsEvent.PLAYBACK_REPORT_ACK,
                        java.util.Map.of(
                                "queue_id", queueId,
                                "report_type", "finished",
                                "status", result.status().name())));
                if (result.status() == FinishResult.Status.APPLIED) {
                    broadcaster.broadcastPlayback(WsEvent.of(WsEvent.NOW_PLAYING, snapshotService.snapshot()));
                    broadcaster.broadcastPlayback(WsEvent.of(WsEvent.HISTORY_UPDATED,
                            java.util.Map.of("queue_id", queueId)));
                }
            }
            case "play_error" -> {
                // TV 无法读取当前媒体时按异常切歌，避免队列卡死；将原因同步给手机端。
                String reason = WebSocketUtf8Budget.truncateToByteLimit(
                        node.path("payload").path("message").asText("媒体读取失败"),
                        MAX_PLAYBACK_REASON_BYTES);
                Long fileId = node.path("payload").path("file_id").isNumber()
                        ? node.path("payload").path("file_id").asLong() : null;
                long queueId = node.path("payload").path("queue_id").asLong();
                PlaybackTransitionResult result = playbackService.onPlayError(fileId, queueId);
                broadcaster.sendTo(session, WsEvent.of(WsEvent.PLAYBACK_REPORT_ACK,
                        java.util.Map.of(
                                "queue_id", queueId,
                                "report_type", "play_error",
                                "status", result.accepted() ? "APPLIED" : "STALE")));
                if (!result.accepted()) return;
                if (result.circuitBroken()) {
                    broadcaster.broadcast(WsEvent.of(WsEvent.TOAST,
                            java.util.Map.of("text", "连续多首歌曲播放失败，已暂停以保护队列，请检查网络或媒体源")));
                    broadcaster.broadcastPlayback(WsEvent.of(WsEvent.PLAYER_STATE, snapshotService.snapshot()));
                    return;
                }
                broadcaster.broadcast(WsEvent.of(WsEvent.TOAST,
                        java.util.Map.of("text", "当前歌曲播放失败，已自动切换下一首：" + reason)));
                broadcaster.broadcastPlayback(WsEvent.of(WsEvent.NOW_PLAYING, snapshotService.snapshot()));
            }
            default -> log.debug("未知 WS 消息类型: {}", type);
        }
    }

    /**
     * 连接关闭时注销会话；若为 TV 端则触发离线监听。
     *
     * Unregisters the session on close; triggers offline watcher if the
     * client was a TV.
     *
     * @param session WebSocket 会话 / WebSocket session
     * @param status  关闭状态 / close status
     */
    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        unregister(session);
        log.debug("WS 连接关闭: {}，剩余在线 {}", session.getId(), broadcaster.sessionCount());
    }

    /**
     * 传输异常时注销会话并记录日志；若为 TV 端则触发离线监听。
     *
     * Unregisters the session and logs the error on transport failure;
     * triggers offline watcher if the client was a TV.
     *
     * @param session   WebSocket 会话 / WebSocket session
     * @param exception 异常 / the exception
     */
    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        log.debug("WS 传输错误 {}: {}", session.getId(), exception.getMessage());
        unregister(session);
    }

    /** Completes player promotion when the broadcaster discovered the broken transport. */
    @EventListener
    void onSessionDisconnected(WsSessionDisconnectedEvent event) {
        handlePlayerUnregistration(event.sessionId(), event.clientType(), event.playerRemoval());
    }

    private boolean isTv(WebSocketSession session) {
        Object type = session.getAttributes().get("client_type");
        return "tv".equals(type == null ? null : type.toString());
    }

    private void unregister(WebSocketSession session) {
        String clientType = broadcaster.unregister(session);
        ActivePlayerRegistry.Unregistration removal = playerRegistry.unregisterPlayer(session.getId());
        handlePlayerUnregistration(session.getId(), isTv(session) ? "tv" : clientType, removal);
    }

    private void handlePlayerUnregistration(String sessionId, String clientType,
                                            ActivePlayerRegistry.Unregistration removal) {
        if (!"tv".equals(clientType)) {
            WebPlayerCoordinator.ReleaseOutcome outcome = webPlayerCoordinator.release(sessionId);
            if (outcome.released()) {
                broadcaster.broadcastObservers(WsEvent.of(WsEvent.WEB_PLAYER_STATE, outcome.status()));
            }
            return;
        }
        if (!removal.removed()) {
            return;
        }
        java.util.Optional<ActivePlayerRegistry.Promotion> promotion = removal.promotion();
        if (promotion.isPresent()) {
            ActivePlayerRegistry.Promotion next = promotion.get();
            sendRole(next.sessionId(), next.assignment());
            broadcaster.sendTo(next.sessionId(),
                    WsEvent.of(WsEvent.SYNC_FULL, snapshotService.snapshot()));
            tvOfflineWatcher.onTvConnected();
            broadcastObserverSnapshot();
            return;
        }
        if (playerRegistry.activeSessionId().isEmpty()) {
            tvOfflineWatcher.onTvDisconnected();
            broadcastObserverSnapshot();
        }
    }

    private ActivePlayerRegistry.PlayerHello playerHello(WebSocketSession session) {
        String token = attribute(session, "client_token", session.getId());
        String platform = attribute(session, "platform", "LEGACY");
        int protocolVersion;
        try {
            protocolVersion = Integer.parseInt(attribute(session, "protocol_version", "1"));
        } catch (NumberFormatException ignored) {
            protocolVersion = 1;
        }
        return new ActivePlayerRegistry.PlayerHello(token, platform, protocolVersion);
    }

    private boolean authorizesPlaybackReport(WebSocketSession session, JsonNode node) {
        JsonNode generation = node.path("payload").path("generation");
        Long value = generation.isIntegralNumber() ? generation.asLong() : null;
        JsonNode queueId = node.path("payload").path("queue_id");
        if (!queueId.isIntegralNumber() || queueId.asLong() <= 0) {
            return false;
        }
        if (isTv(session)) {
            return playerRegistry.authorizesUpstream(session.getId(), value);
        }
        return !broadcaster.isTvOnline()
                && webPlayerCoordinator.authorizesUpstream(session.getId(), value);
    }

    private void sendRole(WebSocketSession session, ActivePlayerRegistry.Assignment assignment) {
        sendRole(session, assignment, null);
    }

    private void sendRole(WebSocketSession session, ActivePlayerRegistry.Assignment assignment,
                          String reason) {
        broadcaster.sendTo(session, WsEvent.of(WsEvent.PLAYER_ROLE,
                assignmentPayload(assignment, reason)));
    }

    private void sendRole(String sessionId, ActivePlayerRegistry.Assignment assignment) {
        sendRole(sessionId, assignment, null);
    }

    private void sendRole(String sessionId, ActivePlayerRegistry.Assignment assignment,
                          String reason) {
        broadcaster.sendTo(sessionId, WsEvent.of(WsEvent.PLAYER_ROLE,
                assignmentPayload(assignment, reason)));
    }

    private void preemptActiveWebPlayer() {
        webPlayerCoordinator.clearForTvPreemption().ifPresent(webSessionId -> {
            sendRole(webSessionId, new ActivePlayerRegistry.Assignment(
                    ActivePlayerRegistry.Role.STANDBY, 0, webPlayerCoordinator.leaseMs()));
            broadcaster.broadcastObservers(WsEvent.of(
                    WsEvent.WEB_PLAYER_STATE, new WebPlayerCoordinator.WebPlayerStatus(false, null)));
        });
    }

    private void handleWebPlayerClaim(WebSocketSession session, JsonNode node) {
        if (isTv(session)) {
            return;
        }
        boolean force = node.path("payload").path("force").asBoolean(false);
        String clientToken = attribute(session, "client_token", session.getId());
        if (force && roomHostService != null && roomHostService.isClaimed()
                && !roomHostService.isHost(clientToken)) {
            sendRole(session, new ActivePlayerRegistry.Assignment(
                    ActivePlayerRegistry.Role.STANDBY, 0, webPlayerCoordinator.leaseMs()));
            broadcaster.sendTo(session, WsEvent.of(
                    WsEvent.WEB_PLAYER_STATE, webPlayerCoordinator.status(broadcaster.isTvOnline())));
            broadcaster.sendTo(session, WsEvent.of(
                    WsEvent.TOAST, java.util.Map.of("text", "房间已启用房主控制，只有房主可强制接管主播放端")));
            return;
        }
        WebPlayerCoordinator.ClaimOutcome outcome = webPlayerCoordinator.claim(
                session.getId(), clientToken, force, broadcaster.isTvOnline());
        outcome.replacedSessionId().ifPresent(oldId -> sendRole(
                oldId, new ActivePlayerRegistry.Assignment(
                        ActivePlayerRegistry.Role.STANDBY, 0, webPlayerCoordinator.leaseMs())));
        sendRole(session, outcome.assignment());
        if (outcome.assignment().role() == ActivePlayerRegistry.Role.ACTIVE) {
            scheduleLeaseSweepIfActive();
        }
        broadcaster.sendTo(session, WsEvent.of(WsEvent.WEB_PLAYER_STATE, outcome.status()));
        if (outcome.stateChanged()) {
            broadcaster.broadcastObservers(WsEvent.of(WsEvent.WEB_PLAYER_STATE, outcome.status()));
        }
        if (outcome.assignment().role() == ActivePlayerRegistry.Role.ACTIVE
                && playbackService.startAutoPlayIfIdle()) {
            broadcaster.broadcastPlayback(WsEvent.of(WsEvent.NOW_PLAYING, snapshotService.snapshot()));
        }
    }

    private void handleWebPlayerRelease(WebSocketSession session) {
        if (isTv(session)) {
            return;
        }
        WebPlayerCoordinator.ReleaseOutcome outcome = webPlayerCoordinator.release(session.getId());
        sendRole(session, new ActivePlayerRegistry.Assignment(
                ActivePlayerRegistry.Role.STANDBY, 0, webPlayerCoordinator.leaseMs()));
        broadcaster.sendTo(session, WsEvent.of(WsEvent.WEB_PLAYER_STATE, outcome.status()));
        if (outcome.released()) {
            broadcaster.broadcastObservers(WsEvent.of(WsEvent.WEB_PLAYER_STATE, outcome.status()));
        }
    }

    private void handleWebPlayerStatus(WebSocketSession session) {
        if (isTv(session)) {
            return;
        }
        broadcaster.sendTo(session, WsEvent.of(
                WsEvent.WEB_PLAYER_STATE, webPlayerCoordinator.status(broadcaster.isTvOnline())));
    }

    private void handlePing(WebSocketSession session, JsonNode node) {
        if (!isTv(session)) {
            JsonNode generation = node.path("payload").path("generation");
            Long value = generation.isIntegralNumber() ? generation.asLong() : null;
            boolean tvOnline = broadcaster.isTvOnline();
            if (value != null) {
                WebPlayerCoordinator.HeartbeatOutcome outcome =
                        webPlayerCoordinator.heartbeatOutcome(session.getId(), value, tvOnline);
                if (outcome.assignment().isPresent()) {
                    broadcaster.sendTo(session, WsEvent.of("pong", assignmentPayload(outcome.assignment().get())));
                    return;
                }
                if (value > 0) {
                    boolean leaseExpired = !tvOnline && (outcome.expiredCleared() || !outcome.status().active());
                    sendRole(session, new ActivePlayerRegistry.Assignment(
                            ActivePlayerRegistry.Role.STANDBY, 0, webPlayerCoordinator.leaseMs()),
                            leaseExpired ? "LEASE_EXPIRED" : null);
                    broadcaster.sendTo(session, WsEvent.of(WsEvent.WEB_PLAYER_STATE, outcome.status()));
                }
                if (outcome.expiredCleared()) {
                    broadcaster.broadcastObservers(WsEvent.of(WsEvent.WEB_PLAYER_STATE, outcome.status()));
                }
            }
            broadcaster.sendTo(session, WsEvent.of("pong", null));
            return;
        }
        handleTvExpiration(playerRegistry.expireAndPromote().orElse(null));
        JsonNode generation = node.path("payload").path("generation");
        Long value = generation.isIntegralNumber() ? generation.asLong() : null;
        playerRegistry.heartbeat(session.getId(), value)
                .ifPresent(assignment -> broadcaster.sendTo(session,
                        WsEvent.of("pong", assignmentPayload(assignment))));
    }

    /** 按需清理断电/半开超时的物理 TV 租约与网页主屏租约；无活跃端时彻底零调度。 */
    public void sweepExpiredTvLeases() {
        handleTvExpiration(playerRegistry.expireAndPromote().orElse(null));
        sweepExpiredWebPlayerLease();
        scheduleLeaseSweepIfActive();
    }

    private void scheduleLeaseSweepIfActive() {
        if (shuttingDown || !hasPotentialPlayerLease()) return;
        org.springframework.scheduling.TaskScheduler scheduler = this.realtimeScheduler;
        if (scheduler == null || !leaseSweepScheduled.compareAndSet(false, true)) return;
        try {
            pendingLeaseSweep = scheduler.schedule(() -> {
                leaseSweepScheduled.set(false);
                sweepExpiredTvLeases();
            }, java.time.Instant.now().plusMillis(leaseReconcileMs));
        } catch (RuntimeException rejected) {
            leaseSweepScheduled.set(false);
        }
    }

    private boolean hasPotentialPlayerLease() {
        return broadcaster.isTvOnline()
                || playerRegistry.activeSessionId().isPresent()
                || webPlayerCoordinator.status(false).active();
    }

    private void sweepExpiredWebPlayerLease() {
        if (broadcaster.isTvOnline()) {
            return;
        }
        webPlayerCoordinator.expireActiveSession().ifPresent(expiredSessionId -> {
            sendRole(expiredSessionId, new ActivePlayerRegistry.Assignment(
                    ActivePlayerRegistry.Role.STANDBY, 0, webPlayerCoordinator.leaseMs()),
                    "LEASE_EXPIRED");
            WebPlayerCoordinator.WebPlayerStatus status = webPlayerCoordinator.status(false);
            broadcaster.sendTo(expiredSessionId, WsEvent.of(WsEvent.WEB_PLAYER_STATE, status));
            broadcaster.broadcastObservers(WsEvent.of(WsEvent.WEB_PLAYER_STATE, status));
        });
    }

    private void handleTvExpiration(ActivePlayerRegistry.Expiration expiration) {
        if (expiration == null) return;
        broadcaster.disconnect(expiration.expiredSessionId());
        if (expiration.promotion().isPresent()) {
            promote(expiration.promotion().get());
        } else {
            tvOfflineWatcher.onTvDisconnected();
            broadcastObserverSnapshot();
        }
    }

    private void promote(ActivePlayerRegistry.Promotion next) {
        sendRole(next.sessionId(), next.assignment());
        broadcaster.sendTo(next.sessionId(),
                WsEvent.of(WsEvent.SYNC_FULL, snapshotService.snapshot()));
        tvOfflineWatcher.onTvConnected();
        broadcastObserverSnapshot();
    }

    private void broadcastObserverSnapshot() {
        broadcaster.broadcastObservers(WsEvent.of(WsEvent.PLAYER_STATE, snapshotService.snapshot()));
    }

    private java.util.Map<String, Object> assignmentPayload(
            ActivePlayerRegistry.Assignment assignment) {
        return java.util.Map.of(
                "role", assignment.role().name(),
                "generation", assignment.generation(),
                "lease_ms", assignment.leaseMs());
    }

    private java.util.Map<String, Object> assignmentPayload(
            ActivePlayerRegistry.Assignment assignment, String reason) {
        if (reason == null || reason.isBlank()) {
            return assignmentPayload(assignment);
        }
        java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("role", assignment.role().name());
        payload.put("generation", assignment.generation());
        payload.put("lease_ms", assignment.leaseMs());
        payload.put("reason", reason);
        return payload;
    }

    private String attribute(WebSocketSession session, String name, String fallback) {
        Object value = session.getAttributes().get(name);
        return value == null || value.toString().isBlank() ? fallback : value.toString();
    }
}
