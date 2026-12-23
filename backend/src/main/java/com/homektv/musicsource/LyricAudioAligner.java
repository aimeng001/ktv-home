package com.homektv.musicsource;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 歌词与媒体音频自动对齐契约。
 * 默认实现基于 0.86MB 纯 NumPy FSMN-VAD + FFmpeg 内存管道（pipe:1），
 * 零磁盘转码缓存、零只读 NAS 源盘写入。
 */
public interface LyricAudioAligner {

    AlignResult align(Path mediaFile, String lrcText, int maxShiftMs);

    @JsonIgnoreProperties(ignoreUnknown = true)
    record AlignResult(
            boolean ok,
            int offsetMs,
            double confidence,
            boolean confident,
            int firstHalfOffsetMs,
            int secondHalfOffsetMs,
            int driftMs,
            boolean driftWarning,
            int lineCount,
            int durationMs,
            int elapsedMs,
            String reason,
            String message
    ) {
        public static AlignResult failure(String reason, String message) {
            return new AlignResult(false, 0, 0.0d, false, 0, 0, 0, false, 0, 0, 0, reason, message);
        }
    }

    @Component
    final class PythonVadLyricAligner implements LyricAudioAligner {
        private static final Logger log = LoggerFactory.getLogger(PythonVadLyricAligner.class);
        private static final long ALIGN_TIMEOUT_SECONDS = 50L;
        private static final int MAX_CONCURRENT_JOBS = 2;
        private static final ObjectMapper MAPPER = new ObjectMapper();

        private final String ffmpegPath;
        private final List<String> pythonCandidates;
        private final String configuredScriptPath;
        private final String configuredModelPath;
        private final Semaphore concurrencyGuard = new Semaphore(MAX_CONCURRENT_JOBS, true);
        private final ExecutorService ioExecutor = Executors.newVirtualThreadPerTaskExecutor();

        @Autowired
        public PythonVadLyricAligner(
                @Value("${app.transcode.ffmpeg-path:ffmpeg}") String ffmpegPath,
                @Value("${app.lyric-align.python-path:}") String preferredPython,
                @Value("${app.lyric-align.script-path:}") String configuredScriptPath,
                @Value("${app.lyric-align.model-path:}") String configuredModelPath) {
            this.ffmpegPath = (ffmpegPath == null || ffmpegPath.isBlank()) ? "ffmpeg" : ffmpegPath.trim();
            this.configuredScriptPath = configuredScriptPath == null ? "" : configuredScriptPath.trim();
            this.configuredModelPath = configuredModelPath == null ? "" : configuredModelPath.trim();
            List<String> candidates = new ArrayList<>();
            if (preferredPython != null && !preferredPython.isBlank()) {
                candidates.add(preferredPython.trim());
            }
            candidates.add("python3");
            candidates.add("python");
            this.pythonCandidates = candidates.stream().distinct().toList();
        }

        @Override
        public AlignResult align(Path mediaFile, String lrcText, int maxShiftMs) {
            if (mediaFile == null || !Files.isReadable(mediaFile)) {
                return AlignResult.failure("media_unreadable", "媒体文件不可读，无法对齐");
            }
            if (lrcText == null || lrcText.isBlank()) {
                return AlignResult.failure("lyric_empty", "歌词内容为空，无法对齐");
            }
            AssetPair assets = resolveAssets();
            if (assets == null) {
                return AlignResult.failure("missing_vad_assets", "未找到内置 VAD 对齐模型或脚本（/app/audio/）");
            }
            int boundedShift = Math.max(1_000, Math.min(60_000, maxShiftMs <= 0 ? 15_000 : maxShiftMs));
            boolean acquired = false;
            try {
                acquired = concurrencyGuard.tryAcquire(5, TimeUnit.SECONDS);
                if (!acquired) {
                    return AlignResult.failure("aligner_busy", "当前正在对齐其他歌曲，请稍后重试");
                }
                IOException lastStartError = null;
                for (String python : pythonCandidates) {
                    try {
                        return runProcess(python, assets, mediaFile, lrcText, boundedShift);
                    } catch (IOException startError) {
                        lastStartError = startError;
                    }
                }
                String detail = lastStartError == null ? "python3/python 不可用" : lastStartError.getMessage();
                return AlignResult.failure("python_unavailable", "未检测到可用的 Python 运行时：" + detail);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return AlignResult.failure("interrupted", "歌词对齐被中断");
            } finally {
                if (acquired) {
                    concurrencyGuard.release();
                }
            }
        }

        private AlignResult runProcess(String python,
                                       AssetPair assets,
                                       Path mediaFile,
                                       String lrcText,
                                       int maxShiftMs) throws IOException, InterruptedException {
            ProcessBuilder pb = new ProcessBuilder(
                    python,
                    assets.scriptPath().toAbsolutePath().toString(),
                    "--model", assets.modelPath().toAbsolutePath().toString(),
                    "--media", mediaFile.toAbsolutePath().toString(),
                    "--ffmpeg", ffmpegPath,
                    "--max-shift-ms", String.valueOf(maxShiftMs)
            );
            Process process = pb.start();
            try {
                CompletableFuture<String> stdoutFuture = CompletableFuture.supplyAsync(() -> readAll(process.getInputStream()), ioExecutor);
                CompletableFuture<String> stderrFuture = CompletableFuture.supplyAsync(() -> readAll(process.getErrorStream()), ioExecutor);
                try (Writer stdin = new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8)) {
                    stdin.write(lrcText);
                    stdin.flush();
                } catch (IOException ignored) {
                    // Process may exit early on invalid runtime; inspect exit code and streams below.
                }
                boolean finished = process.waitFor(ALIGN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                if (!finished) {
                    process.destroyForcibly();
                    process.waitFor(2, TimeUnit.SECONDS);
                    return AlignResult.failure("timeout", "音频 VAD 对齐超时（超过 " + ALIGN_TIMEOUT_SECONDS + " 秒）");
                }
                String stdout = stdoutFuture.getNow("");
                try {
                    stdout = stdoutFuture.get(3, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
                String stderr = "";
                try {
                    stderr = stderrFuture.get(2, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
                String jsonLine = lastNonBlankLine(stdout);
                if (jsonLine != null) {
                    try {
                        AlignResult parsed = MAPPER.readValue(jsonLine, AlignResult.class);
                        if (parsed != null) {
                            return parsed;
                        }
                    } catch (Exception parseEx) {
                        log.debug("解析 VAD 对齐输出失败：{}", parseEx.getMessage());
                    }
                }
                String errSummary = stderr == null ? "" : stderr.trim();
                if (errSummary.length() > 300) {
                    errSummary = errSummary.substring(0, 300);
                }
                return AlignResult.failure("worker_failed",
                        errSummary.isEmpty() ? "音频对齐进程异常退出（code=" + process.exitValue() + "）" : errSummary);
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            }
        }

        private AssetPair resolveAssets() {
            if (!configuredScriptPath.isBlank() && !configuredModelPath.isBlank()) {
                Path s = Path.of(configuredScriptPath);
                Path m = Path.of(configuredModelPath);
                if (Files.isReadable(s) && Files.isReadable(m)) {
                    return new AssetPair(s, m);
                }
            }
            List<Path> dirs = List.of(
                    Path.of("/app/audio"),
                    Path.of("audio"),
                    Path.of("backend", "audio")
            );
            for (Path dir : dirs) {
                Path script = dir.resolve("lyric_align_vad.py");
                Path model = dir.resolve("fsmn_vad_fp16.npz");
                if (Files.isReadable(script) && Files.isReadable(model)) {
                    return new AssetPair(script, model);
                }
            }
            return null;
        }

        private static String readAll(java.io.InputStream in) {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!sb.isEmpty()) {
                        sb.append('\n');
                    }
                    sb.append(line);
                }
            } catch (IOException ignored) {
            }
            return sb.toString();
        }

        private static String lastNonBlankLine(String text) {
            if (text == null || text.isBlank()) {
                return null;
            }
            String[] lines = text.split("\\r?\\n");
            for (int i = lines.length - 1; i >= 0; i--) {
                String t = lines[i].trim();
                if (!t.isEmpty()) {
                    return t;
                }
            }
            return null;
        }

        private record AssetPair(Path scriptPath, Path modelPath) {}
    }
}
