package com.homektv.web;
import com.homektv.common.ApiException;

import com.homektv.library.ArtistAvatarJobService;
import com.homektv.musicsource.MusicMetadataApplyService;
import com.homektv.musicsource.MusicProvider;
import com.homektv.musicsource.MusicSourceConfig;
import com.homektv.musicsource.MusicSourceConfigService;
import com.homektv.musicsource.MusicSourceSearchService;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentCaptor.forClass;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MusicSourceControllerTest {

    @Test
    void savesProviderConfigurationAndQueuesUnresolvedArtistProfiles() {
        Fixture fixture = fixture();
        when(fixture.config.getConfig()).thenReturn(new MusicSourceConfig(
                false, Set.of(), 20, 5, 6, 1, 1500, 0.95, 44));
        Map<String, Object> view = Map.of("enabled", true);
        when(fixture.config.configView()).thenReturn(view);

        Map<String, Object> result = fixture.controller.saveConfig(
                new MusicSourceController.ConfigRequest(true, List.of("qq", "QQ"), 15, 8, 10, 2, 1800, 0.85));

        assertThat(result).isSameAs(view);
        verify(fixture.config).save(new MusicSourceConfig(true, Set.of(MusicProvider.QQ), 15, 8, 10, 2, 1800, 0.85, 44));
        verify(fixture.avatarJobs).enqueueUnresolvedProfilesAsync();
    }

    @Test
    void savesDailyLimitSuppliedByTheSettingsJson() throws Exception {
        Fixture fixture = fixture();
        String json = """
                {"enabled":true,"providers":["QQ"],"resultLimit":20,"timeoutSeconds":5,
                 "searchCacheHours":6,"concurrencyLimit":1,"requestIntervalMs":1500,
                 "autoApplyThreshold":0.95,"dailyLimit":73}
                """;
        var request = new ObjectMapper()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .readValue(json, MusicSourceController.ConfigRequest.class);

        fixture.controller.saveConfig(request);

        var saved = forClass(MusicSourceConfig.class);
        verify(fixture.config).save(saved.capture());
        assertThat(saved.getValue().dailyLimit()).isEqualTo(73);
    }

    @Test
    void preservesConfiguredDailyLimitWhenLegacyJsonOmitsIt() throws Exception {
        Fixture fixture = fixture();
        when(fixture.config.getConfig()).thenReturn(new MusicSourceConfig(
                false, Set.of(), 20, 5, 6, 1, 1500, 0.95, 84));
        String json = """
                {"enabled":true,"providers":["QQ"],"resultLimit":20,"timeoutSeconds":5,
                 "searchCacheHours":6,"concurrencyLimit":1,"requestIntervalMs":1500,
                 "autoApplyThreshold":0.95}
                """;
        var request = new ObjectMapper()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .readValue(json, MusicSourceController.ConfigRequest.class);

        fixture.controller.saveConfig(request);

        var saved = forClass(MusicSourceConfig.class);
        verify(fixture.config).save(saved.capture());
        assertThat(saved.getValue().dailyLimit()).isEqualTo(84);
    }

    @Test
    void testEndpointAcceptsMissingBodyAndParsesRequestedProviders() {
        Fixture fixture = fixture();
        com.homektv.musicsource.ProviderRequestRateLimiter rateLimiter =
                mock(com.homektv.musicsource.ProviderRequestRateLimiter.class);
        fixture.controller.setRateLimiter(rateLimiter);
        when(fixture.config.states()).thenReturn(List.of(Map.of("provider", "QQ")));
        when(fixture.search.test(any())).thenReturn(List.of());

        assertThat(fixture.controller.test(null)).containsKeys("results", "providerStatus");
        assertThat(fixture.controller.test(new MusicSourceController.ProviderRequest(List.of("qq", "QQ"))))
                .containsEntry("results", List.of());

        verify(rateLimiter, times(2)).resetCooldowns();
        verify(fixture.search).test(Set.of());
        verify(fixture.search).test(Set.of(MusicProvider.QQ));
    }

    @Test
    void songMatchEndpointHandlesAbsentAndExplicitProviderLists() {
        Fixture fixture = fixture();
        when(fixture.search.matches(eq(7L), eq("晴天"), any(), eq(true))).thenReturn(List.of());
        when(fixture.search.matches(eq(8L), eq("夜曲"), any(), eq(false))).thenReturn(List.of());

        assertThat(fixture.controller.songMatches(7L, true, "晴天", null)).containsEntry("songId", 7L);
        fixture.controller.songMatches(8L, false, "夜曲", List.of("NETEASE", "qq"));

        verify(fixture.search).matches(7L, "晴天", Set.of(), true);
        verify(fixture.search).matches(8L, "夜曲", Set.of(MusicProvider.NETEASE, MusicProvider.QQ), false);
    }

    @Test
    void validatesExternalIdsAndForwardsApplyAndManualRequests() {
        Fixture fixture = fixture();
        var request = new MusicMetadataApplyService.ApplyRequest(Set.of("title"));

        assertThatThrownBy(() -> fixture.controller.apply(2L, "QQ", "bad/id", request))
                .isInstanceOfSatisfying(ApiException.class,
                        error -> assertThat(error.getCode()).isEqualTo("EXTERNAL_TRACK_ID_INVALID"));
        assertThatThrownBy(() -> fixture.controller.apply(2L, "QQ", null, request))
                .isInstanceOfSatisfying(ApiException.class,
                        error -> assertThat(error.getCode()).isEqualTo("EXTERNAL_TRACK_ID_INVALID"));
        fixture.controller.apply(2L, "qq", "track-1:alt", request);
        fixture.controller.applyManual(2L, request);
        fixture.controller.batchMatches(new MusicSourceController.BatchMatchRequest(List.of(2L, 3L)));

        verify(fixture.apply).apply(2L, MusicProvider.QQ, "track-1:alt", request);
        verify(fixture.apply).applyManual(2L, request);
        verify(fixture.search).batchMatches(List.of(2L, 3L));
        verifyNoInteractions(fixture.avatarJobs);
    }

    @Test
    void resetCooldownEndpointClearsCooldownsAndReturnsProviderStatus() {
        Fixture fixture = fixture();
        com.homektv.musicsource.ProviderRequestRateLimiter rateLimiter =
                mock(com.homektv.musicsource.ProviderRequestRateLimiter.class);
        fixture.controller.setRateLimiter(rateLimiter);
        when(fixture.config.states()).thenReturn(List.of(Map.of("provider", "KUGOU", "cooldownUntil", "")));

        Map<String, Object> result = fixture.controller.resetCooldown();

        verify(rateLimiter).resetCooldowns();
        verify(fixture.avatarJobs).wakeDeferredJobs();
        verify(fixture.avatarJobs).enqueueUnresolvedProfilesAsync();
        assertThat(result).containsEntry("success", true).containsKey("providerStatus");
    }

    @Test
    void alignSongLyricDelegatesToLyricFetchServiceAndRejectsWhenUnavailable() {
        Fixture fixture = fixture();
        assertThatThrownBy(() -> fixture.controller.alignSongLyric(42L, null))
                .isInstanceOfSatisfying(ApiException.class,
                        err -> assertThat(err.getCode()).isEqualTo("LYRIC_SERVICE_UNAVAILABLE"));

        com.homektv.musicsource.LyricFetchService lyricService = mock(com.homektv.musicsource.LyricFetchService.class);
        fixture.controller.setLyricFetchService(lyricService);
        var expected = new com.homektv.musicsource.LyricFetchService.LyricAlignResult(
                42L, -420, 0.63, true, -370, -420, -50, false, 1100, true, null, "[00:20.930]一", "word", 1, "/api/lyric/42");
        when(lyricService.alignLyric(42L, "[00:21.350]一", true, false, 15000)).thenReturn(expected);

        var actual = fixture.controller.alignSongLyric(
                42L, new MusicSourceController.LyricAlignRequest("[00:21.350]一", true, false, 15000));

        assertThat(actual).isEqualTo(expected);
        verify(lyricService).alignLyric(42L, "[00:21.350]一", true, false, 15000);
    }

    private static Fixture fixture() {
        MusicSourceConfigService config = mock(MusicSourceConfigService.class);
        MusicSourceSearchService search = mock(MusicSourceSearchService.class);
        MusicMetadataApplyService apply = mock(MusicMetadataApplyService.class);
        ArtistAvatarJobService avatarJobs = mock(ArtistAvatarJobService.class);
        return new Fixture(new MusicSourceController(config, search, apply, avatarJobs), config, search, apply, avatarJobs);
    }

    private record Fixture(MusicSourceController controller, MusicSourceConfigService config,
                           MusicSourceSearchService search, MusicMetadataApplyService apply,
                           ArtistAvatarJobService avatarJobs) { }
}
