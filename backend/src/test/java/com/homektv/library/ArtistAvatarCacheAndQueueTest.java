package com.homektv.library;

import com.homektv.config.AppProperties;
import com.homektv.musicsource.ArtistAvatarFaceDetector;
import com.homektv.musicsource.ArtistMetadataProvider;
import com.homektv.musicsource.CoverImageNormalizer;
import com.homektv.musicsource.ExternalCoverService;
import com.homektv.musicsource.MusicProvider;
import com.homektv.musicsource.MusicSourceConfig;
import com.homektv.musicsource.MusicSourceConfigService;
import com.homektv.web.ArtistAvatarController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.ServletWebRequest;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ArtistAvatarCacheAndQueueTest {

    @TempDir
    Path tempDir;

    private static AssetWriter newWriter(Path dataDir, AppProperties props) throws Exception {
        Files.createDirectories(dataDir);
        props.setDataPath(dataDir.toString());
        return new AssetWriter(props);
    }

    @Test
    void assetWriterUsesFourGbDefaultAndAllowsUnlimitedOverride() throws Exception {
        AppProperties defaultProps = new AppProperties();
        assertThat(defaultProps.getArtistAvatar().getCoverCacheMaxMb()).isEqualTo(4_096L);
        AssetWriter defaultWriter = newWriter(tempDir.resolve("def"), defaultProps);
        assertThat(defaultWriter.artistCoverCacheLimitBytes()).isEqualTo(4L * 1024L * 1024L * 1024L);
        assertThat(defaultWriter.artistCoverCacheSummary().limitBytes()).isEqualTo(4L * 1024L * 1024L * 1024L);
        assertThat(defaultWriter.artistCoverCacheSummary().full()).isFalse();

        AppProperties unlimitedProps = new AppProperties();
        unlimitedProps.getArtistAvatar().setCoverCacheMaxMb(0L);
        AssetWriter unlimitedWriter = newWriter(tempDir.resolve("unlim"), unlimitedProps);
        assertThat(unlimitedWriter.artistCoverCacheLimitBytes()).isEqualTo(0L);
        assertThat(unlimitedWriter.hasArtistCoverCapacity(10_000_000L)).isTrue();
        String rel = unlimitedWriter.writeArtistCover("jay", new byte[]{1, 2, 3, 4}, "jpg");
        assertThat(rel).isNotBlank();
        assertThat(unlimitedWriter.artistCoverCacheSummary().usedBytes()).isEqualTo(4L);
        assertThat(unlimitedWriter.artistCoverCacheSummary().full()).isFalse();
    }

    @Test
    void assetWriterReplacingNetDeltaFitsNearCacheCap() throws Exception {
        AppProperties props = new AppProperties();
        props.getArtistAvatar().setCoverCacheMaxMb(2L); // 2 MB cap
        AssetWriter writer = newWriter(tempDir.resolve("cap"), props);

        byte[] big = new byte[1_500_000];
        String oldRel = writer.writeArtistCover("jay", big, "jpg");
        assertThat(writer.hasArtistCoverCapacity(1_048_576L)).isFalse();

        byte[] smaller = new byte[200_000];
        String newRel = writer.writeArtistCoverReplacing("jay:recrop1", smaller, "jpg", oldRel);
        assertThat(writer.readableCachePath(newRel)).isPresent();
        assertThat(writer.artistCoverCacheSummary().usedBytes()).isEqualTo(big.length + smaller.length);

        writer.deleteReadableCache(oldRel);
        assertThat(writer.artistCoverCacheSummary().usedBytes()).isEqualTo(smaller.length);
        assertThat(writer.artistCoverCacheSummary().full()).isFalse();
    }

    @Test
    void workerCircuitBreaksBeforeClaimAndBeforeExternalSearchWhenCacheFull() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        MusicSourceConfigService config = mock(MusicSourceConfigService.class);
        ExternalCoverService covers = mock(ExternalCoverService.class);
        AssetWriter fullAssets = mock(AssetWriter.class);
        ArtistMetadataProvider provider = mock(ArtistMetadataProvider.class);

        when(provider.provider()).thenReturn(MusicProvider.QQ);
        when(fullAssets.hasArtistCoverCapacity(anyLong())).thenReturn(false);
        when(config.getConfig()).thenReturn(new MusicSourceConfig(
                true, Set.of(MusicProvider.QQ), 20, 5, 6, 1, 1500, 0.95));

        ArtistAvatarWorker fullBeforeClaim = new ArtistAvatarWorker(
                jdbc, profiles, config, covers, fullAssets, List.of(provider), Runnable::run);
        fullBeforeClaim.process();

        verify(jdbc, never()).query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class));
        verify(provider, never()).search(anyString(), anyInt(), any());

        // Case 2: becomes full right after claim -> defers WITHOUT calling provider.search
        AssetWriter becomesFull = mock(AssetWriter.class);
        when(becomesFull.hasArtistCoverCapacity(anyLong())).thenReturn(true, false);

        ResultSet row = mock(ResultSet.class);
        when(row.getLong("id")).thenReturn(11L);
        when(row.getString("artist_key")).thenReturn("jay");
        when(row.getString("provider")).thenReturn("AUTO");
        when(row.getInt("attempts")).thenReturn(0);
        when(row.getString("claim_token")).thenReturn("lease-1");
        when(profiles.find("jay")).thenReturn(Optional.of(
                new ArtistProfileService.Profile("jay", "周杰伦", "PERSON", null, null, null, "PENDING")));
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        AtomicInteger claims = new AtomicInteger();
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class)))
                .thenAnswer(inv -> {
                    if (claims.getAndIncrement() > 0) return List.of();
                    @SuppressWarnings("unchecked")
                    RowMapper<Object> mapper = inv.getArgument(1);
                    return List.of(mapper.mapRow(row, 0));
                });

        ArtistAvatarWorker fullAfterClaim = new ArtistAvatarWorker(
                jdbc, profiles, config, covers, becomesFull, List.of(provider), Runnable::run);
        fullAfterClaim.process();

        verify(provider, never()).search(anyString(), anyInt(), any());
        ArgumentCaptor<Object[]> updateArgs = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(anyString(), updateArgs.capture());
        assertThat(updateArgs.getValue()).anySatisfy(arg ->
                assertThat(String.valueOf(arg)).contains("KTV_ARTIST_COVER_CACHE_MAX_MB"));
    }

    @Test
    void normalizerAvatarProduces384SquareWhileGeneralNormalizeStays2048() throws Exception {
        byte[] tall = encodePng(600, 900);
        CoverImageNormalizer normalizer = new CoverImageNormalizer(bytes ->
                new ArtistAvatarFaceDetector.DetectionResult(
                        true, 600, 900,
                        List.of(new ArtistAvatarFaceDetector.FaceBox(180, 120, 220, 280, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0.95)),
                        null));

        byte[] avatarOut = normalizer.normalizeAvatar(tall);
        BufferedImage avatarImg = ImageIO.read(new ByteArrayInputStream(avatarOut));
        assertThat(avatarImg.getWidth()).isEqualTo(384);
        assertThat(avatarImg.getHeight()).isEqualTo(384);

        byte[] coverOut = normalizer.normalize(tall);
        BufferedImage coverImg = ImageIO.read(new ByteArrayInputStream(coverOut));
        assertThat(coverImg.getWidth()).isEqualTo(600);
        assertThat(coverImg.getHeight()).isEqualTo(900);
    }

    @Test
    void avatarControllerReturnsEtagNoCacheAnd304WhenNotModified() throws Exception {
        AppProperties props = new AppProperties();
        AssetWriter writer = newWriter(tempDir.resolve("ctrl"), props);
        byte[] imgBytes = encodePng(128, 128);
        String rel = writer.writeArtistCover("jay", imgBytes, "jpg");

        ArtistProfileService profiles = mock(ArtistProfileService.class);
        when(profiles.find("jay")).thenReturn(Optional.of(
                new ArtistProfileService.Profile("jay", "周杰伦", "PERSON", rel, "LOCAL", null, "READY")));

        ArtistAvatarController controller = new ArtistAvatarController(profiles, writer);
        MockHttpServletRequest req1 = new MockHttpServletRequest("GET", "/api/artists/avatar");
        ResponseEntity<Resource> first = controller.avatar("jay", new ServletWebRequest(req1, new MockHttpServletResponse()));
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getHeaders().getCacheControl()).contains("no-cache").contains("public");
        String etag = first.getHeaders().getETag();
        assertThat(etag).isNotBlank();

        MockHttpServletRequest req2 = new MockHttpServletRequest("GET", "/api/artists/avatar");
        req2.addHeader("If-None-Match", etag);
        ResponseEntity<Resource> second = controller.avatar("jay", new ServletWebRequest(req2, new MockHttpServletResponse()));
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.NOT_MODIFIED);
        assertThat(second.getHeaders().getETag()).isEqualTo(etag);
    }

    private static byte[] encodePng(int w, int h) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(70, 120, 180));
        g.fillRect(0, 0, w, h);
        g.dispose();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return baos.toByteArray();
    }
}
