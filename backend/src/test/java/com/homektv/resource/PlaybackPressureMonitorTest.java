package com.homektv.resource;

import com.homektv.domain.PlayerState;
import com.homektv.repo.PlayerStateRepository;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PlaybackPressureMonitorTest {
    @Test
    void playingAndQueuedPauseAreBusyButIdleAndUnqueuedPauseAreNot() {
        PlayerStateRepository repository = mock(PlayerStateRepository.class, CALLS_REAL_METHODS);
        PlayerState state = new PlayerState();
        when(repository.findById(PlayerState.SINGLETON_ID)).thenReturn(Optional.of(state));
        PlaybackPressureMonitor monitor = new PlaybackPressureMonitor(repository);

        state.setState("idle");
        monitor.refresh();
        assertThat(monitor.isPlaybackBusy()).isFalse();

        state.setState("playing");
        monitor.refresh();
        assertThat(monitor.isPlaybackBusy()).isTrue();

        state.setState("paused");
        state.setCurrentQueueId(17L);
        monitor.refresh();
        assertThat(monitor.isPlaybackBusy()).isTrue();

        state.setCurrentQueueId(null);
        monitor.refresh();
        assertThat(monitor.isPlaybackBusy()).isFalse();
    }

    @Test
    void failedReadRetainsLastKnownPressureState() {
        PlayerStateRepository repository = mock(PlayerStateRepository.class, CALLS_REAL_METHODS);
        PlayerState state = new PlayerState();
        state.setState("playing");
        when(repository.findById(PlayerState.SINGLETON_ID)).thenReturn(Optional.of(state));
        PlaybackPressureMonitor monitor = new PlaybackPressureMonitor(repository);
        monitor.refresh();
        when(repository.findById(PlayerState.SINGLETON_ID)).thenThrow(new IllegalStateException("offline"));

        monitor.refresh();

        assertThat(monitor.isPlaybackBusy()).isTrue();

        monitor.refresh();

        assertThat(monitor.isPlaybackBusy()).isTrue();
    }

    @Test
    void missingAndUnknownPlaybackStatesFailClosed() {
        PlayerStateRepository repository = mock(PlayerStateRepository.class, CALLS_REAL_METHODS);
        PlaybackPressureMonitor monitor = new PlaybackPressureMonitor(repository);
        doReturn(null).when(repository).getSingleton();

        monitor.refresh();

        assertThat(monitor.isPlaybackBusy()).isTrue();

        PlayerState state = new PlayerState();
        doReturn(state).when(repository).getSingleton();
        state.setState(null);
        monitor.refresh();
        assertThat(monitor.isPlaybackBusy()).isTrue();

        state.setState("starting");
        monitor.refresh();
        assertThat(monitor.isPlaybackBusy()).isTrue();
    }

    @Test
    void throwingListenerDoesNotPreventOtherListenersOrStateUpdates() {
        PlayerStateRepository repository = mock(PlayerStateRepository.class, CALLS_REAL_METHODS);
        PlayerState state = new PlayerState();
        when(repository.findById(PlayerState.SINGLETON_ID)).thenReturn(Optional.of(state));
        PlaybackPressureMonitor monitor = new PlaybackPressureMonitor(repository);
        AtomicInteger laterListenerCalls = new AtomicInteger();
        monitor.addChangeListener(() -> {
            throw new IllegalStateException("listener failure");
        });
        monitor.addChangeListener(laterListenerCalls::incrementAndGet);

        state.setState("idle");
        monitor.refresh();

        assertThat(monitor.isPlaybackBusy()).isFalse();
        assertThat(laterListenerCalls).hasValue(1);
    }

    @Test
    void queuedPauseBecomesIdleAfterGraceWindowOrWhenPersistedPauseIsStale() {
        PlayerStateRepository repository = mock(PlayerStateRepository.class, CALLS_REAL_METHODS);
        PlayerState state = mock(PlayerState.class);
        when(state.getState()).thenReturn("paused");
        when(state.getCurrentQueueId()).thenReturn(21L);
        when(repository.findById(PlayerState.SINGLETON_ID)).thenReturn(Optional.of(state));

        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-16T02:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };

        PlaybackPressureMonitor monitor = new PlaybackPressureMonitor(repository, mutableClock, Duration.ofSeconds(60));
        monitor.refresh();
        assertThat(monitor.isPlaybackBusy()).isTrue();

        now.set(now.get().plusSeconds(59));
        monitor.refresh();
        assertThat(monitor.isPlaybackBusy()).isTrue();

        now.set(now.get().plusSeconds(2));
        monitor.refresh();
        assertThat(monitor.isPlaybackBusy()).isFalse();

        // Stale persisted pause (e.g. watchdog auto-paused hours before restart) starts non-busy immediately.
        when(state.getUpdatedAt()).thenReturn(OffsetDateTime.ofInstant(now.get().minusSeconds(120), ZoneOffset.UTC));
        PlaybackPressureMonitor restarted = new PlaybackPressureMonitor(repository, mutableClock, Duration.ofSeconds(60));
        restarted.initialize();
        assertThat(restarted.isPlaybackBusy()).isFalse();
    }

    @Test
    void scheduledRefreshSleepsForIdleAndPlayingAndPollsOnlyDuringPauseGraceWindow() {
        PlayerStateRepository repository = mock(PlayerStateRepository.class, CALLS_REAL_METHODS);
        PlayerState state = mock(PlayerState.class);
        when(repository.findById(PlayerState.SINGLETON_ID)).thenReturn(Optional.of(state));
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-16T02:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        PlaybackPressureMonitor monitor = new PlaybackPressureMonitor(repository, mutableClock, Duration.ofSeconds(60));

        when(state.getState()).thenReturn("idle");
        monitor.refresh();
        org.mockito.Mockito.clearInvocations(repository);
        monitor.scheduledRefresh();
        org.mockito.Mockito.verifyNoInteractions(repository);

        when(state.getState()).thenReturn("playing");
        monitor.refresh();
        org.mockito.Mockito.clearInvocations(repository);
        monitor.scheduledRefresh();
        org.mockito.Mockito.verifyNoInteractions(repository);

        when(state.getState()).thenReturn("paused");
        when(state.getCurrentQueueId()).thenReturn(99L);
        when(state.getUpdatedAt()).thenReturn(OffsetDateTime.ofInstant(now.get(), ZoneOffset.UTC));
        monitor.refresh();
        org.mockito.Mockito.clearInvocations(repository);
        now.set(now.get().plusSeconds(30));
        monitor.scheduledRefresh();
        org.mockito.Mockito.verify(repository, org.mockito.Mockito.times(1)).getSingleton();
        assertThat(monitor.isPlaybackBusy()).isTrue();

        org.mockito.Mockito.clearInvocations(repository);
        now.set(now.get().plusSeconds(31));
        monitor.scheduledRefresh();
        org.mockito.Mockito.verify(repository, org.mockito.Mockito.times(1)).getSingleton();
        assertThat(monitor.isPlaybackBusy()).isFalse();

        org.mockito.Mockito.clearInvocations(repository);
        monitor.scheduledRefresh();
        org.mockito.Mockito.verifyNoInteractions(repository);
    }
}
