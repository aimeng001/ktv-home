package com.homektv.common;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Daemon executors that reclaim idle worker threads back to zero instead of
 * pinning permanent platform threads on an idle home NAS.
 */
public final class LazyExecutors {
    private static final long DEFAULT_KEEP_ALIVE_SECONDS = 30L;

    private LazyExecutors() {}

    public static ThreadPoolExecutor singleThreadExecutor(String name) {
        return fixedThreadPool(1, name);
    }

    public static ThreadPoolExecutor fixedThreadPool(int size, String name) {
        int threads = Math.max(1, size);
        ThreadFactory factory = daemonFactory(name, threads > 1);
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                threads, threads, DEFAULT_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), factory);
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    public static ScheduledExecutorService singleThreadScheduledExecutor(String name) {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, daemonFactory(name, false));
        scheduler.setKeepAliveTime(DEFAULT_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS);
        scheduler.allowCoreThreadTimeOut(true);
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        return scheduler;
    }

    private static ThreadFactory daemonFactory(String name, boolean numbered) {
        AtomicInteger counter = new AtomicInteger();
        return task -> {
            String threadName = numbered ? name + "-" + counter.incrementAndGet() : name;
            Thread thread = new Thread(task, threadName);
            thread.setDaemon(true);
            return thread;
        };
    }
}
