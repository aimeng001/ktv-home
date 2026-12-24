package com.homektv.library;

import com.homektv.config.AppProperties;
import com.homektv.resource.PlaybackPressureMonitor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 后台自动定时增量巡检（无人值守，0 人工干预）。
 * 在满足调度周期时，自动比对 NAS 曲库文件变更并触发增量快扫描；
 * 具备播放压力避让、防并发重入与 NAS 根目录离线熔断保护。
 */
@Component
public class LibraryScheduledScanWorker {
    private static final Logger log = LoggerFactory.getLogger(LibraryScheduledScanWorker.class);

    private final AppProperties props;
    private final LibraryScanCoordinator coordinator;
    private final LibraryScanStateStore stateStore;
    private final PlaybackPressureMonitor pressureMonitor;
    private TaskScheduler taskScheduler;
    private long tickMs = 60_000L;
    private final AtomicBoolean tickScheduled = new AtomicBoolean(false);
    private volatile ScheduledFuture<?> pendingTick;
    private volatile boolean shuttingDown = false;

    @Autowired
    public LibraryScheduledScanWorker(AppProperties props,
                                      LibraryScanCoordinator coordinator,
                                      LibraryScanStateStore stateStore,
                                      PlaybackPressureMonitor pressureMonitor) {
        this.props = props;
        this.coordinator = coordinator;
        this.stateStore = stateStore;
        this.pressureMonitor = pressureMonitor;
    }

    @Autowired(required = false)
    void setTaskScheduler(@Qualifier("taskScheduler") TaskScheduler taskScheduler) {
        this.taskScheduler = taskScheduler;
    }

    @Autowired(required = false)
    void setTickMs(@Value("${home-ktv.library.scheduled-scan-tick-ms:60000}") long tickMs) {
        this.tickMs = Math.max(5_000L, tickMs);
    }

    @EventListener(ApplicationReadyEvent.class)
    void startIfEnabled() {
        if (props.isExternalReadOnly() && props.getScan().getScheduleMinutes() > 0) {
            scheduleNextTick(Instant.now().plusMillis(tickMs));
        }
    }

    @jakarta.annotation.PreDestroy
    void shutdown() {
        shuttingDown = true;
        ScheduledFuture<?> current = this.pendingTick;
        this.pendingTick = null;
        if (current != null && !current.isDone()) {
            current.cancel(false);
        }
        tickScheduled.set(false);
    }

    private void scheduleNextTick(Instant runAt) {
        TaskScheduler scheduler = this.taskScheduler;
        if (shuttingDown || scheduler == null || !tickScheduled.compareAndSet(false, true)) return;
        try {
            pendingTick = scheduler.schedule(() -> {
                tickScheduled.set(false);
                scheduledTick();
            }, runAt);
        } catch (RuntimeException rejected) {
            tickScheduled.set(false);
        }
    }

    public void scheduledTick() {
        if (!props.isExternalReadOnly()) {
            return;
        }

        int intervalMinutes = props.getScan().getScheduleMinutes();
        if (intervalMinutes <= 0) {
            return;
        }

        if (coordinator.hasActiveScan()) {
            scheduleNextTick(Instant.now().plusMillis(tickMs));
            return;
        }

        if (pressureMonitor.isPlaybackBusy()) {
            log.debug("当前大屏或播放端正忙，本次定时增量巡检避让推迟");
            scheduleNextTick(Instant.now().plusMillis(tickMs));
            return;
        }

        LibraryScanStateStore.Snapshot snapshot = stateStore.find().orElse(null);
        if (snapshot == null) {
            scheduleNextTick(Instant.now().plusMillis(tickMs));
            return;
        }

        // 排除当前正在运行的活跃状态（RUNNING），只要处于终态（COMPLETED, IDLE, FAILED, PARTIAL, INTERRUPTED），
        // 并且满足配置的退避周期，就允许自动触发下一次增量巡检以实现故障自愈与无人值守
        if (snapshot.state() == LibraryScanStateStore.State.RUNNING) {
            scheduleNextTick(Instant.now().plusMillis(tickMs));
            return;
        }

        OffsetDateTime lastUpdated = snapshot.updatedAt();
        if (lastUpdated != null && OffsetDateTime.now().isBefore(lastUpdated.plusMinutes(intervalMinutes))) {
            scheduleNextTick(lastUpdated.plusMinutes(intervalMinutes).toInstant());
            return;
        }

        Path root = LibraryModePolicy.activeLibraryRoot(props).toAbsolutePath().normalize();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(root)) {
            log.warn("NAS 外部曲库根目录不可读或可能脱机，自动巡检熔断保护：{}", root);
            scheduleNextTick(Instant.now().plusSeconds(300));
            return;
        }

        log.info("达到定时巡检周期（{}分钟），自动发起 NAS 曲库后台增量快比对", intervalMinutes);
        coordinator.requestScan();
        scheduleNextTick(Instant.now().plusSeconds(intervalMinutes * 60L));
    }
}
