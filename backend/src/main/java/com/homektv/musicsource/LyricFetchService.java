package com.homektv.musicsource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homektv.common.ApiException;
import com.homektv.config.AppProperties;
import com.homektv.domain.Song;
import com.homektv.domain.SongFile;
import com.homektv.library.AssetWriter;
import com.homektv.library.CatalogRevisionService;
import com.homektv.library.LibraryModePolicy;
import com.homektv.library.LyricType;
import com.homektv.repo.SongFileRepository;
import com.homektv.repo.SongRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 单曲按需联网逐字歌词拉取与保存服务。
 * <p>严格遵守项目红线：</p>
 * <ul>
 *   <li>仅支持管理员对单曲按需触发，绝不提供或调度全库批量自动刮削（避免打扰 20 万硬字幕老曲库）；</li>
 *   <li>歌词文件只写入应用数据目录 {@code /data/lyrics/{xx}/{fingerprint}.lrc}，绝不触碰只读 NAS 源盘；</li>
 *   <li>复用 {@link MusicSourceHttp} + {@link ProviderCallGuard} 的 HTTPS 白名单、超时、限流与熔断机制。</li>
 * </ul>
 */
@Service
public class LyricFetchService {
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(8);

    private final SongRepository songRepo;
    private final AssetWriter assetWriter;
    private final MusicSourceHttp kugouSearchHttp;
    private final MusicSourceHttp kugouLyricHttp;
    private final MusicSourceHttp neteaseHttp;
    private final MusicSourceHttp qqHttp;
    private CatalogRevisionService catalogRevisionService;
    private SongFileRepository songFileRepo;
    private AppProperties appProperties;
    private LyricAudioAligner lyricAudioAligner;

    @Autowired
    public LyricFetchService(SongRepository songRepo,
                             AssetWriter assetWriter,
                             ObjectMapper mapper,
                             ProviderCallGuard guard) {
        this(songRepo,
                assetWriter,
                new MusicSourceHttp(mapper, MusicProvider.KUGOU, Set.of("songsearch.kugou.com"), guard),
                new MusicSourceHttp(mapper, MusicProvider.KUGOU, Set.of("lyrics.kugou.com"), guard),
                new MusicSourceHttp(mapper, MusicProvider.NETEASE, Set.of("music.163.com"), guard),
                new MusicSourceHttp(mapper, MusicProvider.QQ, Set.of("c.y.qq.com"), guard));
    }

    LyricFetchService(SongRepository songRepo,
                      AssetWriter assetWriter,
                      MusicSourceHttp kugouSearchHttp,
                      MusicSourceHttp kugouLyricHttp,
                      MusicSourceHttp neteaseHttp,
                      MusicSourceHttp qqHttp) {
        this.songRepo = songRepo;
        this.assetWriter = assetWriter;
        this.kugouSearchHttp = kugouSearchHttp;
        this.kugouLyricHttp = kugouLyricHttp;
        this.neteaseHttp = neteaseHttp;
        this.qqHttp = qqHttp;
    }

    @Autowired(required = false)
    public void setCatalogRevisionService(CatalogRevisionService catalogRevisionService) {
        this.catalogRevisionService = catalogRevisionService;
    }

    @Autowired(required = false)
    public void setSongFileRepo(SongFileRepository songFileRepo) {
        this.songFileRepo = songFileRepo;
    }

    @Autowired(required = false)
    public void setAppProperties(AppProperties appProperties) {
        this.appProperties = appProperties;
    }

    @Autowired(required = false)
    public void setLyricAudioAligner(LyricAudioAligner lyricAudioAligner) {
        this.lyricAudioAligner = lyricAudioAligner;
    }

    public LyricSearchResponse searchCandidates(long songId, String keyword, Set<MusicProvider> requestedProviders) {
        Song song = songRepo.findById(songId)
                .orElseThrow(() -> new ApiException("SONG_NOT_FOUND", "歌曲不存在"));
        String query = (keyword != null && !keyword.isBlank())
                ? keyword.trim()
                : buildDefaultKeyword(song);
        if (query.isBlank()) {
            throw new ApiException("LYRIC_KEYWORD_REQUIRED", "请提供歌曲名称或歌手关键词");
        }
        List<MusicProvider> providers = resolveProviders(requestedProviders);
        List<LyricCandidate> candidates = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        for (MusicProvider provider : providers) {
            try {
                switch (provider) {
                    case KUGOU -> candidates.addAll(fetchKugouCandidates(song, query));
                    case NETEASE -> candidates.addAll(fetchNeteaseCandidates(song, query));
                    case QQ -> candidates.addAll(fetchQqCandidates(song, query));
                    default -> {
                    }
                }
            } catch (RuntimeException ex) {
                errors.add(provider.name() + ": " + ex.getMessage());
            }
        }
        int targetDurationMs = Math.max(0, song.getDurationMs());
        candidates.sort(Comparator
                .comparingInt((LyricCandidate c) -> LyricType.WORD.equals(c.lyricType()) ? 0 : 1)
                .thenComparingInt(c -> targetDurationMs > 0 && c.durationMs() > 0
                        ? Math.abs(c.durationMs() - targetDurationMs) : Integer.MAX_VALUE / 2));
        return new LyricSearchResponse(songId, query, candidates, errors);
    }

    @Transactional
    public LyricApplyResult applyLyric(long songId, String rawText, String titleOverride, String artistOverride) {
        Song song = songRepo.findById(songId)
                .orElseThrow(() -> new ApiException("SONG_NOT_FOUND", "歌曲不存在"));
        if (rawText == null || rawText.isBlank()) {
            throw new ApiException("LYRIC_EMPTY", "歌词内容不能为空");
        }
        if (rawText.getBytes(StandardCharsets.UTF_8).length > LyricFormatConverter.MAX_LYRIC_BYTES) {
            throw new ApiException("LYRIC_TOO_LARGE", "歌词文件过大（上限 512KB）");
        }
        String title = (titleOverride != null && !titleOverride.isBlank()) ? titleOverride.trim() : song.getTitle();
        String artist = (artistOverride != null && !artistOverride.isBlank()) ? artistOverride.trim() : song.getArtist();
        String normalized = LyricFormatConverter.normalizeToLrc(rawText, title, artist);
        String detectedType = LyricType.detect(normalized);
        if (LyricType.NONE.equals(detectedType)) {
            throw new ApiException("LYRIC_NO_TIMESTAMPS", "未检测到有效时间轴（支持增强 LRC / 标准 LRC / SRT / KRC / YRC）");
        }
        String path = assetWriter.writeLyric(song.getFingerprint(), normalized);
        song.setLyricPath(path);
        song.setLyricType(detectedType);
        song.setLyricSource(Song.LYRIC_SOURCE_MANUAL);
        songRepo.save(song);
        if (catalogRevisionService != null) {
            catalogRevisionService.bumpIfChanged(true);
        }
        return new LyricApplyResult(
                song.getId(),
                detectedType,
                Song.LYRIC_SOURCE_MANUAL,
                LyricFormatConverter.countTimedLines(normalized),
                "/api/lyric/" + song.getId()
        );
    }

    @Transactional
    public LyricApplyResult clearLyric(long songId) {
        Song song = songRepo.findById(songId)
                .orElseThrow(() -> new ApiException("SONG_NOT_FOUND", "歌曲不存在"));
        song.setLyricPath(null);
        song.setLyricType(LyricType.NONE);
        song.setLyricSource(Song.LYRIC_SOURCE_NONE);
        songRepo.save(song);
        if (catalogRevisionService != null) {
            catalogRevisionService.bumpIfChanged(true);
        }
        return new LyricApplyResult(song.getId(), LyricType.NONE, Song.LYRIC_SOURCE_NONE, 0, null);
    }

    /**
     * 基于 0.86MB 纯 NumPy FSMN-VAD 将当前单曲歌词与只读媒体音频自动对齐。
     * <p>支持传入未保存的新歌词草稿，或直接对齐当前已缓存的歌曲歌词；仅当置信度达标（或显式 force=true）
     * 且 apply=true 时才会覆写 {@code /data/lyrics/} 缓存并立即生效，绝不修改只读 NAS 源盘。</p>
     */
    @Transactional
    public LyricAlignResult alignLyric(long songId,
                                       String lrcTextOverride,
                                       boolean apply,
                                       boolean force,
                                       Integer maxShiftMs) {
        if (lyricAudioAligner == null || songFileRepo == null || appProperties == null) {
            throw new ApiException("LYRIC_ALIGN_UNAVAILABLE", "歌词自动对齐服务未就绪");
        }
        Song song = songRepo.findById(songId)
                .orElseThrow(() -> new ApiException("SONG_NOT_FOUND", "歌曲不存在"));
        String rawLrc = resolveLyricSourceText(song, lrcTextOverride);
        if (rawLrc == null || rawLrc.isBlank()) {
            throw new ApiException("LYRIC_EMPTY", "当前歌曲暂无可对齐的歌词，请先联网检索或粘贴歌词");
        }
        if (rawLrc.getBytes(StandardCharsets.UTF_8).length > LyricFormatConverter.MAX_LYRIC_BYTES) {
            throw new ApiException("LYRIC_TOO_LARGE", "歌词文件过大（上限 512KB）");
        }
        String normalized = LyricFormatConverter.normalizeToLrc(rawLrc, song.getTitle(), song.getArtist());
        String detectedType = LyricType.detect(normalized);
        if (LyricType.NONE.equals(detectedType)) {
            throw new ApiException("LYRIC_NO_TIMESTAMPS", "未检测到有效时间轴，无法与音频对齐");
        }

        List<SongFile> files = songFileRepo.findBySongIdAndValidTrueOrderByPriorityDesc(songId);
        if (files.isEmpty()) {
            files = songFileRepo.findBySongIdOrderByPriorityDesc(songId);
        }
        SongFile primary = files.stream().findFirst()
                .orElseThrow(() -> new ApiException("FILE_NOT_FOUND", "歌曲暂无可用媒体文件"));
        Path mediaPath = LibraryModePolicy.requireReadablePathInsideActiveLibrary(
                appProperties, Path.of(primary.getFilePath()));

        int boundedMaxShift = maxShiftMs == null ? 15_000 : Math.max(1_000, Math.min(60_000, maxShiftMs));
        LyricAudioAligner.AlignResult align = lyricAudioAligner.align(mediaPath, normalized, boundedMaxShift);
        if (align == null || !align.ok()) {
            String msg = (align != null && align.message() != null && !align.message().isBlank())
                    ? align.message() : "音频对齐执行失败";
            throw new ApiException("LYRIC_ALIGN_FAILED", msg);
        }

        boolean shouldShift = align.confident() || force;
        String alignedLrc = shouldShift
                ? LyricFormatConverter.shiftTimestamps(normalized, align.offsetMs())
                : normalized;
        String warning = buildAlignWarning(align, shouldShift);
        boolean persisted = false;
        String lyricUrl = song.getLyricPath() != null ? "/api/lyric/" + song.getId() : null;
        String finalType = LyricType.detect(alignedLrc);

        if (apply && shouldShift) {
            String path = assetWriter.writeLyric(song.getFingerprint(), alignedLrc);
            song.setLyricPath(path);
            song.setLyricType(finalType);
            song.setLyricSource(Song.LYRIC_SOURCE_MANUAL);
            songRepo.save(song);
            if (catalogRevisionService != null) {
                catalogRevisionService.bumpIfChanged(true);
            }
            persisted = true;
            lyricUrl = "/api/lyric/" + song.getId();
        }

        return new LyricAlignResult(
                song.getId(),
                align.offsetMs(),
                align.confidence(),
                align.confident(),
                align.firstHalfOffsetMs(),
                align.secondHalfOffsetMs(),
                align.driftMs(),
                align.driftWarning(),
                align.elapsedMs(),
                persisted,
                warning,
                alignedLrc,
                finalType,
                LyricFormatConverter.countTimedLines(alignedLrc),
                lyricUrl
        );
    }

    private String resolveLyricSourceText(Song song, String override) {
        if (override != null && !override.isBlank()) {
            return override;
        }
        if (song.getLyricPath() == null || song.getLyricPath().isBlank()) {
            return "";
        }
        Path cached = assetWriter.readableCachePath(song.getLyricPath()).orElse(null);
        if (cached == null) {
            return "";
        }
        try {
            return Files.readString(cached, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new ApiException("LYRIC_READ_FAILED", "读取已缓存歌词失败：" + ex.getMessage());
        }
    }

    private static String buildAlignWarning(LyricAudioAligner.AlignResult align, boolean shifted) {
        if (!shifted) {
            return String.format("人声与歌词匹配度较低（相关系数 %.2f），未自动覆盖；建议确认歌曲版本或使用拍点/微调对齐",
                    align.confidence());
        }
        if (align.driftWarning()) {
            return String.format("检测到前后半首存在 %+dms 漂移（前半首 %+dms / 后半首 %+dms），该 MV 可能经过中段剪辑或变速，建议试听核对",
                    align.driftMs(), align.firstHalfOffsetMs(), align.secondHalfOffsetMs());
        }
        return null;
    }

    private List<LyricCandidate> fetchKugouCandidates(Song song, String query) {
        Map<String, String> searchParams = new LinkedHashMap<>();
        searchParams.put("keyword", query);
        searchParams.put("page", "1");
        searchParams.put("pagesize", "3");
        searchParams.put("platform", "WebFilter");
        JsonNode searchRoot = kugouSearchHttp.get(
                "https://songsearch.kugou.com/song_search_v2?" + MusicSourceHttp.query(searchParams),
                Map.of("User-Agent", USER_AGENT),
                DEFAULT_TIMEOUT);
        JsonNode lists = searchRoot.path("data").path("lists");
        if (!lists.isArray() || lists.isEmpty()) {
            return List.of();
        }
        JsonNode top = lists.get(0);
        String hash = top.path("FileHash").asText("");
        int durationMs = top.path("Duration").asInt(0) * 1000;
        String fileName = top.path("FileName").asText(query);
        String trackTitle = song.getTitle();
        String trackArtist = song.getArtist();
        if (fileName.contains(" - ")) {
            String[] pair = fileName.split(" - ", 2);
            trackArtist = pair[0].trim();
            trackTitle = pair[1].trim();
        }

        Map<String, String> lyricParams = new LinkedHashMap<>();
        lyricParams.put("ver", "1");
        lyricParams.put("man", "yes");
        lyricParams.put("client", "mobi");
        lyricParams.put("keyword", trackArtist + "-" + trackTitle);
        lyricParams.put("duration", String.valueOf(durationMs));
        lyricParams.put("hash", hash);
        JsonNode candRoot = kugouLyricHttp.get(
                "https://lyrics.kugou.com/search?" + MusicSourceHttp.query(lyricParams),
                Map.of("User-Agent", USER_AGENT),
                DEFAULT_TIMEOUT);
        JsonNode cands = candRoot.path("candidates");
        if (!cands.isArray() || cands.isEmpty()) {
            return List.of();
        }
        List<LyricCandidate> out = new ArrayList<>();
        int checked = 0;
        for (JsonNode cand : cands) {
            if (checked >= 2) {
                break;
            }
            String id = cand.path("id").asText("");
            String accessKey = cand.path("accesskey").asText("");
            if (id.isEmpty() || accessKey.isEmpty()) {
                continue;
            }
            checked++;
            Map<String, String> dlParams = new LinkedHashMap<>();
            dlParams.put("ver", "1");
            dlParams.put("client", "pc");
            dlParams.put("id", id);
            dlParams.put("accesskey", accessKey);
            dlParams.put("fmt", "krc");
            dlParams.put("charset", "utf8");
            JsonNode dl = kugouLyricHttp.get(
                    "https://lyrics.kugou.com/download?" + MusicSourceHttp.query(dlParams),
                    Map.of("User-Agent", USER_AGENT),
                    DEFAULT_TIMEOUT);
            String b64 = dl.path("content").asText("");
            if (b64.isBlank()) {
                continue;
            }
            String candTitle = cand.path("song").asText(trackTitle);
            String candArtist = cand.path("singer").asText(trackArtist);
            String enhanced = LyricFormatConverter.decodeKrcBase64ToEnhancedLrc(b64, candTitle, candArtist);
            String type = LyricType.detect(enhanced);
            if (LyricType.NONE.equals(type)) {
                continue;
            }
            out.add(new LyricCandidate(
                    MusicProvider.KUGOU.name(),
                    candTitle,
                    candArtist,
                    cand.path("duration").asInt(durationMs),
                    type,
                    LyricFormatConverter.countTimedLines(enhanced),
                    LyricFormatConverter.previewText(enhanced, 3),
                    enhanced
            ));
            if (LyricType.WORD.equals(type)) {
                break;
            }
        }
        return out;
    }

    private List<LyricCandidate> fetchNeteaseCandidates(Song song, String query) {
        Map<String, String> searchParams = new LinkedHashMap<>();
        searchParams.put("s", query);
        searchParams.put("type", "1");
        searchParams.put("limit", "3");
        JsonNode searchRoot = neteaseHttp.get(
                "https://music.163.com/api/search/get/web?" + MusicSourceHttp.query(searchParams),
                Map.of("User-Agent", USER_AGENT, "Referer", "https://music.163.com/"),
                DEFAULT_TIMEOUT);
        JsonNode songs = searchRoot.path("result").path("songs");
        if (!songs.isArray() || songs.isEmpty()) {
            return List.of();
        }
        JsonNode top = songs.get(0);
        long neteaseId = top.path("id").asLong(0);
        if (neteaseId <= 0) {
            return List.of();
        }
        String candTitle = top.path("name").asText(song.getTitle());
        String candArtist = top.path("artists").isArray() && !top.path("artists").isEmpty()
                ? top.path("artists").get(0).path("name").asText(song.getArtist())
                : song.getArtist();
        int durationMs = top.path("duration").asInt(0);

        JsonNode lyricRoot = neteaseHttp.get(
                "https://music.163.com/api/song/lyric?id=" + neteaseId + "&lv=1&yv=1",
                Map.of("User-Agent", USER_AGENT, "Referer", "https://music.163.com/"),
                DEFAULT_TIMEOUT);
        String yrc = lyricRoot.path("yrc").path("lyric").asText("");
        String lrc = lyricRoot.path("lrc").path("lyric").asText("");
        String converted = !yrc.isBlank()
                ? LyricFormatConverter.convertYrcToEnhancedLrc(yrc, candTitle, candArtist)
                : "";
        if (converted.isBlank() && !lrc.isBlank()) {
            converted = LyricFormatConverter.normalizeToLrc(lrc, candTitle, candArtist);
        }
        String type = LyricType.detect(converted);
        if (LyricType.NONE.equals(type)) {
            return List.of();
        }
        return List.of(new LyricCandidate(
                MusicProvider.NETEASE.name(),
                candTitle,
                candArtist,
                durationMs,
                type,
                LyricFormatConverter.countTimedLines(converted),
                LyricFormatConverter.previewText(converted, 3),
                converted
        ));
    }

    private List<LyricCandidate> fetchQqCandidates(Song song, String query) {
        Map<String, String> searchParams = new LinkedHashMap<>();
        searchParams.put("format", "json");
        searchParams.put("outCharset", "utf-8");
        searchParams.put("w", query);
        searchParams.put("p", "1");
        searchParams.put("n", "3");
        JsonNode searchRoot = qqHttp.get(
                "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?" + MusicSourceHttp.query(searchParams),
                Map.of("User-Agent", USER_AGENT, "Referer", "https://y.qq.com/"),
                DEFAULT_TIMEOUT);
        JsonNode list = searchRoot.path("data").path("song").path("list");
        if (!list.isArray() || list.isEmpty()) {
            return List.of();
        }
        JsonNode top = list.get(0);
        String mid = top.path("songmid").asText("");
        if (mid.isBlank()) {
            return List.of();
        }
        String candTitle = top.path("songname").asText(song.getTitle());
        String candArtist = top.path("singer").isArray() && !top.path("singer").isEmpty()
                ? top.path("singer").get(0).path("name").asText(song.getArtist())
                : song.getArtist();
        int durationMs = top.path("interval").asInt(0) * 1000;

        Map<String, String> lyricParams = new LinkedHashMap<>();
        lyricParams.put("songmid", mid);
        lyricParams.put("format", "json");
        lyricParams.put("nobase64", "0");
        JsonNode lyricRoot = qqHttp.get(
                "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?" + MusicSourceHttp.query(lyricParams),
                Map.of("User-Agent", USER_AGENT, "Referer", "https://y.qq.com/"),
                DEFAULT_TIMEOUT);
        String b64 = lyricRoot.path("lyric").asText("");
        if (b64.isBlank()) {
            return List.of();
        }
        String decoded = new String(Base64.getMimeDecoder().decode(b64.trim()), StandardCharsets.UTF_8);
        String normalized = LyricFormatConverter.normalizeToLrc(decoded, candTitle, candArtist);
        String type = LyricType.detect(normalized);
        if (LyricType.NONE.equals(type)) {
            return List.of();
        }
        return List.of(new LyricCandidate(
                MusicProvider.QQ.name(),
                candTitle,
                candArtist,
                durationMs,
                type,
                LyricFormatConverter.countTimedLines(normalized),
                LyricFormatConverter.previewText(normalized, 3),
                normalized
        ));
    }

    private static List<MusicProvider> resolveProviders(Set<MusicProvider> requested) {
        if (requested != null && !requested.isEmpty()) {
            List<MusicProvider> out = new ArrayList<>();
            for (MusicProvider p : List.of(MusicProvider.KUGOU, MusicProvider.NETEASE, MusicProvider.QQ)) {
                if (requested.contains(p)) {
                    out.add(p);
                }
            }
            if (!out.isEmpty()) {
                return out;
            }
        }
        return List.of(MusicProvider.KUGOU, MusicProvider.NETEASE, MusicProvider.QQ);
    }

    private static String buildDefaultKeyword(Song song) {
        String artist = song.getArtist() == null ? "" : song.getArtist().trim();
        String title = song.getTitle() == null ? "" : song.getTitle().trim();
        return (artist + " " + title).trim();
    }

    public record LyricCandidate(String provider, String title, String artist, int durationMs,
                                 String lyricType, int lineCount, String preview, String lrcText) {}

    public record LyricSearchResponse(long songId, String keyword, List<LyricCandidate> candidates,
                                      List<String> errors) {}

    public record LyricApplyResult(long songId, String lyricType, String lyricSource,
                                   int lineCount, String lyricUrl) {}

    public record LyricAlignResult(long songId,
                                   int offsetMs,
                                   double confidence,
                                   boolean confident,
                                   int firstHalfOffsetMs,
                                   int secondHalfOffsetMs,
                                   int driftMs,
                                   boolean driftWarning,
                                   int elapsedMs,
                                   boolean applied,
                                   String warning,
                                   String alignedLrc,
                                   String lyricType,
                                   int lineCount,
                                   String lyricUrl) {}
}
