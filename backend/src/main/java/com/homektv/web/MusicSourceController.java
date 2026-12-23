package com.homektv.web;
import com.homektv.common.ApiException;

import com.homektv.library.ArtistAvatarJobService;
import com.homektv.musicsource.ArtistAvatarFallbackChain;
import com.homektv.musicsource.AvatarFallbackProvider;
import com.homektv.musicsource.LyricFetchService;
import com.homektv.musicsource.MusicMetadataApplyService;
import com.homektv.musicsource.MusicProvider;
import com.homektv.musicsource.MusicSourceConfig;
import com.homektv.musicsource.MusicSourceConfigService;
import com.homektv.musicsource.MusicSourceSearchService;
import com.homektv.musicsource.ProviderRequestRateLimiter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/admin")
public class MusicSourceController {
    private final MusicSourceConfigService configService;
    private final MusicSourceSearchService searchService;
    private final MusicMetadataApplyService applyService;
    private final ArtistAvatarJobService avatarJobs;
    private ProviderRequestRateLimiter rateLimiter;
    private ArtistAvatarFallbackChain fallbackChain;
    private LyricFetchService lyricFetchService;

    public MusicSourceController(MusicSourceConfigService configService, MusicSourceSearchService searchService,
                                 MusicMetadataApplyService applyService, ArtistAvatarJobService avatarJobs) {
        this.configService = configService; this.searchService = searchService; this.applyService = applyService;
        this.avatarJobs = avatarJobs;
    }

    @Autowired(required = false)
    public void setRateLimiter(ProviderRequestRateLimiter rateLimiter) {
        this.rateLimiter = rateLimiter;
    }

    @Autowired(required = false)
    public void setFallbackChain(ArtistAvatarFallbackChain fallbackChain) {
        this.fallbackChain = fallbackChain;
    }

    @Autowired(required = false)
    public void setLyricFetchService(LyricFetchService lyricFetchService) {
        this.lyricFetchService = lyricFetchService;
    }

    @GetMapping("/music-sources/config")
    public Map<String, Object> config() { return configService.configView(); }

    @PutMapping("/music-sources/config")
    public Map<String, Object> saveConfig(@RequestBody ConfigRequest request) {
        Set<MusicProvider> providers = parseProviders(request.providers());
        MusicSourceConfig existing = configService.getConfig();
        int dailyLimit = request.dailyLimit() == null
                ? (existing != null ? existing.dailyLimit() : 3000)
                : request.dailyLimit();
        Set<AvatarFallbackProvider> fallbackProviders = request.fallbackProviders() == null
                ? (existing != null && existing.fallbackProviders() != null ? existing.fallbackProviders() : Set.of())
                : parseFallbackProviders(request.fallbackProviders());
        int fallbackDailyLimit = request.fallbackDailyLimit() == null
                ? (existing != null ? existing.fallbackDailyLimit() : MusicSourceConfig.DEFAULT_FALLBACK_DAILY_LIMIT)
                : request.fallbackDailyLimit();
        configService.save(new MusicSourceConfig(request.enabled(), providers, request.resultLimit(),
                request.timeoutSeconds(), request.searchCacheHours(), request.concurrencyLimit(),
                request.requestIntervalMs(), request.autoApplyThreshold(), dailyLimit,
                fallbackProviders, fallbackDailyLimit));
        avatarJobs.enqueueUnresolvedProfilesAsync();
        return configService.configView();
    }

    @PostMapping("/music-sources/test")
    public Map<String, Object> test(@RequestBody(required = false) ProviderRequest request) {
        Set<MusicProvider> providers = request == null ? Set.of() : parseProviders(request.providers());
        if (rateLimiter != null) {
            rateLimiter.resetCooldowns();
        }
        var results = searchService.test(providers);
        avatarJobs.wakeDeferredJobs();
        return Map.of("results", results, "providerStatus", configService.states());
    }

    @PostMapping("/music-sources/test-fallback")
    public Map<String, Object> testFallback(@RequestBody(required = false) ProviderRequest request) {
        Set<AvatarFallbackProvider> providers = request == null ? Set.of() : parseFallbackProviders(request.providers());
        return Map.of("results", searchService.testFallback(providers), "fallbackStatus", configService.fallbackStates());
    }

    @PostMapping("/music-sources/reset-cooldown")
    public Map<String, Object> resetCooldown() {
        if (rateLimiter != null) {
            rateLimiter.resetCooldowns();
        }
        if (fallbackChain != null) {
            fallbackChain.resetCircuitBreakers();
        }
        avatarJobs.wakeDeferredJobs();
        avatarJobs.enqueueUnresolvedProfilesAsync();
        return Map.of(
                "success", true,
                "providerStatus", configService.states(),
                "fallbackStatus", configService.fallbackStates());
    }

    @GetMapping("/songs/{songId}/external-matches")
    public Map<String, Object> songMatches(@PathVariable long songId,
                                           @RequestParam(defaultValue = "false") boolean refresh,
                                           @RequestParam(defaultValue = "") String keyword,
                                           @RequestParam(required = false) List<String> providers) {
        return Map.of("songId", songId, "matches",
                searchService.matches(songId, keyword, parseProviders(providers), refresh));
    }

    @PostMapping("/songs/external-matches/batch")
    public MusicSourceSearchService.BatchMatchResponse batchMatches(@RequestBody BatchMatchRequest request) {
        return searchService.batchMatches(request.songIds());
    }

    @PostMapping("/songs/{songId}/external-matches/{provider}/{externalId}/apply")
    public MusicMetadataApplyService.ApplyResult apply(@PathVariable long songId, @PathVariable String provider,
                                                        @PathVariable String externalId,
                                                        @RequestBody(required = false) MusicMetadataApplyService.ApplyRequest request) {
        validateExternalId(externalId);
        return applyService.apply(songId, MusicProvider.parse(provider), externalId, request);
    }

    @PostMapping("/songs/{songId}/metadata/manual")
    public MusicMetadataApplyService.ApplyResult applyManual(@PathVariable long songId,
                                                              @RequestBody MusicMetadataApplyService.ApplyRequest request) {
        return applyService.applyManual(songId, request);
    }

    @GetMapping("/songs/{songId}/lyrics/candidates")
    public LyricFetchService.LyricSearchResponse songLyricCandidates(
            @PathVariable long songId,
            @RequestParam(defaultValue = "") String keyword,
            @RequestParam(required = false) List<String> providers) {
        if (lyricFetchService == null) {
            throw new ApiException("LYRIC_SERVICE_UNAVAILABLE", "歌词检索服务未启用");
        }
        return lyricFetchService.searchCandidates(songId, keyword, parseProviders(providers));
    }

    @PostMapping("/songs/{songId}/lyrics/apply")
    public LyricFetchService.LyricApplyResult applySongLyric(@PathVariable long songId,
                                                             @RequestBody LyricApplyRequest request) {
        if (lyricFetchService == null) {
            throw new ApiException("LYRIC_SERVICE_UNAVAILABLE", "歌词服务未启用");
        }
        return lyricFetchService.applyLyric(songId, request.lrcText(), request.title(), request.artist());
    }

    @DeleteMapping("/songs/{songId}/lyrics")
    public LyricFetchService.LyricApplyResult clearSongLyric(@PathVariable long songId) {
        if (lyricFetchService == null) {
            throw new ApiException("LYRIC_SERVICE_UNAVAILABLE", "歌词服务未启用");
        }
        return lyricFetchService.clearLyric(songId);
    }

    @PostMapping("/songs/{songId}/lyrics/align")
    public LyricFetchService.LyricAlignResult alignSongLyric(
            @PathVariable long songId,
            @RequestBody(required = false) LyricAlignRequest request) {
        if (lyricFetchService == null) {
            throw new ApiException("LYRIC_SERVICE_UNAVAILABLE", "歌词服务未启用");
        }
        String lrcText = request == null ? null : request.lrcText();
        boolean apply = request != null && Boolean.TRUE.equals(request.apply());
        boolean force = request != null && Boolean.TRUE.equals(request.force());
        Integer maxShiftMs = request == null ? null : request.maxShiftMs();
        return lyricFetchService.alignLyric(songId, lrcText, apply, force, maxShiftMs);
    }

    private static Set<MusicProvider> parseProviders(List<String> values) {
        Set<MusicProvider> result = new LinkedHashSet<>();
        if (values != null) values.forEach(value -> result.add(MusicProvider.parse(value)));
        return result;
    }

    private static Set<AvatarFallbackProvider> parseFallbackProviders(List<String> values) {
        Set<AvatarFallbackProvider> result = new LinkedHashSet<>();
        if (values != null) values.forEach(value -> result.add(AvatarFallbackProvider.parse(value)));
        return result;
    }

    private static void validateExternalId(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_.:-]{1,160}"))
            throw new ApiException("EXTERNAL_TRACK_ID_INVALID", "外部歌曲 ID 无效");
    }

    public record ConfigRequest(boolean enabled, List<String> providers, int resultLimit,
                                int timeoutSeconds, int searchCacheHours, int concurrencyLimit,
                                int requestIntervalMs, double autoApplyThreshold, Integer dailyLimit,
                                List<String> fallbackProviders, Integer fallbackDailyLimit) {
        public ConfigRequest(boolean enabled, List<String> providers, int resultLimit,
                             int timeoutSeconds, int searchCacheHours, int concurrencyLimit,
                             int requestIntervalMs, double autoApplyThreshold) {
            this(enabled, providers, resultLimit, timeoutSeconds, searchCacheHours, concurrencyLimit,
                    requestIntervalMs, autoApplyThreshold, null, null, null);
        }

        public ConfigRequest(boolean enabled, List<String> providers, int resultLimit,
                             int timeoutSeconds, int searchCacheHours, int concurrencyLimit,
                             int requestIntervalMs, double autoApplyThreshold, Integer dailyLimit) {
            this(enabled, providers, resultLimit, timeoutSeconds, searchCacheHours, concurrencyLimit,
                    requestIntervalMs, autoApplyThreshold, dailyLimit, null, null);
        }
    }
    public record ProviderRequest(List<String> providers) {}
    public record BatchMatchRequest(List<Long> songIds) {}
    public record LyricApplyRequest(String lrcText, String title, String artist) {}
    public record LyricAlignRequest(String lrcText, Boolean apply, Boolean force, Integer maxShiftMs) {}
}
