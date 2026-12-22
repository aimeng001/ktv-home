package com.homektv.web;

import com.homektv.domain.SongFile;
import com.homektv.library.TranscodeHardwareService;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Builds the live pipe command while keeping HTTP admission and process ownership elsewhere. */
final class LiveTranscodeCommandBuilder {
    static final int DEFAULT_LIVE_TRANSCODE_THREADS = 2;
    static final int MAX_LIVE_TRANSCODE_THREADS = 4;
    static final String DEFAULT_PROBE_SIZE = "2097152";
    static final String DEFAULT_ANALYZE_DURATION = "1500000";
    static final String FAST_PROBE_SIZE = "524288";
    static final String FAST_ANALYZE_DURATION = "500000";
    private static final int MAX_OUTPUT_WIDTH = 1920;
    private static final int MAX_OUTPUT_HEIGHT = 1080;
    private static final double NON_INDEXED_PRE_SEEK_SECONDS = 12.0;
    private static final Set<String> NON_INDEXED_STREAM_FORMATS = Set.of(
            "ts", "mpegts", "mpeg-ts", "m2ts", "mts", "mpg", "mpeg", "vob", "dat"
    );
    private static final Set<String> VAAPI_DECODE_SAFE_CODECS = Set.of(
            "h264", "avc1", "h.264", "hevc", "h265", "h.265", "mpeg2video", "vp8", "vp9"
    );
    static final String LIVE_SCALE_EVEN_FILTER =
            "scale='min(1920,iw)':'min(1080,ih)':force_original_aspect_ratio=decrease:force_divisible_by=2";

    private final String ffmpegPath;
    private final int liveTranscodeThreads;

    LiveTranscodeCommandBuilder(String ffmpegPath) {
        this(ffmpegPath, DEFAULT_LIVE_TRANSCODE_THREADS);
    }

    LiveTranscodeCommandBuilder(String ffmpegPath, int liveTranscodeThreads) {
        this.ffmpegPath = ffmpegPath;
        this.liveTranscodeThreads = Math.max(1, Math.min(liveTranscodeThreads, MAX_LIVE_TRANSCODE_THREADS));
    }

    List<String> build(File source, SongFile songFile, Double startSeconds) {
        return build(source, songFile, startSeconds, null, false, false, false, null);
    }

    List<String> build(File source, SongFile songFile, Double startSeconds,
                       Integer audioTrack, boolean copyVideo) {
        return build(source, songFile, startSeconds, audioTrack, copyVideo, false, false, null);
    }

    List<String> build(File source, SongFile songFile, Double startSeconds,
                       Integer audioTrack, boolean copyVideo, boolean mergeTracks) {
        return build(source, songFile, startSeconds, audioTrack, copyVideo, false, mergeTracks, null);
    }

    List<String> build(File source, SongFile songFile, Double startSeconds,
                       Integer audioTrack, boolean copyVideo, boolean copyAudio, boolean mergeTracks) {
        return build(source, songFile, startSeconds, audioTrack, copyVideo, copyAudio, mergeTracks, null);
    }

    List<String> build(File source, SongFile songFile, Double startSeconds,
                       Integer audioTrack, boolean copyVideo, boolean copyAudio, boolean mergeTracks,
                       TranscodeHardwareService.HardwareStatus hardwareStatus) {
        boolean hasPositiveSeek = startSeconds != null && startSeconds > 0;
        boolean twoStageSeek = hasPositiveSeek && isNonIndexedStreamContainer(songFile, source);
        double inputSeekSeconds = 0.0;
        double outputSeekSeconds = 0.0;
        if (hasPositiveSeek) {
            if (twoStageSeek) {
                // TS/MPG/M2TS/VOB 等无索引流容器单段输入 -ss 可能越过前一 I 帧导致黑屏/定格数秒；
                // 改为粗跳预卷 + 解码后输出 -ss 精准裁剪。
                outputSeekSeconds = Math.min(startSeconds, NON_INDEXED_PRE_SEEK_SECONDS);
                inputSeekSeconds = Math.max(0.0, startSeconds - outputSeekSeconds);
            } else {
                inputSeekSeconds = startSeconds;
            }
        }
        // 非零偏移 Seek 时必须禁用 -c:v copy：大 GOP (例如 8.54s/10s) 下 -noaccurate_seek 会导致
        // 视频倒退到前一关键帧，而重编码音频被精确裁到目标时间，产生数秒音画撕裂或歌词偏移。
        boolean effectiveCopyVideo = copyVideo && !hasPositiveSeek;
        boolean useHardware = !effectiveCopyVideo
                && hardwareStatus != null
                && hardwareStatus.available()
                && hardwareStatus.supportedCodecs() != null
                && hardwareStatus.supportedCodecs().contains("h264");
        boolean useVaapi = useHardware && "vaapi".equals(hardwareStatus.acceleration());
        boolean useRkmpp = useHardware && "rkmpp".equals(hardwareStatus.acceleration());
        boolean hasVaapiDevice = useVaapi && hardwareStatus.device() != null && !hardwareStatus.device().isBlank();
        boolean fullVaapiPipeline = hasVaapiDevice && supportsVaapiFullPipeline(songFile);
        boolean hasKnownMetadata = songFile != null
                && isKnownField(songFile.getFormat())
                && isKnownField(songFile.getVideoCodec())
                && isKnownField(songFile.getAudioCodec());

        List<String> command = new ArrayList<>();
        command.add(ffmpegPath);
        command.add("-hide_banner");
        command.add("-loglevel");
        command.add("error");
        command.add("-probesize");
        command.add(hasKnownMetadata ? FAST_PROBE_SIZE : DEFAULT_PROBE_SIZE);
        command.add("-analyzeduration");
        command.add(hasKnownMetadata ? FAST_ANALYZE_DURATION : DEFAULT_ANALYZE_DURATION);
        if (fullVaapiPipeline) {
            command.add("-hwaccel");
            command.add("vaapi");
            command.add("-hwaccel_device");
            command.add(hardwareStatus.device());
            command.add("-hwaccel_output_format");
            command.add("vaapi");
        } else if (hasVaapiDevice) {
            command.add("-vaapi_device");
            command.add(hardwareStatus.device());
        }
        if (inputSeekSeconds > 0.001) {
            command.add("-ss");
            command.add(String.format(Locale.US, "%.3f", inputSeekSeconds));
        }
        command.add("-i");
        command.add(source.getAbsolutePath());

        boolean shouldMerge = mergeTracks && audioTrack == null && songFile.getAudioTracks() >= 2;
        String vaapiScaleFilter = fullVaapiPipeline ? resolveVaapiScaleFilter(songFile) : null;
        if (shouldMerge) {
            int trackCount = Math.max(2, songFile.getAudioTracks());
            int origIdx = songFile.getOriginalTrackIndex() != null
                    && songFile.getOriginalTrackIndex() >= 0
                    && songFile.getOriginalTrackIndex() < trackCount
                    ? songFile.getOriginalTrackIndex() : 0;
            int accIdx = songFile.getAccompanimentTrackIndex() != null
                    && songFile.getAccompanimentTrackIndex() >= 0
                    && songFile.getAccompanimentTrackIndex() < trackCount
                    ? songFile.getAccompanimentTrackIndex() : (origIdx == 0 ? 1 : 0);
            int leftSourceTrack = (origIdx >= 2 || accIdx >= 2) ? origIdx : 0;
            int rightSourceTrack = (origIdx >= 2 || accIdx >= 2) ? accIdx : 1;
            String audioFilter = "[0:a:" + leftSourceTrack + "]aresample=async=1:first_pts=0,aformat=sample_rates=48000:channel_layouts=mono[a0];"
                    + "[0:a:" + rightSourceTrack + "]aresample=async=1:first_pts=0,aformat=sample_rates=48000:channel_layouts=mono[a1];"
                    + "[a0][a1]join=inputs=2:channel_layout=stereo:map=0.0-FL|1.0-FR[aout]";
            command.add("-filter_complex");
            if (effectiveCopyVideo) {
                command.add(audioFilter);
                command.add("-map");
                command.add("0:V:0?");
            } else if (fullVaapiPipeline) {
                if (vaapiScaleFilter != null) {
                    command.add("[0:V:0]" + vaapiScaleFilter + "[vout];" + audioFilter);
                    command.add("-map");
                    command.add("[vout]");
                } else {
                    command.add(audioFilter);
                    command.add("-map");
                    command.add("0:V:0?");
                }
            } else if (useVaapi) {
                command.add("[0:V:0]" + LIVE_SCALE_EVEN_FILTER + ",format=nv12,hwupload[vout];" + audioFilter);
                command.add("-map");
                command.add("[vout]");
            } else if (useRkmpp) {
                command.add("[0:V:0]" + LIVE_SCALE_EVEN_FILTER + ",format=nv12[vout];" + audioFilter);
                command.add("-map");
                command.add("[vout]");
            } else {
                command.add("[0:V:0]" + LIVE_SCALE_EVEN_FILTER + ",format=yuv420p[vout];" + audioFilter);
                command.add("-map");
                command.add("[vout]");
            }
            command.add("-map");
            command.add("[aout]");
        } else {
            command.add("-map");
            command.add("0:V:0?");
            if (audioTrack != null && audioTrack >= 0) {
                command.add("-map");
                command.add("0:a:" + audioTrack);
            } else {
                int audioTracks = songFile.getAudioTracks();
                if (audioTracks > 1) {
                    for (int index = 0; index < audioTracks; index++) {
                        command.add("-map");
                        command.add("0:a:" + index);
                    }
                } else {
                    command.add("-map");
                    command.add("0:a?");
                }
            }
        }

        if (outputSeekSeconds > 0.001) {
            command.add("-ss");
            command.add(String.format(Locale.US, "%.3f", outputSeekSeconds));
        }

        if (effectiveCopyVideo) {
            command.add("-c:v");
            command.add("copy");
        } else if (useVaapi) {
            if (!shouldMerge) {
                if (fullVaapiPipeline) {
                    if (vaapiScaleFilter != null) {
                        command.add("-vf");
                        command.add(vaapiScaleFilter);
                    }
                } else {
                    command.add("-vf");
                    command.add(LIVE_SCALE_EVEN_FILTER + ",format=nv12,hwupload");
                }
            }
            command.add("-c:v");
            command.add("h264_vaapi");
            // Intel Jasper Lake (如 N5105) 在未加载 HuC 固件时 VBR 易失败，CQP 可稳定启用核显硬编。
            command.add("-rc_mode");
            command.add("CQP");
            command.add("-qp");
            command.add("24");
            command.add("-g");
            command.add("30");
            command.add("-bf");
            command.add("0");
        } else if (useRkmpp) {
            if (!shouldMerge) {
                command.add("-vf");
                command.add(LIVE_SCALE_EVEN_FILTER);
            }
            command.add("-pix_fmt");
            command.add("nv12");
            command.add("-c:v");
            command.add("h264_rkmpp");
            command.add("-g");
            command.add("30");
            command.add("-bf");
            command.add("0");
            command.add("-b:v");
            command.add("3000k");
            command.add("-maxrate");
            command.add("4500k");
            command.add("-bufsize");
            command.add("9000k");
        } else {
            if (!shouldMerge) {
                command.add("-vf");
                command.add(LIVE_SCALE_EVEN_FILTER);
            }
            command.add("-c:v");
            command.add("libx264");
            command.add("-threads");
            command.add(String.valueOf(liveTranscodeThreads));
            command.add("-preset");
            command.add("superfast");
            command.add("-profile:v");
            command.add("main");
            command.add("-bf");
            command.add("0");
            command.add("-g");
            command.add("30");
            command.add("-keyint_min");
            command.add("30");
            command.add("-sc_threshold");
            command.add("0");
            command.add("-crf");
            command.add("23");
            command.add("-maxrate");
            command.add("4000k");
            command.add("-bufsize");
            command.add("8000k");
            command.add("-pix_fmt");
            command.add("yuv420p");
        }

        // 非零偏移 Seek 时同样必须禁用 -c:a copy：否则视频从目标时间精确重编，音频却从前一关键帧拷贝，
        // -avoid_negative_ts make_zero 会将首帧视频拉伸冻结 (target - keyframe) 秒并导致声音提前数秒。
        boolean effectiveCopyAudio = copyAudio && !shouldMerge && !hasPositiveSeek;
        if (effectiveCopyAudio) {
            command.add("-c:a");
            command.add("copy");
        } else {
            command.add("-c:a");
            command.add("aac");
            command.add("-b:a");
            command.add("192k");
            command.add("-ar");
            command.add("48000");
            command.add("-ac");
            command.add("2");
        }

        command.add("-avoid_negative_ts");
        command.add("make_zero");
        command.add("-sn");
        command.add("-dn");
        command.add("-map_chapters");
        command.add("-1");
        command.add("-max_muxing_queue_size");
        command.add("1024");

        command.add("-f");
        command.add("mp4");
        command.add("-movflags");
        command.add("frag_keyframe+empty_moov+default_base_moof");
        command.add("pipe:1");
        return List.copyOf(command);
    }

    private static boolean isNonIndexedStreamContainer(SongFile songFile, File source) {
        if (songFile != null && songFile.getFormat() != null) {
            String[] tokens = songFile.getFormat().trim().toLowerCase(Locale.ROOT).split("[\\s,;/|]+");
            for (String token : tokens) {
                if (NON_INDEXED_STREAM_FORMATS.contains(token)
                        || token.startsWith("mpegts")
                        || token.startsWith("mpeg-ts")) {
                    return true;
                }
            }
        }
        if (source != null) {
            String name = source.getName();
            int dot = name.lastIndexOf('.');
            if (dot >= 0 && dot + 1 < name.length()) {
                String ext = name.substring(dot + 1).trim().toLowerCase(Locale.ROOT);
                return NON_INDEXED_STREAM_FORMATS.contains(ext);
            }
        }
        return false;
    }

    private static boolean isKnownField(String value) {
        if (value == null || value.isBlank()) return false;
        return !"unknown".equalsIgnoreCase(value.trim());
    }

    private static boolean supportsVaapiFullPipeline(SongFile songFile) {
        if (songFile == null || !isKnownField(songFile.getVideoCodec())) {
            return false;
        }
        String codec = songFile.getVideoCodec().trim().toLowerCase(Locale.ROOT);
        if (!VAAPI_DECODE_SAFE_CODECS.contains(codec)) {
            return false;
        }
        // Only engage zero-copy VAAPI decode+encode when dimensions are known so we can safely emit scale_vaapi if >1080p.
        return parseResolution(songFile.getResolution()) != null;
    }

    private static String resolveVaapiScaleFilter(SongFile songFile) {
        int[] dims = parseResolution(songFile.getResolution());
        if (dims == null) return null;
        int w = dims[0];
        int h = dims[1];
        if (w <= MAX_OUTPUT_WIDTH && h <= MAX_OUTPUT_HEIGHT) {
            // Native <=1080p feeds VAAPI hardware frames directly into h264_vaapi with zero scaling filter.
            return null;
        }
        double scale = Math.min((double) MAX_OUTPUT_WIDTH / w, (double) MAX_OUTPUT_HEIGHT / h);
        int targetW = Math.max(2, ((int) Math.floor(w * scale)) & ~1);
        int targetH = Math.max(2, ((int) Math.floor(h * scale)) & ~1);
        return "scale_vaapi=w=" + targetW + ":h=" + targetH + ":format=nv12";
    }

    private static int[] parseResolution(String resolution) {
        if (resolution == null || resolution.isBlank()) return null;
        String normalized = resolution.trim().toLowerCase(Locale.ROOT);
        int sep = normalized.indexOf('x');
        if (sep <= 0 || sep >= normalized.length() - 1) return null;
        try {
            int w = Integer.parseInt(normalized.substring(0, sep).trim());
            int h = Integer.parseInt(normalized.substring(sep + 1).trim());
            return (w > 0 && h > 0) ? new int[]{w, h} : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
