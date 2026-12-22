package com.homektv.web;
import com.homektv.common.ApiException;

import com.homektv.config.AppProperties;
import com.homektv.domain.SongFile;
import com.homektv.library.LibraryModePolicy;
import com.homektv.library.SongAvailabilityPolicy;
import com.homektv.playback.PlaybackCodecBackfillService;
import com.homektv.playback.PlaybackTransportPolicy;
import com.homektv.repo.SongFileRepository;
import com.homektv.resource.ResourceBudget;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import com.homektv.media.FFprobeService;
import com.homektv.library.TranscodeHardwareService;

/**
 * 媒体流（P1.17，详设§11.1）。
 * 支持 HTTP Range，使 MKV/MP4 等大文件秒开、可 seek；TV 端 ExoPlayer 流式拉取。
 * file_id = song_files.id。
 *
 * 用 StreamingResponseBody + RandomAccessFile 手动流字节，完全掌控
 * Content-Type / Content-Range / Content-Length，不受 ResourceRegion 转换器
 * 的 Content-Type 白名单限制（其默认仅接受 octet-stream，video/mp4 会被拒）。
 *
 * Media streaming controller (P1.17, detailed design §11.1).
 * Supports HTTP Range for instant playback and seeking of large files (MKV, MP4, etc.);
 * TV-side ExoPlayer pulls streams progressively.
 * file_id = song_files.id.

/**
 * 媒体流（P1.17，详设§11.1）。
 * 支持 HTTP Range，使 MKV/MP4 等大文件秒开、可 seek；TV 端 ExoPlayer 流式拉取。
 * file_id = song_files.id。
 *
 * 用 StreamingResponseBody + RandomAccessFile 手动流字节，完全掌控
 * Content-Type / Content-Range / Content-Length，不受 ResourceRegion 转换器
 * 的 Content-Type 白名单限制（其默认仅接受 octet-stream，video/mp4 会被拒）。
 *
 * Media streaming controller (P1.17, detailed design §11.1).
 * Supports HTTP Range for instant playback and seeking of large files (MKV, MP4, etc.);
 * TV-side ExoPlayer pulls streams progressively.
 * file_id = song_files.id.
 *
 * Uses StreamingResponseBody + RandomAccessFile to manually stream bytes, giving full
 * control over Content-Type / Content-Range / Content-Length headers, bypassing the
 * ResourceRegion converter's Content-Type whitelist limitation (which defaults to
 * octet-stream only and rejects video/mp4).
 */
@RestController
@RequestMapping("/api")
public class StreamController {

    private static final int BUF = 256 * 1024;
    private static final ThreadLocal<byte[]> STREAM_BUFFER = ThreadLocal.withInitial(() -> new byte[BUF]);
    private static final double MAX_TRANSCODE_START_SECONDS = 24 * 60 * 60;
    private static final int MAX_STREAM_FILE_CACHE_ENTRIES = 256;
    private static final long STREAM_FILE_CACHE_TTL_NANOS = 30_000_000_000L;

    private final SongFileRepository fileRepo;
    private final AppProperties props;
    private final SongAvailabilityPolicy availabilityPolicy;

    @FunctionalInterface
    public interface ProcessLauncher {
        Process start(ProcessBuilder builder) throws IOException;
    }

    private final LiveTranscodeCommandBuilder transcodeCommandBuilder;
    private final ProcessLauncher processLauncher;
    private final ResourceBudget resourceBudget;
    private final TranscodeHardwareService transcodeHardwareService;
    private final PlaybackCodecBackfillService codecBackfillService;
    private final boolean liveHardwareAccelerationEnabled;
    private record ActiveClientTranscode(LiveTranscodeSession session, MediaStreamLease lease) {
        void closePreempted() {
            session.close();
            lease.closeBeforeBodyIfReserved();
        }
    }

    private record ResolvedStreamEntry(
            SongFile songFile,
            Path safePath,
            long fileSize,
            long lastModifiedMillis,
            long expiresAtNanos
    ) {}

    private final Map<Long, ResolvedStreamEntry> resolvedStreamCache = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, ResolvedStreamEntry> eldest) {
                    return size() > MAX_STREAM_FILE_CACHE_ENTRIES;
                }
            });

    private final Map<String, ActiveClientTranscode> activeTranscodesByClient = new ConcurrentHashMap<>();

    public StreamController(SongFileRepository fileRepo) {
        this(fileRepo, new AppProperties(), new SongAvailabilityPolicy(fileRepo), "ffmpeg",
                ProcessBuilder::start, standaloneResourceBudget());
    }

    public StreamController(SongFileRepository fileRepo, AppProperties props) {
        this(fileRepo, props, new SongAvailabilityPolicy(fileRepo), "ffmpeg",
                ProcessBuilder::start, standaloneResourceBudget());
    }

    public StreamController(SongFileRepository fileRepo, AppProperties props,
                            SongAvailabilityPolicy availabilityPolicy) {
        this(fileRepo, props, availabilityPolicy, "ffmpeg", ProcessBuilder::start, standaloneResourceBudget());
    }

    public StreamController(SongFileRepository fileRepo, AppProperties props,
                            SongAvailabilityPolicy availabilityPolicy,
                            ProcessLauncher processLauncher) {
        this(fileRepo, props, availabilityPolicy, "ffmpeg", processLauncher, standaloneResourceBudget());
    }

    public StreamController(SongFileRepository fileRepo, AppProperties props,
                            SongAvailabilityPolicy availabilityPolicy,
                            String ffmpegPath,
                            ProcessLauncher processLauncher,
                            ResourceBudget resourceBudget) {
        this(fileRepo, props, availabilityPolicy, ffmpegPath, processLauncher, resourceBudget, null);
    }

    public StreamController(SongFileRepository fileRepo, AppProperties props,
                            SongAvailabilityPolicy availabilityPolicy,
                            String ffmpegPath,
                            ProcessLauncher processLauncher,
                            ResourceBudget resourceBudget,
                            FFprobeService ffprobeService) {
        this(fileRepo, props, availabilityPolicy, ffmpegPath,
                LiveTranscodeCommandBuilder.DEFAULT_LIVE_TRANSCODE_THREADS,
                processLauncher, resourceBudget, ffprobeService, null, null, false);
    }

    public StreamController(SongFileRepository fileRepo, AppProperties props,
                            SongAvailabilityPolicy availabilityPolicy,
                            String ffmpegPath,
                            int liveTranscodeThreads,
                            ProcessLauncher processLauncher,
                            ResourceBudget resourceBudget,
                            FFprobeService ffprobeService,
                            TranscodeHardwareService transcodeHardwareService,
                            boolean liveHardwareAccelerationEnabled) {
        this(fileRepo, props, availabilityPolicy, ffmpegPath, liveTranscodeThreads,
                processLauncher, resourceBudget, ffprobeService, transcodeHardwareService, null, liveHardwareAccelerationEnabled);
    }

    @Autowired
    public StreamController(SongFileRepository fileRepo, AppProperties props,
                            SongAvailabilityPolicy availabilityPolicy,
                            @Value("${app.transcode.ffmpeg-path:ffmpeg}") String ffmpegPath,
                            @Value("${app.transcode.live-threads:2}") int liveTranscodeThreads,
                            @Autowired(required = false) ProcessLauncher processLauncher,
                            ResourceBudget resourceBudget,
                            @Autowired(required = false) FFprobeService ffprobeService,
                            @Autowired(required = false) TranscodeHardwareService transcodeHardwareService,
                            @Autowired(required = false) PlaybackCodecBackfillService codecBackfillService,
                            @Value("${app.transcode.live-hardware-acceleration:true}") boolean liveHardwareAccelerationEnabled) {
        this.fileRepo = fileRepo;
        this.props = props;
        this.availabilityPolicy = availabilityPolicy;
        String executable = (ffmpegPath != null && !ffmpegPath.isBlank()) ? ffmpegPath : "ffmpeg";
        this.transcodeCommandBuilder = new LiveTranscodeCommandBuilder(executable, liveTranscodeThreads);
        this.processLauncher = processLauncher != null ? processLauncher : ProcessBuilder::start;
        this.resourceBudget = resourceBudget;
        this.transcodeHardwareService = transcodeHardwareService;
        this.codecBackfillService = codecBackfillService != null
                ? codecBackfillService
                : (ffprobeService != null
                        ? new PlaybackCodecBackfillService(fileRepo, props, ffprobeService, resourceBudget, null)
                        : null);
        this.liveHardwareAccelerationEnabled = liveHardwareAccelerationEnabled;
    }

    private static ResourceBudget standaloneResourceBudget() {
        return new ResourceBudget(4, 4, 4, () -> false);
    }

    public ResponseEntity<StreamingResponseBody> stream(Long fileId, String rangeHeader) {
        return streamInternal(fileId, rangeHeader, null, false, null, null);
    }

    /**
     * 流式输出媒体文件，支持 HTTP Range 请求以实现断点续传和 seek。
     *
     * Streams the media file identified by the given file ID, with HTTP Range support
     * for resumable downloads and seeking.
     *
     * @param fileId       歌曲文件 ID（song_files.id）
     *                     Song file ID (song_files.id)
     * @param rangeHeader  HTTP Range 请求头，可空；空时返回完整文件
     *                     HTTP Range request header; when empty, the full file is returned
     * @param startSeconds 可选的起始时间戳（秒），用于老格式管道流的快速定位 seek
     * @return ResponseEntity wrapped over a StreamingResponseBody
     */
    @GetMapping("/stream/{fileId}")
    public ResponseEntity<StreamingResponseBody> stream(
            @PathVariable Long fileId,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader,
            @org.springframework.web.bind.annotation.RequestParam(value = "start", required = false) Double startSeconds,
            @org.springframework.web.bind.annotation.RequestParam(value = "transcode", defaultValue = "false") boolean forceTranscode,
            @org.springframework.web.bind.annotation.RequestParam(value = "audioTrack", required = false) Integer audioTrack,
            @org.springframework.web.bind.annotation.RequestParam(value = "mergeTracks", defaultValue = "false") boolean mergeTracks,
            @org.springframework.web.bind.annotation.RequestParam(value = "softVideo", defaultValue = "false") boolean softVideo,
            @org.springframework.web.bind.annotation.RequestParam(value = "reencodeVideo", defaultValue = "false") boolean reencodeVideo,
            HttpServletRequest request) {
        return streamInternal(fileId, rangeHeader, startSeconds, forceTranscode, audioTrack, mergeTracks, softVideo, reencodeVideo, request);
    }

    public ResponseEntity<StreamingResponseBody> stream(
            Long fileId,
            String rangeHeader,
            Double startSeconds,
            boolean forceTranscode,
            Integer audioTrack,
            boolean mergeTracks,
            boolean softVideo,
            HttpServletRequest request) {
        return streamInternal(fileId, rangeHeader, startSeconds, forceTranscode, audioTrack, mergeTracks, softVideo, false, request);
    }

    public ResponseEntity<StreamingResponseBody> stream(
            Long fileId, String rangeHeader, Double startSeconds) {
        return streamInternal(fileId, rangeHeader, startSeconds, false, null, false, false, false, null);
    }

    ResponseEntity<StreamingResponseBody> streamInternal(
            Long fileId, String rangeHeader, Double startSeconds, boolean forceTranscode) {
        return streamInternal(fileId, rangeHeader, startSeconds, forceTranscode, null, false, false, false, null);
    }

    ResponseEntity<StreamingResponseBody> streamInternal(
            Long fileId, String rangeHeader, Double startSeconds, boolean forceTranscode,
            HttpServletRequest request) {
        return streamInternal(fileId, rangeHeader, startSeconds, forceTranscode, null, false, false, false, request);
    }

    ResponseEntity<StreamingResponseBody> streamInternal(
            Long fileId,
            String rangeHeader,
            Double startSeconds,
            boolean forceTranscode,
            Integer audioTrack,
            HttpServletRequest request) {
        return streamInternal(fileId, rangeHeader, startSeconds, forceTranscode, audioTrack, false, false, false, request);
    }

    ResponseEntity<StreamingResponseBody> streamInternal(
            Long fileId,
            String rangeHeader,
            Double startSeconds,
            boolean forceTranscode,
            Integer audioTrack,
            boolean mergeTracks,
            HttpServletRequest request) {
        return streamInternal(fileId, rangeHeader, startSeconds, forceTranscode, audioTrack, mergeTracks, false, false, request);
    }

    ResponseEntity<StreamingResponseBody> streamInternal(
            Long fileId,
            String rangeHeader,
            Double startSeconds,
            boolean forceTranscode,
            Integer audioTrack,
            boolean mergeTracks,
            boolean softVideo,
            HttpServletRequest request) {
        return streamInternal(fileId, rangeHeader, startSeconds, forceTranscode, audioTrack, mergeTracks, softVideo, false, request);
    }

    ResponseEntity<StreamingResponseBody> streamInternal(
            Long fileId,
            String rangeHeader,
            Double startSeconds,
            boolean forceTranscode,
            Integer audioTrack,
            boolean mergeTracks,
            boolean softVideo,
            boolean reencodeVideo,
            HttpServletRequest request) {

        boolean canUseMetadataCache = !forceTranscode && audioTrack == null && !mergeTracks && !softVideo && !reencodeVideo;
        SongFile sf = null;
        Path safePath = null;
        File file = null;
        long cachedFileSize = -1L;
        long cachedLastModified = -1L;
        if (canUseMetadataCache) {
            ResolvedStreamEntry cached = resolvedStreamCache.get(fileId);
            if (cached != null) {
                long now = System.nanoTime();
                BasicFileAttributes attrs = now < cached.expiresAtNanos()
                        ? readRegularFileAttributes(cached.safePath())
                        : null;
                if (attrs != null
                        && attrs.size() == cached.fileSize()
                        && attrs.lastModifiedTime().toMillis() == cached.lastModifiedMillis()) {
                    sf = cached.songFile();
                    safePath = cached.safePath();
                    file = cached.safePath().toFile();
                    cachedFileSize = cached.fileSize();
                    cachedLastModified = cached.lastModifiedMillis();
                } else {
                    resolvedStreamCache.remove(fileId, cached);
                }
            }
        }
        if (sf == null) {
            sf = fileRepo.findById(fileId).orElse(null);
            if (sf == null) {
                return ResponseEntity.notFound().build();
            }
            if (!availabilityPolicy.isReadyFile(sf)) {
                return ResponseEntity.notFound().build();
            }

            if (sf.getFilePath() == null || sf.getFilePath().isBlank()) {
                return ResponseEntity.notFound().build();
            }
            try {
                safePath = LibraryModePolicy.requireReadablePathInsideActiveLibrary(
                        props, Path.of(sf.getFilePath()));
            } catch (ApiException e) {
                return ResponseEntity.notFound().build();
            }
            BasicFileAttributes attrs = readRegularFileAttributes(safePath);
            if (attrs == null) {
                return ResponseEntity.notFound().build();
            }
            file = safePath.toFile();
            cachedFileSize = attrs.size();
            cachedLastModified = attrs.lastModifiedTime().toMillis();
            if (canUseMetadataCache) {
                resolvedStreamCache.put(fileId, new ResolvedStreamEntry(
                        sf, safePath, cachedFileSize, cachedLastModified,
                        System.nanoTime() + STREAM_FILE_CACHE_TTL_NANOS));
            }
        }

        boolean isHead = request != null && "HEAD".equalsIgnoreCase(request.getMethod());

        // 1. Explicit fallback, browser single-track selection, and legacy-video routing share pipe:1.
        if ((forceTranscode || audioTrack != null || reencodeVideo) && !PlaybackTransportPolicy.isVideo(sf)) {
            return ResponseEntity.badRequest().build();
        }
        if (audioTrack != null) {
            int trackLimit = Math.max(1, sf.getAudioTracks());
            if (audioTrack < 0 || audioTrack >= trackLimit) {
                return ResponseEntity.badRequest().build();
            }
        }
        boolean effectiveMerge = mergeTracks && sf.getAudioTracks() >= 2;
        if (PlaybackTransportPolicy.requiresLiveTranscode(sf, forceTranscode)
                || audioTrack != null || effectiveMerge || reencodeVideo) {
            if (startSeconds != null && (!Double.isFinite(startSeconds)
                    || startSeconds < 0 || startSeconds > MAX_TRANSCODE_START_SECONDS)) {
                return ResponseEntity.badRequest().build();
            }
            if (isHead) {
                return ResponseEntity.ok()
                        .contentType(MediaType.parseMediaType("video/mp4"))
                        .header(HttpHeaders.ACCEPT_RANGES, "none")
                        .header("X-Accel-Buffering", "no")
                        .header(HttpHeaders.CACHE_CONTROL, "no-cache, no-store, must-revalidate")
                        .build();
            }
            boolean copyVideo = shouldCopyVideo(sf, file, startSeconds, forceTranscode, effectiveMerge, audioTrack, softVideo, reencodeVideo);
            boolean copyAudio = shouldCopyAudio(sf, file, startSeconds, copyVideo, effectiveMerge, audioTrack);
            return serveOnTheFlyTranscodeStream(fileId, file, sf, startSeconds, audioTrack, copyVideo, copyAudio, effectiveMerge, softVideo, request);
        }

        // 2. 99% 普通格式快路径：继续走 RandomAccessFile HTTP Range 流
        return serveStaticRangeStream(file, sf, cachedFileSize, cachedLastModified, rangeHeader, request, isHead);
    }

    static boolean shouldCopyVideo(SongFile sf, boolean forceTranscode, boolean effectiveMerge, Integer audioTrack, boolean softVideo) {
        return shouldCopyVideo(sf, null, forceTranscode, effectiveMerge, audioTrack, softVideo, false);
    }

    static boolean shouldCopyVideo(SongFile sf, Double startSeconds, boolean forceTranscode,
                                   boolean effectiveMerge, Integer audioTrack, boolean softVideo, boolean reencodeVideo) {
        if (softVideo || reencodeVideo) return false;
        if (startSeconds != null && startSeconds > 0) return false;
        if (PlaybackTransportPolicy.requiresLiveTranscode(sf, false)) return false;
        if (sf != null && sf.getVideoCodec() != null && !sf.getVideoCodec().isBlank()) {
            String vc = sf.getVideoCodec().trim().toLowerCase(java.util.Locale.ROOT);
            if ("unknown".equals(vc)) return false;
            return vc.equals("h264") || vc.equals("avc1") || vc.equals("h.264");
        }
        return true;
    }

    boolean shouldCopyVideo(SongFile sf, File file, boolean forceTranscode, boolean effectiveMerge, Integer audioTrack, boolean softVideo) {
        return shouldCopyVideo(sf, file, null, forceTranscode, effectiveMerge, audioTrack, softVideo, false);
    }

    boolean shouldCopyVideo(SongFile sf, File file, Double startSeconds, boolean forceTranscode,
                            boolean effectiveMerge, Integer audioTrack, boolean softVideo, boolean reencodeVideo) {
        if (softVideo || reencodeVideo) return false;
        if (startSeconds != null && startSeconds > 0) return false;
        if (PlaybackTransportPolicy.requiresLiveTranscode(sf, false)) return false;
        if (sf != null && !PlaybackCodecBackfillService.isMissingCodec(sf.getVideoCodec())) {
            String vc = sf.getVideoCodec().trim().toLowerCase(java.util.Locale.ROOT);
            return vc.equals("h264") || vc.equals("avc1") || vc.equals("h.264");
        }
        if (sf != null && sf.getId() != null && file != null && codecBackfillService != null) {
            PlaybackCodecBackfillService.ProbedCodecs probed = codecBackfillService.probeAndCache(sf, file);
            if (probed != null && probed.videoCodec() != null) {
                String vc = probed.videoCodec().trim().toLowerCase(java.util.Locale.ROOT);
                return vc.equals("h264") || vc.equals("avc1") || vc.equals("h.264");
            }
            return false;
        }
        return shouldCopyVideo(sf, startSeconds, forceTranscode, effectiveMerge, audioTrack, softVideo, reencodeVideo);
    }

    boolean shouldCopyAudio(SongFile sf, File file, boolean copyVideo, boolean mergeTracks, Integer audioTrack) {
        return shouldCopyAudio(sf, file, null, copyVideo, mergeTracks, audioTrack);
    }

    boolean shouldCopyAudio(SongFile sf, File file, Double startSeconds, boolean copyVideo, boolean mergeTracks, Integer audioTrack) {
        if (startSeconds != null && startSeconds > 0) return false;
        if (mergeTracks) return false;
        if (audioTrack != null && audioTrack > 0) return false;
        if (sf.getAudioTracks() > 1) return false;

        String codec = sf.getAudioCodec();
        if (PlaybackCodecBackfillService.isMissingCodec(codec) && file != null && sf.getId() != null) {
            PlaybackCodecBackfillService.ProbedCodecs probed = codecBackfillService != null
                    ? codecBackfillService.probeAndCache(sf, file) : null;
            if (probed != null) {
                codec = probed.audioCodec();
            }
        }
        if (codec == null && file != null) {
            String name = file.getName().toLowerCase(java.util.Locale.ROOT);
            if (name.endsWith(".aac") || name.endsWith(".m4a")) {
                codec = "aac";
            }
        }
        if (codec != null) {
            String c = codec.trim().toLowerCase(java.util.Locale.ROOT);
            return c.equals("aac") || c.equals("mp4a") || c.equals("mp3");
        }
        return false;
    }

    private ResponseEntity<StreamingResponseBody> serveOnTheFlyTranscodeStream(
            Long fileId, File file, SongFile sf, Double startSeconds, Integer audioTrack,
            boolean copyVideo, boolean copyAudio, boolean mergeTracks, boolean softVideo, HttpServletRequest request) {
        String clientKey = resolveClientTranscodeKey(request);
        if (clientKey != null) {
            ActiveClientTranscode previous = activeTranscodesByClient.remove(clientKey);
            if (previous != null) {
                Thread.ofVirtual().name("preempt-transcode-close").start(previous::closePreempted);
            }
        }
        MediaStreamLease mediaStreamLease = reserveMediaStream(request);
        if (mediaStreamLease == null) return tooManyStreamsResponse();

        LiveTranscodeSession session;
        try {
            TranscodeHardwareService.HardwareStatus hwStatus = null;
            if (!copyVideo && !softVideo && liveHardwareAccelerationEnabled && transcodeHardwareService != null) {
                TranscodeHardwareService.HardwareStatus detected = transcodeHardwareService.detect();
                if (detected != null && detected.available()
                        && detected.supportedCodecs() != null
                        && detected.supportedCodecs().contains("h264")) {
                    hwStatus = detected;
                }
            }
            List<String> command = transcodeCommandBuilder.build(
                    file, sf, startSeconds, audioTrack, copyVideo, copyAudio, mergeTracks, hwStatus);
            List<String> fallbackCommand = hwStatus != null
                    ? transcodeCommandBuilder.build(file, sf, startSeconds, audioTrack, copyVideo, copyAudio, mergeTracks, null)
                    : null;
            session = LiveTranscodeSession.tryReserve(
                    resourceBudget, processLauncher, command, fallbackCommand, fileId, startSeconds).orElse(null);
        } catch (RuntimeException | Error error) {
            mediaStreamLease.closeBeforeBodyIfReserved();
            throw error;
        }
        // 在提交 HTTP 响应前占用名额；在响应体内拒绝会太晚，客户端已收到 200。
        if (session == null) {
            mediaStreamLease.closeBeforeBodyIfReserved();
            return tooManyStreamsResponse();
        }
        ActiveClientTranscode activeEntry = clientKey != null
                ? new ActiveClientTranscode(session, mediaStreamLease) : null;
        if (clientKey != null) {
            ActiveClientTranscode raced = activeTranscodesByClient.put(clientKey, activeEntry);
            if (raced != null && raced.session() != session) {
                Thread.ofVirtual().name("preempt-transcode-close").start(raced::closePreempted);
            }
        }
        Runnable cleanupActiveEntry = clientKey != null
                ? () -> activeTranscodesByClient.remove(clientKey, activeEntry)
                : null;
        if (request != null) {
            request.setAttribute(TranscodeAsyncLifecycleInterceptor.SESSION_ATTRIBUTE, session);
            if (cleanupActiveEntry != null) {
                request.setAttribute(TranscodeAsyncLifecycleInterceptor.CLEANUP_ATTRIBUTE, cleanupActiveEntry);
            }
        }
        try {
            StreamingResponseBody body = output -> {
                try {
                    session.streamTo(output);
                } finally {
                    if (cleanupActiveEntry != null) {
                        cleanupActiveEntry.run();
                    }
                }
            };
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("video/mp4"))
                    .header(HttpHeaders.ACCEPT_RANGES, "none")
                    .header("X-Accel-Buffering", "no")
                    .header(HttpHeaders.CACHE_CONTROL, "no-cache, no-store, must-revalidate")
                    .body(mediaStreamLease.wrap(body));
        } catch (RuntimeException | Error error) {
            if (cleanupActiveEntry != null) {
                cleanupActiveEntry.run();
            }
            session.close();
            mediaStreamLease.closeBeforeBodyIfReserved();
            throw error;
        }
    }

    private static BasicFileAttributes readRegularFileAttributes(Path path) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class);
            return attrs.isRegularFile() ? attrs : null;
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    private static String resolveClientTranscodeKey(HttpServletRequest request) {
        if (request == null) return null;
        String playbackSession = request.getHeader("X-Playback-Session");
        if (playbackSession != null && !playbackSession.isBlank()) {
            return "session:" + playbackSession.trim();
        }
        String sid = request.getParameter("sid");
        if (sid != null && !sid.isBlank()) {
            return "sid:" + sid.trim();
        }
        String remoteAddr = request.getRemoteAddr();
        if (remoteAddr == null || remoteAddr.isBlank()) {
            return null;
        }
        return "addr:" + remoteAddr.trim() + "|" + Objects.toString(request.getHeader(HttpHeaders.USER_AGENT), "");
    }

    private ResponseEntity<StreamingResponseBody> serveStaticRangeStream(
            File file, SongFile sf, long knownLength, long knownLastModified,
            String rangeHeader, HttpServletRequest request, boolean isHead) {
        long length = knownLength >= 0L ? knownLength : file.length();
        long lastModified = knownLastModified >= 0L ? knownLastModified : file.lastModified();
        String weakEtag = "W/\"" + sf.getId() + "-" + length + "-" + lastModified + "\"";
        MediaType contentType = mediaTypeFor(sf.getFormat(), file.getName());

        // 无 Range：整段返回，声明 Accept-Ranges 以便客户端后续 seek
        if (rangeHeader == null || rangeHeader.isBlank()) {
            ResponseEntity.BodyBuilder response = ResponseEntity.ok()
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .eTag(weakEtag)
                    .lastModified(lastModified)
                    .contentType(contentType)
                    .contentLength(length);
            if (isHead) {
                return response.build();
            }
            return streamWithMediaLease(response, writeRegion(sf.getId(), file, 0, length), request);
        }

        // 有 Range：解析首个区间，返回 206 Partial Content
        long start;
        long end;
        try {
            List<HttpRange> ranges = HttpRange.parseRanges(rangeHeader);
            HttpRange range = ranges.get(0);
            start = range.getRangeStart(length);
            end = range.getRangeEnd(length);
        } catch (IllegalArgumentException e) {
            return rangeNotSatisfiable(length);
        }
        // HttpRange rejects malformed/reversed ranges and returns nonnegative bounds.
        if (start >= length) {
            return rangeNotSatisfiable(length);
        }

        long count = end - start + 1;

        ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + length)
                .eTag(weakEtag)
                .lastModified(lastModified)
                .contentType(contentType)
                .contentLength(count);
        if (isHead) {
            return response.build();
        }
        return streamWithMediaLease(response, writeRegion(sf.getId(), file, start, count), request);
    }

    private ResponseEntity<StreamingResponseBody> streamWithMediaLease(
            ResponseEntity.BodyBuilder response,
            StreamingResponseBody body,
            HttpServletRequest request) {
        MediaStreamLease lease = reserveMediaStream(request);
        if (lease == null) return tooManyStreamsResponse();
        try {
            return response.body(lease.wrap(body));
        } catch (RuntimeException | Error error) {
            lease.closeBeforeBodyIfReserved();
            throw error;
        }
    }

    private MediaStreamLease reserveMediaStream(HttpServletRequest request) {
        ResourceBudget.Permit permit = resourceBudget
                .tryAcquireMediaStream(Duration.ofMillis(250))
                .orElse(null);
        if (permit == null) return null;
        MediaStreamLease lease = new MediaStreamLease(permit);
        try {
            lease.attachTo(request);
            return lease;
        } catch (RuntimeException | Error error) {
            lease.closeBeforeBodyIfReserved();
            throw error;
        }
    }

    private ResponseEntity<StreamingResponseBody> tooManyStreamsResponse() {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", "1")
                .build();
    }

    private ResponseEntity<StreamingResponseBody> rangeNotSatisfiable(long length) {
        return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                .header(HttpHeaders.CONTENT_RANGE, "bytes */" + length)
                .build();
    }

    /**
     * 从指定偏移量开始流式写入 count 字节到输出流。
     *
     * Streams count bytes starting from the given offset into the output stream.
     *
     * @param file   目标文件
     *               The target file
     * @param offset 起始偏移量（字节）
     *               Starting offset in bytes
     * @param count  要流出的字节数
     *               Number of bytes to stream
     * @return StreamingResponseBody 回调
     *         StreamingResponseBody callback
     */
    private StreamingResponseBody writeRegion(Long fileId, File file, long offset, long count) {
        return out -> {
            try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                raf.seek(offset);
                byte[] buf = STREAM_BUFFER.get();
                long remaining = count;
                while (remaining > 0) {
                    int toRead = (int) Math.min(buf.length, remaining);
                    int read = raf.read(buf, 0, toRead);
                    if (read == -1) break;
                    out.write(buf, 0, read);
                    remaining -= read;
                }
                out.flush();
            } catch (java.io.FileNotFoundException missing) {
                if (fileId != null) {
                    resolvedStreamCache.remove(fileId);
                }
                throw missing;
            }
        };
    }

    /**
     * 按容器格式或文件扩展名映射对应的 Content-Type，无法识别时回退到 octet-stream。
     *
     * Maps a container format or file extension to the corresponding Content-Type,
     * falling back to octet-stream when unrecognized.
     *
     * @param format 容器格式（如 matroska、mp4）
     *               Container format (e.g. matroska, mp4)
     * @param name   文件名（用于提取扩展名）
     *               File name (used to extract the extension)
     * @return 映射后的 MediaType
     *         The resolved MediaType
     */
    private MediaType mediaTypeFor(String format, String name) {
        String f = format == null ? "" : format.toLowerCase();
        String n = name.toLowerCase();
        if (f.contains("matroska") || n.endsWith(".mkv")) return MediaType.parseMediaType("video/x-matroska");
        if (f.contains("mp4") || n.endsWith(".mp4") || n.endsWith(".m4v")) return MediaType.parseMediaType("video/mp4");
        if (n.endsWith(".webm")) return MediaType.parseMediaType("video/webm");
        if (n.endsWith(".avi")) return MediaType.parseMediaType("video/x-msvideo");
        if (f.contains("mpeg") || n.endsWith(".mpg") || n.endsWith(".mpeg")) return MediaType.parseMediaType("video/mpeg");
        if (n.endsWith(".flac")) return MediaType.parseMediaType("audio/flac");
        if (n.endsWith(".mp3")) return MediaType.parseMediaType("audio/mpeg");
        if (n.endsWith(".m4a") || n.endsWith(".aac")) return MediaType.parseMediaType("audio/mp4");
        if (n.endsWith(".wav")) return MediaType.parseMediaType("audio/wav");
        if (n.endsWith(".ogg")) return MediaType.parseMediaType("audio/ogg");
        return MediaType.APPLICATION_OCTET_STREAM;
    }
}
