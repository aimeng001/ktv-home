package com.homektv.musicsource;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Face detector contract and persistent Python/OpenCV YuNet stdio worker.
 */
public interface ArtistAvatarFaceDetector extends AutoCloseable {

    DetectionResult detect(byte[] imageBytes);

    @Override
    default void close() {}

    record FaceBox(
            double x,
            double y,
            double w,
            double h,
            double reX,
            double reY,
            double leX,
            double leY,
            double ntX,
            double ntY,
            double rcmX,
            double rcmY,
            double lcmX,
            double lcmY,
            double score
    ) {
        public double centerX() {
            return x + w / 2.0d;
        }

        public double centerY() {
            return y + h / 2.0d;
        }

        public double eyeMidX() {
            boolean hasEyes = (reX > 0 || reY > 0) && (leX > 0 || leY > 0);
            return hasEyes ? (reX + leX) / 2.0d : centerX();
        }

        public double eyeMidY() {
            boolean hasEyes = (reX > 0 || reY > 0) && (leX > 0 || leY > 0);
            return hasEyes ? (reY + leY) / 2.0d : y + h * 0.38d;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record DetectionResult(boolean ok, int width, int height, List<FaceBox> faces, String reason) {
        public static DetectionResult unavailable(String reason) {
            return new DetectionResult(false, 0, 0, List.of(), reason);
        }

        public List<FaceBox> safeFaces() {
            return faces == null ? List.of() : faces;
        }
    }

    /**
     * Persistent single-pipe Python + OpenCV YuNet detector.
     * Falls back cleanly without failing if python3/cv2 is unavailable on the host.
     */
    final class PythonYuNetFaceDetector implements ArtistAvatarFaceDetector {
        private static final Logger log = LoggerFactory.getLogger(PythonYuNetFaceDetector.class);
        private static final long DETECT_TIMEOUT_MS = 8_000L;
        private static final long RETRY_COOLDOWN_MS = 10 * 60_000L;
        private static final long IDLE_SHUTDOWN_MS = 60_000L;
        private static final ObjectMapper MAPPER = new ObjectMapper();

        private final List<String> pythonCandidates;
        private final Path scriptPath;
        private final Path modelPath;
        private final ExecutorService readExecutor = Executors.newVirtualThreadPerTaskExecutor();
        private final ScheduledExecutorService idleScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "yunet-idle-reaper");
            thread.setDaemon(true);
            return thread;
        });
        private final Object ioLock = new Object();
        private final AtomicBoolean unavailableLogged = new AtomicBoolean(false);

        private Process process;
        private DataOutputStream stdin;
        private BufferedReader stdout;
        private ScheduledFuture<?> idleShutdownTask;
        private volatile boolean closed = false;
        private volatile long disabledUntilMillis = 0L;

        public PythonYuNetFaceDetector(Path scriptPath, Path modelPath, String preferredPython) {
            this.scriptPath = Objects.requireNonNull(scriptPath, "scriptPath");
            this.modelPath = Objects.requireNonNull(modelPath, "modelPath");
            if (preferredPython != null && !preferredPython.isBlank()) {
                this.pythonCandidates = List.of(preferredPython.trim(), "python3", "python");
            } else {
                this.pythonCandidates = List.of("python3", "python");
            }
        }

        @Override
        public DetectionResult detect(byte[] imageBytes) {
            if (closed || imageBytes == null || imageBytes.length == 0) {
                return DetectionResult.unavailable("empty_or_closed");
            }
            if (System.currentTimeMillis() < disabledUntilMillis) {
                return DetectionResult.unavailable("cooldown");
            }
            if (!Files.isReadable(scriptPath) || !Files.isReadable(modelPath)) {
                return DetectionResult.unavailable("missing_vision_assets");
            }

            synchronized (ioLock) {
                if (closed || System.currentTimeMillis() < disabledUntilMillis) {
                    return DetectionResult.unavailable("unavailable");
                }
                if (!ensureStarted()) {
                    return DetectionResult.unavailable("python_cv2_unavailable");
                }
                try {
                    stdin.writeInt(imageBytes.length);
                    stdin.write(imageBytes);
                    stdin.flush();

                    BufferedReader currentReader = stdout;
                    CompletableFuture<String> lineFuture = CompletableFuture.supplyAsync(() -> {
                        try {
                            return currentReader.readLine();
                        } catch (IOException e) {
                            return null;
                        }
                    }, readExecutor);

                    String line = lineFuture.get(DETECT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                    if (line == null || line.isBlank()) {
                        destroyProcess();
                        return DetectionResult.unavailable("worker_eof");
                    }
                    scheduleIdleShutdownLocked();
                    DetectionResult parsed = MAPPER.readValue(line, DetectionResult.class);
                    return parsed != null ? parsed : DetectionResult.unavailable("null_response");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    destroyProcess();
                    return DetectionResult.unavailable("interrupted");
                } catch (TimeoutException timeout) {
                    log.debug("YuNet 人脸检测超时，已重置检测进程");
                    destroyProcess();
                    return DetectionResult.unavailable("timeout");
                } catch (Exception failure) {
                    log.debug("YuNet 人脸检测异常：{}", failure.getMessage());
                    destroyProcess();
                    return DetectionResult.unavailable("io_error");
                }
            }
        }

        private boolean ensureStarted() {
            if (process != null && process.isAlive() && stdin != null && stdout != null) {
                return true;
            }
            destroyProcess();
            for (String python : pythonCandidates.stream().distinct().toList()) {
                try {
                    Process candidate = new ProcessBuilder(
                            python,
                            scriptPath.toAbsolutePath().toString(),
                            "--model",
                            modelPath.toAbsolutePath().toString())
                            .redirectError(ProcessBuilder.Redirect.DISCARD)
                            .start();
                    DataOutputStream out = new DataOutputStream(candidate.getOutputStream());
                    BufferedReader in = new BufferedReader(
                            new InputStreamReader(candidate.getInputStream(), StandardCharsets.UTF_8));
                    // Verify worker stays alive cleanly across immediate startup (missing cv2 exits fast).
                    if (candidate.waitFor(120, TimeUnit.MILLISECONDS)) {
                        candidate.destroyForcibly();
                        continue;
                    }
                    this.process = candidate;
                    this.stdin = out;
                    this.stdout = in;
                    scheduleIdleShutdownLocked();
                    return true;
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                } catch (IOException ignored) {
                    // Try next Python executable candidate.
                }
            }
            disabledUntilMillis = System.currentTimeMillis() + RETRY_COOLDOWN_MS;
            if (unavailableLogged.compareAndSet(false, true)) {
                log.info("未检测到可用的 python3/cv2 YuNet 运行时，歌手头像将回退为纯 Java 偏置裁剪");
            }
            return false;
        }

        private void scheduleIdleShutdownLocked() {
            if (idleShutdownTask != null) {
                idleShutdownTask.cancel(false);
                idleShutdownTask = null;
            }
            if (closed || idleScheduler.isShutdown()) {
                return;
            }
            idleShutdownTask = idleScheduler.schedule(() -> {
                synchronized (ioLock) {
                    if (process != null) {
                        log.debug("YuNet 人脸检测进程空闲超过 {}s，已自动退出释放内存", IDLE_SHUTDOWN_MS / 1000L);
                        destroyProcess();
                    }
                }
            }, IDLE_SHUTDOWN_MS, TimeUnit.MILLISECONDS);
        }

        private void destroyProcess() {
            if (idleShutdownTask != null) {
                idleShutdownTask.cancel(false);
                idleShutdownTask = null;
            }
            if (stdin != null) {
                try { stdin.close(); } catch (IOException ignored) {}
                stdin = null;
            }
            if (stdout != null) {
                try { stdout.close(); } catch (IOException ignored) {}
                stdout = null;
            }
            if (process != null) {
                if (process.isAlive()) {
                    process.destroyForcibly();
                    try {
                        process.waitFor(2, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                process = null;
            }
        }

        @Override
        public void close() {
            closed = true;
            synchronized (ioLock) {
                destroyProcess();
            }
            idleScheduler.shutdownNow();
            readExecutor.shutdownNow();
        }
    }
}
