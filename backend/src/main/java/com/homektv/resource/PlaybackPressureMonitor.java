package com.homektv.resource;

import com.homektv.domain.PlayerState;
import com.homektv.repo.PlayerStateRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.homektv.common.PlaybackStateChangedEvent;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/** Samples the server's playback state for admission decisions; an unreadable state fails busy. */
@Component
public final class PlaybackPressureMonitor {
    private static final Logger log = LoggerFactory.getLogger(PlaybackPressureMonitor.class);
    static final Duration DEFAULT_PAUSED_BUSY_GRACE = Duration.ofSeconds(60);

    private final PlayerStateRepository playerStateRepository;
    private final Clock clock;
    private final Duration pausedBusyGrace;
    private final Object pauseLock = new Object();
    private Long pausedQueueId;
    private Instant pausedObservedAt;
    private final AtomicBoolean playbackBusy = new AtomicBoolean(true);
    private final AtomicBoolean readFailureLogged = new AtomicBoolean();
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();

    @org.springframework.beans.factory.annotation.Autowired
    public PlaybackPressureMonitor(PlayerStateRepository playerStateRepository) {
        this(playerStateRepository, Clock.systemUTC(), DEFAULT_PAUSED_BUSY_GRACE);
    }

    PlaybackPressureMonitor(PlayerStateRepository playerStateRepository, Clock clock, Duration pausedBusyGrace) {
        this.playerStateRepository = Objects.requireNonNull(playerStateRepository, "playerStateRepository");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.pausedBusyGrace = pausedBusyGrace == null || pausedBusyGrace.isNegative()
                ? Duration.ZERO : pausedBusyGrace;
    }

    @PostConstruct
    void initialize() {
        refresh();
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onPlaybackStateChanged(PlaybackStateChangedEvent event) {
        refresh();
    }

    @Scheduled(fixedDelayString = "${app.resource-budget.playback-poll-ms:30000}", scheduler = "realtimeScheduler")
    public void refresh() {
        try {
            boolean sampledBusy = isBusy(playerStateRepository.getSingleton());
            boolean changed = playbackBusy.getAndSet(sampledBusy) != sampledBusy;
            readFailureLogged.set(false);
            if (changed) listeners.forEach(PlaybackPressureMonitor::notifyListener);
        } catch (RuntimeException failure) {
            if (readFailureLogged.compareAndSet(false, true)) {
                log.warn("Unable to sample playback pressure; retaining the last known state (failureType={})",
                        failure.getClass().getSimpleName());
            }
        }
    }

    public boolean isPlaybackBusy() {
        return playbackBusy.get();
    }

    public void addChangeListener(Runnable listener) {
        listeners.add(Objects.requireNonNull(listener, "listener"));
    }

    private boolean isBusy(PlayerState state) {
        if (state == null) {
            resetPauseTracking();
            return true;
        }
        String value = state.getState() == null ? "" : state.getState().trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "idle" -> {
                resetPauseTracking();
                yield false;
            }
            case "playing" -> {
                resetPauseTracking();
                yield true;
            }
            case "paused" -> isPausedStillBusy(state);
            default -> {
                resetPauseTracking();
                yield true;
            }
        };
    }

    private boolean isPausedStillBusy(PlayerState state) {
        Long queueId = state.getCurrentQueueId();
        if (queueId == null) {
            resetPauseTracking();
            return false;
        }
        Instant now = clock.instant();
        Instant persistedUpdatedAt = state.getUpdatedAt() != null ? state.getUpdatedAt().toInstant() : null;
        Instant pausedAt;
        if (persistedUpdatedAt != null && !persistedUpdatedAt.isAfter(now.plusSeconds(5))) {
            pausedAt = persistedUpdatedAt;
            synchronized (pauseLock) {
                pausedQueueId = queueId;
                pausedObservedAt = pausedAt;
            }
        } else {
            synchronized (pauseLock) {
                if (pausedObservedAt == null || !Objects.equals(pausedQueueId, queueId)) {
                    pausedQueueId = queueId;
                    pausedObservedAt = now;
                }
                pausedAt = pausedObservedAt;
            }
        }
        return Duration.between(pausedAt, now).compareTo(pausedBusyGrace) < 0;
    }

    private void resetPauseTracking() {
        synchronized (pauseLock) {
            pausedQueueId = null;
            pausedObservedAt = null;
        }
    }

    private static void notifyListener(Runnable listener) {
        try {
            listener.run();
        } catch (RuntimeException failure) {
            log.warn("Playback pressure listener failed", failure);
        }
    }
}
