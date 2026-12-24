package com.homektv.ws;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homektv.queue.PlaybackService;
import com.homektv.queue.PlaybackTransitionResult;
import com.homektv.queue.FinishResult;
import com.homektv.queue.PositionUpdateResult;
import com.homektv.queue.SnapshotService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class KtvWebSocketHandlerTest {

    private WsBroadcaster broadcaster;
    private SnapshotService snapshotService;
    private PlaybackService playbackService;
    private TvOfflineWatcher offlineWatcher;
    private ActivePlayerRegistry playerRegistry;
    private KtvWebSocketHandler handler;

    @BeforeEach
    void setUp() {
        broadcaster = mock(WsBroadcaster.class);
        snapshotService = mock(SnapshotService.class);
        playbackService = mock(PlaybackService.class);
        offlineWatcher = mock(TvOfflineWatcher.class);
        playerRegistry = new ActivePlayerRegistry();
        handler = new KtvWebSocketHandler(broadcaster, snapshotService, playbackService,
                offlineWatcher, playerRegistry, new ObjectMapper());
    }

    @Test
    void connectionRegistersTvAndSendsFullSnapshot() throws Exception {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn("tv-1");
        when(session.getAttributes()).thenReturn(Map.of("client_type", "tv"));

        handler.afterConnectionEstablished(session);

        verify(broadcaster).register(session);
        verify(offlineWatcher).onTvConnected();
        var events = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster, org.mockito.Mockito.times(2)).sendTo(eq(session), events.capture());
        assertThat(events.getAllValues()).extracting(WsEvent::type)
                .containsExactly(WsEvent.PLAYER_ROLE, WsEvent.SYNC_FULL);
    }

    @Test
    void existingControllerReceivesTvOnlineSnapshotWhenTvConnects() throws Exception {
        ActivePlayerRegistry registry = new ActivePlayerRegistry();
        WsBroadcaster liveBroadcaster = new WsBroadcaster(new ObjectMapper(), registry);
        WebSocketSession controller = mock(WebSocketSession.class);
        when(controller.getId()).thenReturn("controller-1");
        when(controller.getAttributes()).thenReturn(Map.of("client_type", "controller"));
        when(controller.isOpen()).thenReturn(true);
        AtomicReference<String> delivered = new AtomicReference<>();
        CountDownLatch received = new CountDownLatch(1);
        doAnswer(invocation -> {
            delivered.set(((TextMessage) invocation.getArgument(0)).getPayload());
            received.countDown();
            return null;
        }).when(controller).sendMessage(any(TextMessage.class));
        liveBroadcaster.register(controller);

        WebSocketSession tv = mock(WebSocketSession.class);
        when(tv.getId()).thenReturn("tv-1");
        when(tv.getAttributes()).thenReturn(Map.of("client_type", "tv"));
        when(tv.isOpen()).thenReturn(true);
        when(snapshotService.snapshot()).thenReturn(new com.homektv.contract.QueueSnapshot(
                null, List.of(), "idle", 50, false, "accompaniment", true, 1));
        KtvWebSocketHandler liveHandler = new KtvWebSocketHandler(
                liveBroadcaster, snapshotService, playbackService, offlineWatcher,
                registry, new ObjectMapper());

        liveHandler.afterConnectionEstablished(tv);

        assertThat(received.await(2, TimeUnit.SECONDS))
                .as("an already-connected phone must hear that the TV is online")
                .isTrue();
        var event = new ObjectMapper().readTree(delivered.get());
        assertThat(event.path("type").asText()).isEqualTo(WsEvent.PLAYER_STATE);
        assertThat(event.path("payload").path("tvOnline").asBoolean()).isTrue();
    }

    @Test
    void existingControllerReceivesTvOfflineSnapshotWhenLastTvDisconnects() throws Exception {
        ActivePlayerRegistry registry = new ActivePlayerRegistry();
        WsBroadcaster liveBroadcaster = new WsBroadcaster(new ObjectMapper(), registry);
        WebSocketSession controller = mock(WebSocketSession.class);
        when(controller.getId()).thenReturn("controller-1");
        when(controller.getAttributes()).thenReturn(Map.of("client_type", "controller"));
        when(controller.isOpen()).thenReturn(true);
        List<Boolean> observedTvOnline = new CopyOnWriteArrayList<>();
        CountDownLatch received = new CountDownLatch(2);
        doAnswer(invocation -> {
            JsonNode event = new ObjectMapper().readTree(
                    ((TextMessage) invocation.getArgument(0)).getPayload());
            if (WsEvent.PLAYER_STATE.equals(event.path("type").asText())) {
                observedTvOnline.add(event.path("payload").path("tvOnline").asBoolean());
                received.countDown();
            }
            return null;
        }).when(controller).sendMessage(any(TextMessage.class));
        liveBroadcaster.register(controller);

        WebSocketSession tv = mock(WebSocketSession.class);
        when(tv.getId()).thenReturn("tv-1");
        when(tv.getAttributes()).thenReturn(Map.of("client_type", "tv"));
        when(tv.isOpen()).thenReturn(true);
        var online = new com.homektv.contract.QueueSnapshot(
                null, List.of(), "idle", 50, false, "accompaniment", true, 1);
        var offline = new com.homektv.contract.QueueSnapshot(
                null, List.of(), "idle", 50, false, "accompaniment", false, 1);
        when(snapshotService.snapshot()).thenReturn(online, offline);
        KtvWebSocketHandler liveHandler = new KtvWebSocketHandler(
                liveBroadcaster, snapshotService, playbackService, offlineWatcher,
                registry, new ObjectMapper());

        liveHandler.afterConnectionEstablished(tv);
        liveHandler.afterConnectionClosed(tv, org.springframework.web.socket.CloseStatus.NORMAL);

        assertThat(received.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(observedTvOnline).containsExactly(true, false);
    }

    @Test
    void progressMessageUsesQueueIdentityAndClampsOnlyTheBroadcastPayload() throws Exception {
        when(playbackService.updatePosition(21L, -4L))
                .thenReturn(PositionUpdateResult.accepted(new com.homektv.domain.PlayerState()));

        WebSocketSession session = activeLegacySession();
        handler.handleTextMessage(session, new TextMessage(
                "{\"type\":\"progress\",\"payload\":{\"queue_id\":21,\"position_ms\":-4}}"));

        verify(playbackService).updatePosition(21L, -4L);
        var event = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster).broadcastPlaybackExcept(org.mockito.ArgumentMatchers.eq(session.getId()), event.capture());
        assertThat(event.getValue().type()).isEqualTo(WsEvent.PROGRESS);
        assertThat(event.getValue().payload()).isInstanceOf(Map.class);
        Map<?, ?> payload = (Map<?, ?>) event.getValue().payload();
        assertThat(payload.get("position_ms")).isEqualTo(0L);
        assertThat(payload.get("queue_id")).isEqualTo(21L);
    }

    @Test
    void rejectsAnOversizedMessageBeforeJsonParsingOrPlaybackDispatch() throws Exception {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn("oversized");
        when(session.getAttributes()).thenReturn(Map.of("client_type", "h5"));
        when(session.isOpen()).thenReturn(true);

        handler.handleTextMessage(session, new TextMessage("x".repeat(1_048_577)));

        verify(session).close(org.springframework.web.socket.CloseStatus.POLICY_VIOLATION);
        verifyNoInteractions(playbackService);
    }

    @Test
    void staleProgressIsNotBroadcastAfterServiceRejectsIt() throws Exception {
        when(playbackService.updatePosition(21L, 500L))
                .thenReturn(PositionUpdateResult.rejected(new com.homektv.domain.PlayerState()));

        handler.handleTextMessage(activeLegacySession(), new TextMessage(
                "{\"type\":\"progress\",\"payload\":{\"queue_id\":21,\"position_ms\":500}}"));

        verify(broadcaster, org.mockito.Mockito.never()).broadcastPlayback(any(WsEvent.class));
        verify(broadcaster, org.mockito.Mockito.never()).broadcastPlaybackExcept(any(), any(WsEvent.class));
    }

    @Test
    void finishedReportIsAcknowledgedAndBroadcastsHistoryChangeOnlyWhenApplied() throws Exception {
        WebSocketSession active = playerSession("active", "active-token", 2);
        handler.afterConnectionEstablished(active);
        clearInvocations(broadcaster);
        when(playbackService.onFinished(21L))
                .thenReturn(FinishResult.applied(new com.homektv.domain.PlayerState(), 21L));

        handler.handleTextMessage(active, new TextMessage(
                "{\"type\":\"finished\",\"payload\":{\"queue_id\":21,\"generation\":1}}"));

        verify(playbackService).onFinished(21L);
        var ack = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster).sendTo(eq(active), ack.capture());
        assertThat(ack.getValue().type()).isEqualTo(WsEvent.PLAYBACK_REPORT_ACK);
        assertThat(((Map<?, ?>) ack.getValue().payload()).get("report_type")).isEqualTo("finished");
        assertThat(((Map<?, ?>) ack.getValue().payload()).get("status")).isEqualTo("APPLIED");
        var broadcasts = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster, org.mockito.Mockito.times(2)).broadcastPlayback(broadcasts.capture());
        assertThat(broadcasts.getAllValues()).extracting(WsEvent::type)
                .containsExactly(WsEvent.NOW_PLAYING, WsEvent.HISTORY_UPDATED);
    }

    @Test
    void playErrorMessageForwardsBothFileAndQueueIdentity() throws Exception {
        when(playbackService.onPlayError(7L, 8L))
                .thenReturn(PlaybackTransitionResult.accepted(new com.homektv.domain.PlayerState()));

        WebSocketSession active = activeLegacySession();
        handler.handleTextMessage(active, new TextMessage(
                "{\"type\":\"play_error\",\"payload\":{\"file_id\":7,\"queue_id\":8,\"message\":\"读取失败\"}}"));

        verify(playbackService).onPlayError(7L, 8L);
        var ack = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster).sendTo(eq(active), ack.capture());
        assertThat(ack.getValue().type()).isEqualTo(WsEvent.PLAYBACK_REPORT_ACK);
        assertThat(((Map<?, ?>) ack.getValue().payload()).get("queue_id")).isEqualTo(8L);
        assertThat(((Map<?, ?>) ack.getValue().payload()).get("report_type")).isEqualTo("play_error");
        assertThat(((Map<?, ?>) ack.getValue().payload()).get("status")).isEqualTo("APPLIED");
        var toast = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster).broadcast(toast.capture());
        var playback = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster).broadcastPlayback(playback.capture());
        assertThat(toast.getValue().type()).isEqualTo(WsEvent.TOAST);
        assertThat(playback.getValue().type()).isEqualTo(WsEvent.NOW_PLAYING);
        assertThat(((Map<?, ?>) toast.getValue().payload()).get("text"))
                .asString().contains("读取失败");
    }

    @Test
    void playErrorToastBoundsUntrustedReasonBeforeBroadcast() throws Exception {
        when(playbackService.onPlayError(7L, 8L))
                .thenReturn(PlaybackTransitionResult.accepted(new com.homektv.domain.PlayerState()));

        String reason = "异常原因".repeat(20_000);
        handler.handleTextMessage(activeLegacySession(), new TextMessage(
                new ObjectMapper().writeValueAsString(Map.of(
                        "type", "play_error",
                        "payload", Map.of("file_id", 7, "queue_id", 8, "message", reason)))));

        var toast = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster).broadcast(toast.capture());
        String text = (String) ((Map<?, ?>) toast.getValue().payload()).get("text");
        assertThat(text.getBytes(StandardCharsets.UTF_8).length).isLessThan(16 * 1024);
    }

    @Test
    void stalePlayErrorDoesNotBroadcastFeedback() throws Exception {
        when(playbackService.onPlayError(10L, 100L))
                .thenReturn(PlaybackTransitionResult.rejected(new com.homektv.domain.PlayerState()));

        WebSocketSession active = activeLegacySession();
        handler.handleTextMessage(active, new TextMessage(
                "{\"type\":\"play_error\",\"payload\":{\"file_id\":10,\"queue_id\":100,\"message\":\"旧歌曲读取失败\"}}"));

        verify(broadcaster, org.mockito.Mockito.never()).broadcast(any(WsEvent.class));
        var ack = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster).sendTo(eq(active), ack.capture());
        assertThat(((Map<?, ?>) ack.getValue().payload()).get("queue_id")).isEqualTo(100L);
        assertThat(((Map<?, ?>) ack.getValue().payload()).get("status")).isEqualTo("STALE");
    }

    @Test
    void standbyPlayerCannotReportProgress() throws Exception {
        WebSocketSession active = playerSession("active", "active-token", 2);
        WebSocketSession standby = playerSession("standby", "standby-token", 2);
        handler.afterConnectionEstablished(active);
        handler.afterConnectionEstablished(standby);

        handler.handleTextMessage(standby, new TextMessage(
                "{\"type\":\"progress\",\"payload\":{\"queue_id\":21,\"position_ms\":500,\"generation\":0}}"));

        verify(playbackService, never()).updatePosition(any(), any(Long.class));
    }

    @Test
    void protocolV2PlayerMustIncludeQueueIdentityInPlaybackReports() throws Exception {
        WebSocketSession active = playerSession("active", "active-token", 2);
        handler.afterConnectionEstablished(active);

        handler.handleTextMessage(active, new TextMessage(
                "{\"type\":\"progress\",\"payload\":{\"position_ms\":500,\"generation\":1}}"));

        verify(playbackService, never()).updatePosition(any(), any(Long.class));
    }

    @Test
    void legacyPlayerMustIncludeQueueIdentityInPlaybackReports() throws Exception {
        WebSocketSession active = activeLegacySession();

        handler.handleTextMessage(active, new TextMessage(
                "{\"type\":\"progress\",\"payload\":{\"position_ms\":500}}"));

        verify(playbackService, never()).updatePosition(any(), any(Long.class));
    }

    @Test
    void finishedReportWithoutQueueIdentityIsRejectedBeforePlaybackMutation() throws Exception {
        WebSocketSession active = activeLegacySession();

        handler.handleTextMessage(active, new TextMessage(
                "{\"type\":\"finished\",\"payload\":{}}"));

        verify(playbackService, never()).onFinished(any());
        verify(broadcaster, never()).sendTo(eq(active), any(WsEvent.class));
    }

    @Test
    void everyPlaybackReportRejectsNonPositiveOrNonIntegralQueueIdentityBeforeDispatch() throws Exception {
        WebSocketSession active = activeLegacySession();
        List<String> invalidQueueIds = List.of("null", "0", "-1", "21.5", "\"21\"");

        for (String queueId : invalidQueueIds) {
            handler.handleTextMessage(active, new TextMessage("{\"type\":\"progress\",\"payload\":{"
                    + "\"queue_id\":" + queueId + ",\"position_ms\":500}}"));
            handler.handleTextMessage(active, new TextMessage("{\"type\":\"finished\",\"payload\":{"
                    + "\"queue_id\":" + queueId + "}}"));
            handler.handleTextMessage(active, new TextMessage("{\"type\":\"play_error\",\"payload\":{"
                    + "\"queue_id\":" + queueId + "}}"));
        }

        verifyNoInteractions(playbackService);
        verifyNoInteractions(broadcaster);
    }

    @Test
    void activeDisconnectPromotesStandbyAndDoesNotStartOfflineCleanup() throws Exception {
        WebSocketSession active = playerSession("active", "active-token", 2);
        WebSocketSession standby = playerSession("standby", "standby-token", 2);
        when(broadcaster.unregister(active)).thenReturn("tv");
        handler.afterConnectionEstablished(active);
        handler.afterConnectionEstablished(standby);

        handler.afterConnectionClosed(active, org.springframework.web.socket.CloseStatus.NORMAL);

        var events = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster, org.mockito.Mockito.times(2)).sendTo(eq("standby"), events.capture());
        assertThat(events.getAllValues()).extracting(WsEvent::type)
                .containsExactly(WsEvent.PLAYER_ROLE, WsEvent.SYNC_FULL);
        verify(offlineWatcher, never()).onTvDisconnected();
    }

    @Test
    void transportCloseStillUnregistersPlayerAfterBroadcasterAlreadyRemovedSession() throws Exception {
        WebSocketSession active = playerSession("active", "active-token", 1);
        WebSocketSession standby = playerSession("standby", "standby-token", 2);
        handler.afterConnectionEstablished(active);
        handler.afterConnectionEstablished(standby);

        // A failed send may remove the broadcaster entry before Spring invokes
        // the normal close callback. The player lease must still be removed.
        handler.afterConnectionClosed(active, org.springframework.web.socket.CloseStatus.SERVER_ERROR);

        var events = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster, org.mockito.Mockito.times(2)).sendTo(eq("standby"), events.capture());
        assertThat(events.getAllValues()).extracting(WsEvent::type)
                .containsExactly(WsEvent.PLAYER_ROLE, WsEvent.SYNC_FULL);
        verify(offlineWatcher, never()).onTvDisconnected();
    }

    @Test
    void broadcasterDisconnectEventPromotesStandbyAndSendsFreshSnapshot() throws Exception {
        WebSocketSession active = playerSession("active", "active-token", 2);
        WebSocketSession standby = playerSession("standby", "standby-token", 2);
        handler.afterConnectionEstablished(active);
        handler.afterConnectionEstablished(standby);
        clearInvocations(broadcaster);

        ActivePlayerRegistry.Unregistration removal = playerRegistry.unregisterPlayer("active");
        handler.onSessionDisconnected(new WsSessionDisconnectedEvent("active", "tv", removal));

        var events = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster, org.mockito.Mockito.times(2)).sendTo(eq("standby"), events.capture());
        assertThat(events.getAllValues()).extracting(WsEvent::type)
                .containsExactly(WsEvent.PLAYER_ROLE, WsEvent.SYNC_FULL);
        verify(offlineWatcher, never()).onTvDisconnected();
    }

    @Test
    void activeV2HeartbeatRenewsItsLeaseAndReturnsCurrentGeneration() throws Exception {
        WebSocketSession active = playerSession("active", "active-token", 2);
        handler.afterConnectionEstablished(active);
        clearInvocations(broadcaster);

        handler.handleTextMessage(active, new TextMessage(
                "{\"type\":\"ping\",\"payload\":{\"generation\":1}}"));

        var event = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster).sendTo(eq(active), event.capture());
        assertThat(event.getValue().type()).isEqualTo("pong");
        Map<?, ?> payload = (Map<?, ?>) event.getValue().payload();
        assertThat(payload.get("role")).isEqualTo("ACTIVE");
        assertThat(payload.get("generation")).isEqualTo(1L);
    }

    @Test
    void protocolV2HeartbeatWithoutGenerationDoesNotRenewOrReply() throws Exception {
        WebSocketSession active = playerSession("active", "active-token", 2);
        handler.afterConnectionEstablished(active);
        clearInvocations(broadcaster);

        handler.handleTextMessage(active, new TextMessage("{\"type\":\"ping\",\"payload\":{}}"));

        verify(broadcaster, never()).sendTo(eq(active), any(WsEvent.class));
        assertThat(playerRegistry.activeSessionId()).contains("active");
    }

    @Test
    void nonTvConnectionReceivesSnapshotAndNonTvMessagesCannotMutatePlayback() throws Exception {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn("h5-1");
        when(session.getAttributes()).thenReturn(Map.of("client_type", "h5"));

        handler.afterConnectionEstablished(session);
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"ping\"}"));
        handler.handleTextMessage(session, new TextMessage(
                "{\"type\":\"progress\",\"payload\":{\"queue_id\":21,\"position_ms\":500}}"));

        var events = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster, org.mockito.Mockito.times(2)).sendTo(eq(session), events.capture());
        assertThat(events.getAllValues()).extracting(WsEvent::type)
                .containsExactly(WsEvent.SYNC_FULL, "pong");
        verifyNoInteractions(playbackService);
        verifyNoInteractions(offlineWatcher);
    }

    @Test
    void missingClientTypeIsTreatedAsNonTvForConnectionAndHeartbeat() throws Exception {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn("untyped-1");
        when(session.getAttributes()).thenReturn(Map.of("platform", "BROWSER"));

        handler.afterConnectionEstablished(session);
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"ping\"}"));

        var events = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster, org.mockito.Mockito.times(2)).sendTo(eq(session), events.capture());
        assertThat(events.getAllValues()).extracting(WsEvent::type)
                .containsExactly(WsEvent.SYNC_FULL, "pong");
        verifyNoInteractions(offlineWatcher);
    }

    @Test
    void nonTvDisconnectDoesNotNotifyTheTvOfflineWatcher() throws Exception {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn("h5-close");
        when(session.getAttributes()).thenReturn(Map.of("client_type", "h5"));
        handler.afterConnectionEstablished(session);
        clearInvocations(offlineWatcher);

        handler.afterConnectionClosed(session, org.springframework.web.socket.CloseStatus.NORMAL);

        verifyNoInteractions(offlineWatcher);
    }

    @Test
    void closedSessionIsNotClosedAgainWhenItsMessageExceedsTheByteLimit() throws Exception {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn("already-closed");
        when(session.getAttributes()).thenReturn(Map.of("client_type", "h5"));
        when(session.isOpen()).thenReturn(false);

        handler.handleTextMessage(session, new TextMessage("x".repeat(1_048_577)));

        verify(session, never()).close(any(org.springframework.web.socket.CloseStatus.class));
        verifyNoInteractions(playbackService);
    }

    @Test
    void unknownMessageTypeIsIgnoredAndAZeroQueueIdentityIsRejected() throws Exception {
        WebSocketSession active = activeLegacySession();

        handler.handleTextMessage(active, new TextMessage("{\"type\":\"future_event\",\"payload\":{}}"));
        handler.handleTextMessage(active, new TextMessage(
                "{\"type\":\"progress\",\"payload\":{\"queue_id\":0,\"position_ms\":500}}"));

        verifyNoInteractions(playbackService);
        verifyNoInteractions(broadcaster);
    }

    @Test
    void finishedReportThatWasAlreadyAppliedOnlyReturnsItsAcknowledgement() throws Exception {
        WebSocketSession active = activeLegacySession();
        when(playbackService.onFinished(21L))
                .thenReturn(FinishResult.alreadyApplied(new com.homektv.domain.PlayerState(), 21L));

        handler.handleTextMessage(active, new TextMessage(
                "{\"type\":\"finished\",\"payload\":{\"queue_id\":21}}"));

        var ack = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster).sendTo(eq(active), ack.capture());
        assertThat(((Map<?, ?>) ack.getValue().payload()).get("status")).isEqualTo("ALREADY_APPLIED");
        verify(broadcaster, never()).broadcastPlayback(any(WsEvent.class));
    }

    @Test
    void playErrorWithoutAFileIdStillReportsTheQueueItemAndUsesTheDefaultReason() throws Exception {
        WebSocketSession active = playerSession("active", "active-token", 2);
        handler.afterConnectionEstablished(active);
        clearInvocations(broadcaster);
        when(playbackService.onPlayError(null, 8L))
                .thenReturn(PlaybackTransitionResult.accepted(new com.homektv.domain.PlayerState()));

        handler.handleTextMessage(active, new TextMessage(
                "{\"type\":\"play_error\",\"payload\":{\"queue_id\":8,\"generation\":1}}"));

        verify(playbackService).onPlayError(null, 8L);
        var toast = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster).broadcast(toast.capture());
        assertThat(((Map<?, ?>) toast.getValue().payload()).get("text"))
                .asString().contains("媒体读取失败");
        var ack = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster).sendTo(eq(active), ack.capture());
        assertThat(((Map<?, ?>) ack.getValue().payload()).get("queue_id")).isEqualTo(8L);
    }

    @Test
    void disconnectingTheLastTvTriggersOfflineOnlyOnce() throws Exception {
        WebSocketSession active = playerSession("only-tv", "only-token", 1);
        handler.afterConnectionEstablished(active);
        clearInvocations(offlineWatcher);

        handler.afterConnectionClosed(active, org.springframework.web.socket.CloseStatus.NORMAL);
        handler.afterConnectionClosed(active, org.springframework.web.socket.CloseStatus.NORMAL);

        verify(offlineWatcher).onTvDisconnected();
    }

    @Test
    void closingAStandbyTvDoesNotMarkTheActiveTvOffline() throws Exception {
        WebSocketSession active = playerSession("active", "active-token", 2);
        WebSocketSession standby = playerSession("standby", "standby-token", 2);
        handler.afterConnectionEstablished(active);
        handler.afterConnectionEstablished(standby);

        handler.afterConnectionClosed(standby, org.springframework.web.socket.CloseStatus.NORMAL);

        verify(offlineWatcher, never()).onTvDisconnected();
        assertThat(playerRegistry.activeSessionId()).contains("active");
    }

    @Test
    void blankConnectionAttributesFallBackAndInvalidProtocolVersionUsesLegacyRules() throws Exception {
        WebSocketSession first = mock(WebSocketSession.class);
        when(first.getId()).thenReturn("first-tv");
        when(first.getAttributes()).thenReturn(Map.of(
                "client_type", "tv", "client_token", " ", "platform", " ", "protocol_version", "invalid"));
        WebSocketSession second = mock(WebSocketSession.class);
        when(second.getId()).thenReturn("second-tv");
        when(second.getAttributes()).thenReturn(Map.of(
                "client_type", "tv", "client_token", " ", "platform", " ", "protocol_version", "invalid"));

        handler.afterConnectionEstablished(first);
        handler.afterConnectionEstablished(second);

        assertThat(playerRegistry.activeSessionId()).contains("first-tv");
        assertThat(playerRegistry.authorizesUpstream("first-tv", null)).isTrue();
        assertThat(playerRegistry.authorizesUpstream("second-tv", null)).isFalse();
    }

    @Test
    void expiredActiveTvWithoutStandbyDisconnectsAndNotifiesOffline() throws Exception {
        MutableClock clock = installShortLeaseRegistry();
        WebSocketSession active = playerSession("active", "active-token", 2);
        handler.afterConnectionEstablished(active);
        clearInvocations(broadcaster);
        clearInvocations(offlineWatcher);
        clock.advance(Duration.ofSeconds(2));

        handler.handleTextMessage(active, new TextMessage("{\"type\":\"ping\",\"payload\":{\"generation\":1}}"));

        verify(broadcaster).disconnect("active");
        verify(offlineWatcher).onTvDisconnected();
        assertThat(playerRegistry.activeSessionId()).isEmpty();
        verify(broadcaster, never()).sendTo(eq(active), any(WsEvent.class));
    }

    @Test
    void expiredActiveTvPromotesStandbyAndSendsItsFreshSnapshot() throws Exception {
        MutableClock clock = installShortLeaseRegistry();
        WebSocketSession active = playerSession("active", "active-token", 2);
        WebSocketSession standby = playerSession("standby", "standby-token", 2);
        handler.afterConnectionEstablished(active);
        handler.afterConnectionEstablished(standby);
        clearInvocations(broadcaster);
        clearInvocations(offlineWatcher);
        clock.advance(Duration.ofSeconds(2));

        handler.handleTextMessage(active, new TextMessage("{\"type\":\"ping\",\"payload\":{\"generation\":1}}"));

        verify(broadcaster).disconnect("active");
        var events = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster, org.mockito.Mockito.times(2)).sendTo(eq("standby"), events.capture());
        assertThat(events.getAllValues()).extracting(WsEvent::type)
                .containsExactly(WsEvent.PLAYER_ROLE, WsEvent.SYNC_FULL);
        verify(offlineWatcher).onTvConnected();
        verify(offlineWatcher, never()).onTvDisconnected();
        assertThat(playerRegistry.activeSessionId()).contains("standby");
    }

    private WebSocketSession playerSession(String id, String token, int protocolVersion) {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(id);
        when(session.getAttributes()).thenReturn(Map.of(
                "client_type", "tv",
                "client_token", token,
                "protocol_version", String.valueOf(protocolVersion),
                "platform", "ANDROID_TV"));
        return session;
    }

    private WebSocketSession activeLegacySession() {
        String id = "legacy-" + System.nanoTime();
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(id);
        when(session.getAttributes()).thenReturn(Map.of("client_type", "tv"));
        playerRegistry.register(id,
                new ActivePlayerRegistry.PlayerHello(id, "LEGACY", 1));
        return session;
    }


    @Test
    void tvReconnectDisconnectsReplacedOldSession() throws Exception {
        WebSocketSession oldSession = mock(WebSocketSession.class);
        when(oldSession.getId()).thenReturn("tv-old");
        when(oldSession.getAttributes()).thenReturn(Map.of("client_type", "tv", "client_token", "tv-box-1"));

        handler.afterConnectionEstablished(oldSession);
        verify(broadcaster).register(oldSession);

        WebSocketSession newSession = mock(WebSocketSession.class);
        when(newSession.getId()).thenReturn("tv-new");
        when(newSession.getAttributes()).thenReturn(Map.of("client_type", "tv", "client_token", "tv-box-1"));

        handler.afterConnectionEstablished(newSession);
        verify(broadcaster).register(newSession);
        verify(broadcaster).disconnect("tv-old");
    }

    @Test
    void webPlayerCanClaimWhenTvOfflineAndIsPreemptedWhenTvConnects() throws Exception {
        WebSocketSession h5 = mock(WebSocketSession.class);
        when(h5.getId()).thenReturn("h5-player");
        when(h5.getAttributes()).thenReturn(Map.of("client_type", "h5", "client_token", "pc-1"));
        when(broadcaster.isTvOnline()).thenReturn(false);
        when(playbackService.updatePosition(21L, 12_000L))
                .thenReturn(PositionUpdateResult.accepted(new com.homektv.domain.PlayerState()));

        handler.afterConnectionEstablished(h5);
        handler.handleTextMessage(h5, new TextMessage("{\"type\":\"web_player_claim\",\"payload\":{\"force\":false}}"));

        var sent = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster, org.mockito.Mockito.atLeast(3)).sendTo(eq(h5), sent.capture());
        WsEvent roleEvent = sent.getAllValues().stream()
                .filter(e -> WsEvent.PLAYER_ROLE.equals(e.type()))
                .findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> rolePayload = (Map<String, Object>) roleEvent.payload();
        assertThat(rolePayload.get("role")).isEqualTo("ACTIVE");
        long generation = ((Number) rolePayload.get("generation")).longValue();

        handler.handleTextMessage(h5, new TextMessage(
                "{\"type\":\"progress\",\"payload\":{\"queue_id\":21,\"position_ms\":12000,\"generation\":" + generation + "}}"));
        verify(playbackService).updatePosition(21L, 12_000L);

        clearInvocations(broadcaster);
        WebSocketSession tv = mock(WebSocketSession.class);
        when(tv.getId()).thenReturn("tv-1");
        when(tv.getAttributes()).thenReturn(Map.of("client_type", "tv", "client_token", "tv-box"));
        handler.afterConnectionEstablished(tv);

        var preemptEvents = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster).sendTo(eq("h5-player"), preemptEvents.capture());
        assertThat(preemptEvents.getValue().type()).isEqualTo(WsEvent.PLAYER_ROLE);
        @SuppressWarnings("unchecked")
        Map<String, Object> preemptPayload = (Map<String, Object>) preemptEvents.getValue().payload();
        assertThat(preemptPayload.get("role")).isEqualTo("STANDBY");
    }

    @Test
    void staleOrExpiredWebPlayerPingReceivesStandbyDemotionAndObserverUpdate() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-23T00:00:00Z"), ZoneId.of("UTC"));
        WebPlayerCoordinator shortCoordinator = new WebPlayerCoordinator(clock, Duration.ofSeconds(1));
        KtvWebSocketHandler shortHandler = new KtvWebSocketHandler(
                broadcaster, snapshotService, playbackService, offlineWatcher,
                playerRegistry, shortCoordinator, new ObjectMapper());
        WebSocketSession h5 = mock(WebSocketSession.class);
        when(h5.getId()).thenReturn("h5-player");
        when(h5.getAttributes()).thenReturn(Map.of("client_type", "h5", "client_token", "pc-1"));
        when(broadcaster.isTvOnline()).thenReturn(false);

        shortHandler.afterConnectionEstablished(h5);
        shortHandler.handleTextMessage(h5, new TextMessage("{\"type\":\"web_player_claim\",\"payload\":{\"force\":false}}"));
        clearInvocations(broadcaster);

        clock.advance(Duration.ofSeconds(2));
        shortHandler.handleTextMessage(h5, new TextMessage("{\"type\":\"ping\",\"payload\":{\"generation\":1}}"));

        var directEvents = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster, org.mockito.Mockito.atLeast(3)).sendTo(eq(h5), directEvents.capture());
        assertThat(directEvents.getAllValues()).extracting(WsEvent::type)
                .containsSubsequence(WsEvent.PLAYER_ROLE, WsEvent.WEB_PLAYER_STATE, "pong");
        WsEvent roleDemote = directEvents.getAllValues().stream()
                .filter(e -> WsEvent.PLAYER_ROLE.equals(e.type()))
                .findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> rolePayload = (Map<String, Object>) roleDemote.payload();
        assertThat(rolePayload.get("role")).isEqualTo("STANDBY");
        assertThat(rolePayload.get("reason")).isEqualTo("LEASE_EXPIRED");
        verify(broadcaster).broadcastObservers(
                org.mockito.ArgumentMatchers.argThat(event -> WsEvent.WEB_PLAYER_STATE.equals(event.type())));
    }

    private MutableClock installShortLeaseRegistry() {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-23T00:00:00Z"), ZoneId.of("UTC"));
        playerRegistry = new ActivePlayerRegistry(clock, Duration.ofSeconds(1));
        handler = new KtvWebSocketHandler(broadcaster, snapshotService, playbackService,
                offlineWatcher, playerRegistry, new ObjectMapper());
        return clock;
    }

    private static final class MutableClock extends Clock {
        private Instant instant;
        private final ZoneId zone;

        private MutableClock(Instant instant, ZoneId zone) {
            this.instant = instant;
            this.zone = zone;
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId newZone) {
            return new MutableClock(instant, newZone);
        }

        @Override
        public Instant instant() {
            return instant;
        }

        private void advance(Duration duration) {
            instant = instant.plus(duration);
        }
    }

    @Test
    void scheduledSweepExpiresTimedOutSoleTvLeaseAndBroadcastsOfflineSnapshot() throws Exception {
        MutableClock clock = installShortLeaseRegistry();
        WebSocketSession tv = mock(WebSocketSession.class);
        when(tv.getId()).thenReturn("tv-sole");
        when(tv.getAttributes()).thenReturn(Map.of("client_type", "tv", "client_token", "tok", "protocol_version", "2"));

        handler.afterConnectionEstablished(tv);
        clock.advance(Duration.ofSeconds(2));

        handler.sweepExpiredTvLeases();

        verify(broadcaster).disconnect("tv-sole");
        verify(offlineWatcher).onTvDisconnected();
        verify(broadcaster, org.mockito.Mockito.atLeastOnce())
                .broadcastObservers(org.mockito.ArgumentMatchers.argThat(e -> WsEvent.PLAYER_STATE.equals(e.type())));
    }

    @Test
    void scheduledSweepExpiresTimedOutWebPlayerLeaseAndBroadcastsObserverUpdate() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-23T00:00:00Z"), ZoneId.of("UTC"));
        WebPlayerCoordinator shortCoordinator = new WebPlayerCoordinator(clock, Duration.ofSeconds(1));
        KtvWebSocketHandler shortHandler = new KtvWebSocketHandler(
                broadcaster, snapshotService, playbackService, offlineWatcher,
                playerRegistry, shortCoordinator, new ObjectMapper());
        WebSocketSession h5 = mock(WebSocketSession.class);
        when(h5.getId()).thenReturn("h5-timeout");
        when(h5.getAttributes()).thenReturn(Map.of("client_type", "h5", "client_token", "pc-timeout"));
        when(broadcaster.isTvOnline()).thenReturn(false);

        shortHandler.afterConnectionEstablished(h5);
        shortHandler.handleTextMessage(h5, new TextMessage("{\"type\":\"web_player_claim\",\"payload\":{\"force\":false}}"));
        clearInvocations(broadcaster);

        clock.advance(Duration.ofSeconds(2));
        shortHandler.sweepExpiredTvLeases();

        var directEvents = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster, org.mockito.Mockito.atLeast(2)).sendTo(eq("h5-timeout"), directEvents.capture());
        assertThat(directEvents.getAllValues()).extracting(WsEvent::type)
                .containsExactly(WsEvent.PLAYER_ROLE, WsEvent.WEB_PLAYER_STATE);
        @SuppressWarnings("unchecked")
        Map<String, Object> expiredRolePayload = (Map<String, Object>) directEvents.getAllValues().get(0).payload();
        assertThat(expiredRolePayload.get("reason")).isEqualTo("LEASE_EXPIRED");
        verify(broadcaster).broadcastObservers(
                org.mockito.ArgumentMatchers.argThat(e -> WsEvent.WEB_PLAYER_STATE.equals(e.type())));
    }

    @Test
    void activeWebPlayerProgressRenewsLeaseSoSweepDoesNotEvictDuringPlayback() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-23T00:00:00Z"), ZoneId.of("UTC"));
        WebPlayerCoordinator shortCoordinator = new WebPlayerCoordinator(clock, Duration.ofSeconds(2));
        KtvWebSocketHandler shortHandler = new KtvWebSocketHandler(
                broadcaster, snapshotService, playbackService, offlineWatcher,
                playerRegistry, shortCoordinator, new ObjectMapper());
        WebSocketSession h5 = mock(WebSocketSession.class);
        when(h5.getId()).thenReturn("h5-playing");
        when(h5.getAttributes()).thenReturn(Map.of("client_type", "h5", "client_token", "pc-playing"));
        when(broadcaster.isTvOnline()).thenReturn(false);
        when(playbackService.updatePosition(21L, 1_500L))
                .thenReturn(PositionUpdateResult.accepted(new com.homektv.domain.PlayerState()));
        when(playbackService.updatePosition(21L, 3_000L))
                .thenReturn(PositionUpdateResult.accepted(new com.homektv.domain.PlayerState()));

        shortHandler.afterConnectionEstablished(h5);
        shortHandler.handleTextMessage(h5, new TextMessage("{\"type\":\"web_player_claim\",\"payload\":{\"force\":false}}"));
        clearInvocations(broadcaster);

        clock.advance(Duration.ofMillis(1_500));
        shortHandler.handleTextMessage(h5, new TextMessage(
                "{\"type\":\"progress\",\"payload\":{\"queue_id\":21,\"position_ms\":1500,\"generation\":1}}"));
        clock.advance(Duration.ofMillis(1_500));
        shortHandler.handleTextMessage(h5, new TextMessage(
                "{\"type\":\"progress\",\"payload\":{\"queue_id\":21,\"position_ms\":3000,\"generation\":1}}"));
        shortHandler.sweepExpiredTvLeases();

        assertThat(shortCoordinator.status(false).active()).isTrue();
        verify(broadcaster, never()).sendTo(eq("h5-playing"), any(WsEvent.class));
    }

    @Test
    void replacedWebPlayerPingDoesNotReportLeaseExpiredReason() throws Exception {
        WebPlayerCoordinator coordinator = new WebPlayerCoordinator();
        KtvWebSocketHandler liveHandler = new KtvWebSocketHandler(
                broadcaster, snapshotService, playbackService, offlineWatcher,
                playerRegistry, coordinator, new ObjectMapper());
        WebSocketSession first = mock(WebSocketSession.class);
        when(first.getId()).thenReturn("h5-first");
        when(first.getAttributes()).thenReturn(Map.of("client_type", "h5", "client_token", "pc-1"));
        WebSocketSession second = mock(WebSocketSession.class);
        when(second.getId()).thenReturn("h5-second");
        when(second.getAttributes()).thenReturn(Map.of("client_type", "h5", "client_token", "pc-2"));
        when(broadcaster.isTvOnline()).thenReturn(false);

        liveHandler.handleTextMessage(first, new TextMessage("{\"type\":\"web_player_claim\",\"payload\":{\"force\":false}}"));
        liveHandler.handleTextMessage(second, new TextMessage("{\"type\":\"web_player_claim\",\"payload\":{\"force\":true}}"));
        clearInvocations(broadcaster);

        liveHandler.handleTextMessage(first, new TextMessage("{\"type\":\"ping\",\"payload\":{\"generation\":1}}"));

        var events = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster, org.mockito.Mockito.atLeast(3)).sendTo(eq(first), events.capture());
        WsEvent roleEvent = events.getAllValues().stream()
                .filter(e -> WsEvent.PLAYER_ROLE.equals(e.type()))
                .findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> rolePayload = (Map<String, Object>) roleEvent.payload();
        assertThat(rolePayload.get("role")).isEqualTo("STANDBY");
        assertThat(rolePayload).doesNotContainKey("reason");
    }

    @Test
    void forceClaimWebPlayerIsRejectedWhenRoomHostIsClaimedByAnotherUser() throws Exception {
        com.homektv.queue.RoomHostService roomHostService = mock(com.homektv.queue.RoomHostService.class);
        when(roomHostService.isClaimed()).thenReturn(true);
        when(roomHostService.isHost("guest-tok")).thenReturn(false);
        WebPlayerCoordinator coordinator = new WebPlayerCoordinator();
        KtvWebSocketHandler hostGuardedHandler = new KtvWebSocketHandler(
                broadcaster, snapshotService, playbackService, offlineWatcher,
                playerRegistry, coordinator, roomHostService, new ObjectMapper());

        WebSocketSession guest = mock(WebSocketSession.class);
        when(guest.getId()).thenReturn("guest-h5");
        when(guest.getAttributes()).thenReturn(Map.of("client_type", "h5", "client_token", "guest-tok"));
        when(broadcaster.isTvOnline()).thenReturn(false);

        hostGuardedHandler.afterConnectionEstablished(guest);
        clearInvocations(broadcaster);

        hostGuardedHandler.handleTextMessage(guest, new TextMessage(
                "{\"type\":\"web_player_claim\",\"payload\":{\"force\":true}}"));

        var events = org.mockito.ArgumentCaptor.forClass(WsEvent.class);
        verify(broadcaster, org.mockito.Mockito.atLeast(3)).sendTo(eq(guest), events.capture());
        assertThat(events.getAllValues()).extracting(WsEvent::type)
                .contains(WsEvent.PLAYER_ROLE, WsEvent.WEB_PLAYER_STATE, WsEvent.TOAST);
        WsEvent roleEvent = events.getAllValues().stream()
                .filter(e -> WsEvent.PLAYER_ROLE.equals(e.type()))
                .findFirst().orElseThrow();
        assertThat(((Map<?, ?>) roleEvent.payload()).get("role")).isEqualTo("STANDBY");
    }

    @Test
    void activeTvConnectAndWebPlayerClaimTriggerAutoPlayWhenIdle() throws Exception {
        WebSocketSession tv = mock(WebSocketSession.class);
        when(tv.getId()).thenReturn("tv-autoplay");
        when(tv.getAttributes()).thenReturn(Map.of("client_type", "tv"));
        when(playbackService.startAutoPlayIfIdle()).thenReturn(true);

        handler.afterConnectionEstablished(tv);

        verify(playbackService).startAutoPlayIfIdle();
        verify(snapshotService, org.mockito.Mockito.atLeastOnce()).snapshot();

        clearInvocations(playbackService, broadcaster);
        WebSocketSession h5 = mock(WebSocketSession.class);
        when(h5.getId()).thenReturn("h5-autoplay");
        when(h5.getAttributes()).thenReturn(Map.of("client_type", "h5", "client_token", "pc-autoplay"));
        when(broadcaster.isTvOnline()).thenReturn(false);
        when(playbackService.startAutoPlayIfIdle()).thenReturn(true);

        handler.handleTextMessage(h5, new TextMessage("{\"type\":\"web_player_claim\",\"payload\":{\"force\":false}}"));

        verify(playbackService).startAutoPlayIfIdle();
        verify(broadcaster).broadcastPlayback(
                org.mockito.ArgumentMatchers.argThat(e -> WsEvent.NOW_PLAYING.equals(e.type())));
    }
}
