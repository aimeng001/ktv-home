package com.homektv.web;

import com.homektv.domain.SongFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

class LiveTranscodeCommandBuilderTest {

    @TempDir Path temp;

    private final LiveTranscodeCommandBuilder builder = new LiveTranscodeCommandBuilder("ffmpeg-test");

    @Test
    void mapsEveryAudioTrackAndKeepsTheOutputOnStdoutWithExplicitStereo() {
        File source = temp.resolve("dual-track.mkv").toFile();
        SongFile song = new SongFile();
        song.setAudioTracks(3);

        List<String> command = builder.build(source, song, null);

        assertThat(command).containsSubsequence(
                "-map", "0:V:0?",
                "-map", "0:a:0",
                "-map", "0:a:1",
                "-map", "0:a:2",
                "-ac", "2",
                "-f", "mp4",
                "-movflags", "frag_keyframe+empty_moov+default_base_moof",
                "pipe:1");
        assertThat(command).doesNotContain("0:a?");
        assertThat(command.get(command.size() - 1)).isEqualTo("pipe:1");
    }

    @Test
    void usesOptionalAudioMappingForZeroOrOneTrack() {
        File source = temp.resolve("single-track.mkv").toFile();
        SongFile song = new SongFile();

        assertThat(builder.build(source, song, null)).contains("0:a?");

        song.setAudioTracks(0);
        assertThat(builder.build(source, song, null)).contains("0:a?");
    }

    @Test
    void addsPositiveSeekInUsLocaleAndOmitsNonPositiveOrMissingSeek() {
        File source = temp.resolve("seek.mkv").toFile();
        SongFile song = new SongFile();
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(Locale.GERMANY);
            List<String> seekCommand = builder.build(source, song, 12.3456);
            assertThat(seekCommand).containsSubsequence("-ss", "12.346", "-i", source.getAbsolutePath());
            assertThat(seekCommand).doesNotContain("-noaccurate_seek");

            // 正数 Seek 时即使外部请求 copyVideo=true，也必须自动禁用 -c:v copy 并移除 -noaccurate_seek，防止大 GOP 音画错位
            List<String> copySeekCommand = builder.build(source, song, 12.3456, 0, true);
            assertThat(copySeekCommand).containsSubsequence("-ss", "12.346", "-i", source.getAbsolutePath());
            assertThat(copySeekCommand).doesNotContain("-noaccurate_seek");
            assertThat(copySeekCommand).containsSubsequence("-c:v", "libx264");

            assertThat(builder.build(source, song, null)).doesNotContain("-ss");
            assertThat(builder.build(source, song, 0.0)).doesNotContain("-ss");
            assertThat(builder.build(source, song, -1.0)).doesNotContain("-ss");
        } finally {
            Locale.setDefault(original);
        }
    }

    @Test
    void selectsSingleAudioTrackWithAccurateVideoReencodeOnSeekAndCopyVideoAtZeroStart() {
        File source = temp.resolve("dual-track.mp4").toFile();
        SongFile song = new SongFile();
        song.setAudioTracks(2);

        List<String> seekCommand = builder.build(source, song, 18.5, 1, true);
        assertThat(seekCommand).containsSubsequence("-ss", "18.500", "-i", source.getAbsolutePath());
        assertThat(seekCommand).containsSubsequence("-map", "0:V:0?", "-map", "0:a:1");
        assertThat(seekCommand).containsSubsequence("-c:v", "libx264", "-c:a", "aac");
        assertThat(seekCommand).doesNotContain("-noaccurate_seek");
        assertThat(seekCommand).doesNotContain("0:a:0");

        List<String> zeroStartCopy = builder.build(source, song, 0.0, 1, true);
        assertThat(zeroStartCopy).containsSubsequence("-map", "0:V:0?", "-map", "0:a:1");
        assertThat(zeroStartCopy).containsSubsequence("-c:v", "copy", "-c:a", "aac");
        assertThat(zeroStartCopy).doesNotContain("libx264");

        List<String> transcodeCommand = builder.build(source, song, null, 0, false);
        assertThat(transcodeCommand).containsSubsequence("-map", "0:V:0?", "-map", "0:a:0");
        assertThat(transcodeCommand).containsSubsequence("-c:v", "libx264");
    }

    @Test
    void mergesDualAudioTracksIntoStereoWhenMergeTracksIsTrue() {
        File source = temp.resolve("dual-track.mkv").toFile();
        SongFile song = new SongFile();
        song.setAudioTracks(2);

        List<String> command = builder.build(source, song, null, null, false, true);

        assertThat(command).contains("-filter_complex");
        assertThat(command).anyMatch(arg -> arg.contains("[0:V:0]" + LiveTranscodeCommandBuilder.LIVE_SCALE_EVEN_FILTER + ",format=yuv420p[vout]")
                && arg.contains("aresample=async=1:first_pts=0")
                && arg.contains("join=inputs=2:channel_layout=stereo:map=0.0-FL|1.0-FR"));
        assertThat(command).containsSubsequence("-map", "[vout]", "-map", "[aout]");
        assertThat(command).doesNotContain("-map 0:a:0", "-map 0:a:1");

        List<String> copyVideoMerged = builder.build(source, song, null, null, true, true);
        assertThat(copyVideoMerged).containsSubsequence("-map", "0:V:0?", "-map", "[aout]");

        SongFile threeTrack = new SongFile();
        threeTrack.setAudioTracks(3);
        threeTrack.setOriginalTrackIndex(2);
        threeTrack.setAccompanimentTrackIndex(0);
        List<String> threeTrackCmd = builder.build(source, threeTrack, null, null, false, true);
        assertThat(threeTrackCmd).anyMatch(arg -> arg.contains("[0:a:2]") && arg.contains("[0:a:0]"));
    }

    @Test
    void fallsBackToDefaultMultiTrackMappingWhenMergeTracksIsFalseOrSingleTrack() {
        File source = temp.resolve("dual-track.mkv").toFile();
        SongFile song = new SongFile();
        song.setAudioTracks(2);

        List<String> command = builder.build(source, song, null, null, false, false);
        assertThat(command).doesNotContain("-filter_complex");
        assertThat(command).containsSubsequence("-map", "0:a:0", "-map", "0:a:1");

        SongFile single = new SongFile();
        single.setAudioTracks(1);
        List<String> singleCommand = builder.build(source, single, null, null, false, true);
        assertThat(singleCommand).doesNotContain("-filter_complex");
        assertThat(singleCommand).contains("0:a?");
    }

    @Test
    void copiesAudioWhenCopyAudioIsTrueAndNotMerging() {
        File source = temp.resolve("single-track-aac.mkv").toFile();
        SongFile song = new SongFile();
        song.setAudioTracks(1);

        List<String> command = builder.build(source, song, null, null, true, true, false);

        assertThat(command).containsSubsequence("-c:v", "copy", "-c:a", "copy");
        assertThat(command).containsSubsequence("-avoid_negative_ts", "make_zero");
        assertThat(command).doesNotContain("-ar", "-b:a", "192k");
    }

    @Test
    void stripsSubtitlesDataAndChaptersFromLiveFmp4AndNeverUsesNoaccurateSeek() {
        File source = temp.resolve("seek-keyframe.mkv").toFile();
        SongFile song = new SongFile();
        song.setAudioTracks(2);

        var vaapi = new com.homektv.library.TranscodeHardwareService.HardwareStatus(
                true, "Intel VAAPI", "/dev/dri/renderD128", List.of("h264"), "vaapi", null);
        List<String> seekVaapiCmd = builder.build(source, song, 15.0, null, true, false, true, vaapi);

        assertThat(seekVaapiCmd).containsSubsequence("-vaapi_device", "/dev/dri/renderD128", "-ss", "15.000", "-i", source.getAbsolutePath());
        assertThat(seekVaapiCmd).containsSubsequence("-c:v", "h264_vaapi", "-sn", "-dn", "-map_chapters", "-1", "-f", "mp4");
        assertThat(seekVaapiCmd).doesNotContain("-noaccurate_seek");
    }

    @Test
    void forcesAudioTranscodeWhenMergeTracksIsTrueEvenIfCopyAudioRequested() {
        File source = temp.resolve("dual-track-merge.mkv").toFile();
        SongFile song = new SongFile();
        song.setAudioTracks(2);

        List<String> command = builder.build(source, song, null, null, true, true, true);

        assertThat(command).contains("-filter_complex");
        assertThat(command).containsSubsequence("-c:v", "copy", "-c:a", "aac");
        assertThat(command).doesNotContain("-c:a copy");
    }

    @Test
    void forcesAudioTranscodeWhenSeekingEvenIfCopyAudioRequested() {
        File source = temp.resolve("single-track-aac.mkv").toFile();
        SongFile song = new SongFile();
        song.setFormat("matroska,webm");
        song.setAudioTracks(1);

        List<String> seekCommand = builder.build(source, song, 45.2, null, true, true, false);

        assertThat(seekCommand).containsSubsequence("-ss", "45.200", "-i", source.getAbsolutePath());
        assertThat(seekCommand).containsSubsequence("-c:v", "libx264", "-c:a", "aac", "-ar", "48000", "-ac", "2");
        assertThat(seekCommand).doesNotContain("copy");
        assertThat(seekCommand).doesNotContain("-noaccurate_seek");
    }

    @Test
    void usesTwoStageSeekForNonIndexedStreamContainersOnly() {
        SongFile tsSong = new SongFile();
        tsSong.setFormat("mpegts");
        tsSong.setAudioTracks(1);
        File tsFile = temp.resolve("karaoke.ts").toFile();

        List<String> farSeek = builder.build(tsFile, tsSong, 45.2, null, true, true, false);
        assertThat(farSeek).containsSubsequence(
                "-ss", "33.200", "-i", tsFile.getAbsolutePath(),
                "-map", "0:V:0?", "-map", "0:a?",
                "-ss", "12.000", "-c:v", "libx264", "-c:a", "aac");
        assertThat(farSeek).doesNotContain("copy");

        List<String> nearSeek = builder.build(tsFile, tsSong, 5.2, null, false, false, false);
        assertThat(nearSeek.indexOf("-ss")).isGreaterThan(nearSeek.indexOf("-i"));
        assertThat(nearSeek).containsSubsequence("-ss", "5.200", "-c:v", "libx264");

        // Extensionless file with format="mpeg-ts" and dual-track merge also uses two-stage seek after -map [aout]
        SongFile dualTs = new SongFile();
        dualTs.setFormat("mpeg-ts");
        dualTs.setAudioTracks(2);
        File binFile = temp.resolve("stream.bin").toFile();
        List<String> mergedSeek = builder.build(binFile, dualTs, 25.0, null, false, false, true);
        assertThat(mergedSeek).containsSubsequence(
                "-ss", "13.000", "-i", binFile.getAbsolutePath(),
                "-map", "[vout]", "-map", "[aout]",
                "-ss", "12.000", "-c:v", "libx264", "-c:a", "aac");

        // .mpg / .m2ts / .vob detected by filename extension
        SongFile unknownFormat = new SongFile();
        unknownFormat.setFormat("unknown");
        for (String ext : List.of("mpg", "m2ts", "vob", "dat")) {
            File f = temp.resolve("disc." + ext).toFile();
            List<String> cmd = builder.build(f, unknownFormat, 20.0);
            assertThat(cmd).containsSubsequence("-ss", "8.000", "-i", f.getAbsolutePath(), "-ss", "12.000");
        }

        // Indexed containers (mkv / mp4) keep single-stage input -ss only
        SongFile mkvSong = new SongFile();
        mkvSong.setFormat("matroska,webm");
        File mkvFile = temp.resolve("indexed.mkv").toFile();
        List<String> mkvSeek = builder.build(mkvFile, mkvSong, 45.2);
        assertThat(mkvSeek.stream().filter("-ss"::equals).count()).isEqualTo(1);
        assertThat(mkvSeek).containsSubsequence("-ss", "45.200", "-i", mkvFile.getAbsolutePath());
    }

    @Test
    void capsLiveSoftTranscodeThreadsAndAddsProbeLimitsBeforeInput() {
        File source = temp.resolve("legacy.rmvb").toFile();
        SongFile song = new SongFile();

        List<String> defaultCmd = builder.build(source, song, null, null, false, false, false);
        assertThat(defaultCmd).containsSubsequence(
                "-probesize", LiveTranscodeCommandBuilder.DEFAULT_PROBE_SIZE,
                "-analyzeduration", LiveTranscodeCommandBuilder.DEFAULT_ANALYZE_DURATION,
                "-i", source.getAbsolutePath());
        assertThat(defaultCmd).containsSubsequence("-c:v", "libx264", "-threads", "2");

        LiveTranscodeCommandBuilder clampedHigh = new LiveTranscodeCommandBuilder("ffmpeg-test", 16);
        assertThat(clampedHigh.build(source, song, null)).containsSubsequence("-c:v", "libx264", "-threads", "4");

        LiveTranscodeCommandBuilder clampedLow = new LiveTranscodeCommandBuilder("ffmpeg-test", 0);
        assertThat(clampedLow.build(source, song, null)).containsSubsequence("-c:v", "libx264", "-threads", "1");
        assertThat(defaultCmd).containsSubsequence("-vf", LiveTranscodeCommandBuilder.LIVE_SCALE_EVEN_FILTER);
        assertThat(defaultCmd).containsSubsequence("-preset", "superfast", "-profile:v", "main", "-bf", "0", "-g", "30",
                "-keyint_min", "30", "-sc_threshold", "0", "-crf", "23", "-maxrate", "4000k", "-bufsize", "8000k");
        assertThat(defaultCmd).containsSubsequence("-max_muxing_queue_size", "1024");
        assertThat(defaultCmd).doesNotContain("-tune", "zerolatency", "-frag_duration", "-flush_packets");
        assertThat(defaultCmd).containsSubsequence("-f", "mp4", "-movflags", "frag_keyframe+empty_moov+default_base_moof", "pipe:1");
    }

    @Test
    void buildsVaapiAndRkmppCommandsWithoutLibx264FlagsAndMergesVideoFilterIntoFilterComplex() {
        File source = temp.resolve("legacy-rv40.mkv").toFile();
        SongFile song = new SongFile();
        song.setAudioTracks(2);

        var vaapi = new com.homektv.library.TranscodeHardwareService.HardwareStatus(
                true, "Intel VAAPI", "/dev/dri/renderD128", List.of("h264"), "vaapi", null);
        List<String> vaapiMerged = builder.build(source, song, null, null, false, false, true, vaapi);
        assertThat(vaapiMerged).containsSubsequence("-vaapi_device", "/dev/dri/renderD128", "-i", source.getAbsolutePath());
        assertThat(vaapiMerged).anyMatch(arg -> arg.contains("[0:V:0]" + LiveTranscodeCommandBuilder.LIVE_SCALE_EVEN_FILTER + ",format=nv12,hwupload[vout]")
                && arg.contains("join=inputs=2:channel_layout=stereo:map=0.0-FL|1.0-FR"));
        assertThat(vaapiMerged).containsSubsequence("-map", "[vout]", "-map", "[aout]", "-c:v", "h264_vaapi",
                "-rc_mode", "CQP", "-qp", "24", "-g", "30", "-bf", "0");
        assertThat(vaapiMerged).containsSubsequence("-max_muxing_queue_size", "1024");
        assertThat(vaapiMerged).doesNotContain("-vf", "libx264", "-preset", "-tune", "-crf", "-threads", "-b:v");

        var rkmpp = new com.homektv.library.TranscodeHardwareService.HardwareStatus(
                true, "Rockchip RK MPP", "/dev/mpp_service", List.of("h264"), "rkmpp", null);
        List<String> rkmppCmd = builder.build(source, song, null, null, false, false, false, rkmpp);
        assertThat(rkmppCmd).containsSubsequence("-vf", LiveTranscodeCommandBuilder.LIVE_SCALE_EVEN_FILTER);
        assertThat(rkmppCmd).containsSubsequence("-pix_fmt", "nv12", "-c:v", "h264_rkmpp", "-g", "30", "-bf", "0");
        assertThat(rkmppCmd).doesNotContain("-vaapi_device", "libx264", "-preset", "-crf");
    }

    @Test
    void usesFullHardwareVaapiPipelineAndFastProbeForKnownCodecs() {
        var vaapi = new com.homektv.library.TranscodeHardwareService.HardwareStatus(
                true, "Intel VAAPI", "/dev/dri/renderD128", List.of("h264"), "vaapi", null);

        File hdSource = temp.resolve("hd-hevc.mkv").toFile();
        SongFile hdSong = new SongFile();
        hdSong.setFormat("matroska");
        hdSong.setVideoCodec("hevc");
        hdSong.setAudioCodec("aac");
        hdSong.setResolution("1920x1080");
        hdSong.setAudioTracks(2);

        List<String> hdCmd = builder.build(hdSource, hdSong, null, null, false, false, false, vaapi);
        assertThat(hdCmd).containsSubsequence(
                "-probesize", LiveTranscodeCommandBuilder.FAST_PROBE_SIZE,
                "-analyzeduration", LiveTranscodeCommandBuilder.FAST_ANALYZE_DURATION,
                "-hwaccel", "vaapi",
                "-hwaccel_device", "/dev/dri/renderD128",
                "-hwaccel_output_format", "vaapi");
        assertThat(hdCmd).doesNotContain("-vf", "hwupload");
        assertThat(hdCmd).containsSubsequence("-map", "0:a:0", "-map", "0:a:1", "-c:v", "h264_vaapi");

        File uhdSource = temp.resolve("uhd-h264.mp4").toFile();
        SongFile uhdSong = new SongFile();
        uhdSong.setFormat("mp4");
        uhdSong.setVideoCodec("h264");
        uhdSong.setAudioCodec("aac");
        uhdSong.setResolution("3840x2160");
        uhdSong.setAudioTracks(1);

        List<String> uhdCmd = builder.build(uhdSource, uhdSong, null, null, false, false, false, vaapi);
        assertThat(uhdCmd).containsSubsequence("-hwaccel", "vaapi", "-vf", "scale_vaapi=w=1920:h=1080:format=nv12");
        assertThat(uhdCmd).doesNotContain("hwupload");
    }
}
