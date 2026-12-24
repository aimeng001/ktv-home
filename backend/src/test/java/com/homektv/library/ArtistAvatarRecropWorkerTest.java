package com.homektv.library;

import com.homektv.config.AppProperties;
import com.homektv.musicsource.ArtistAvatarFaceDetector;
import com.homektv.musicsource.CoverImageNormalizer;
import com.homektv.resource.PlaybackPressureMonitor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ArtistAvatarRecropWorkerTest {

    @TempDir
    Path tempDir;

    private static AssetWriter newWriter(Path dataDir, AppProperties props) throws Exception {
        Files.createDirectories(dataDir);
        props.setDataPath(dataDir.toString());
        return new AssetWriter(props);
    }

    @Test
    void skipsWhenPlaybackIsBusy() throws Exception {
        AppProperties props = new AppProperties();
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        AssetWriter assets = newWriter(tempDir.resolve("busy"), props);
        CoverImageNormalizer normalizer = new CoverImageNormalizer(
                bytes -> ArtistAvatarFaceDetector.DetectionResult.unavailable("disabled"));
        PlaybackPressureMonitor monitor = mock(PlaybackPressureMonitor.class);
        when(monitor.isPlaybackBusy()).thenReturn(true);

        ArtistAvatarRecropWorker worker = new ArtistAvatarRecropWorker(props, profiles, assets, normalizer);
        worker.setPlaybackPressureMonitor(monitor);

        assertThat(worker.processNextBatch()).isZero();
        verify(profiles, never()).findPendingRecropProfiles(anyInt(), anyInt());
    }

    @Test
    void recropsPendingAvatarAndDeletesUnreferencedOldCacheFile() throws Exception {
        AppProperties props = new AppProperties();
        Path dataDir = tempDir.resolve("recrop");
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        AssetWriter assets = newWriter(dataDir, props);
        CoverImageNormalizer normalizer = new CoverImageNormalizer(bytes ->
                new ArtistAvatarFaceDetector.DetectionResult(
                        true, 200, 320,
                        List.of(new ArtistAvatarFaceDetector.FaceBox(45, 30, 110, 140, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0.94)),
                        null));

        byte[] tallPortrait = encodePng(200, 320);
        String oldPath = assets.writeArtistCover("jay", tallPortrait, "png");
        Path oldFile = dataDir.resolve(oldPath);
        assertThat(oldFile).exists();

        when(profiles.findPendingRecropProfiles(props.getArtistAvatar().getRecropBatchSize(), 1))
                .thenReturn(List.of(new ArtistProfileService.Profile("jay", "Jay", "PERSON", oldPath, "LOCAL", null, "READY")));
        when(profiles.markAvatarRecropped(eq("jay"), eq(oldPath), anyString(), eq(1))).thenReturn(true);
        when(profiles.countProfilesUsingAvatarPath(oldPath)).thenReturn(0L);

        ArtistAvatarRecropWorker worker = new ArtistAvatarRecropWorker(props, profiles, assets, normalizer);
        int updated = worker.processNextBatch();

        assertThat(updated).isEqualTo(1);
        assertThat(oldFile).doesNotExist();

        ArgumentCaptor<String> newPathCaptor = ArgumentCaptor.forClass(String.class);
        verify(profiles).markAvatarRecropped(eq("jay"), eq(oldPath), newPathCaptor.capture(), eq(1));
        Path newFile = dataDir.resolve(newPathCaptor.getValue());
        assertThat(newFile).exists();
        BufferedImage recropped = ImageIO.read(new ByteArrayInputStream(Files.readAllBytes(newFile)));
        assertThat(recropped.getWidth()).isEqualTo(recropped.getHeight());
        assertThat(recropped.getWidth()).isLessThanOrEqualTo(384);
    }

    @Test
    void preservesOldCacheFileWhenStillReferenced() throws Exception {
        AppProperties props = new AppProperties();
        Path dataDir = tempDir.resolve("shared");
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        AssetWriter assets = newWriter(dataDir, props);
        CoverImageNormalizer normalizer = new CoverImageNormalizer(
                bytes -> ArtistAvatarFaceDetector.DetectionResult.unavailable("disabled"));

        String oldPath = assets.writeArtistCover("duo", encodePng(220, 300), "png");
        Path oldFile = dataDir.resolve(oldPath);

        when(profiles.findPendingRecropProfiles(props.getArtistAvatar().getRecropBatchSize(), 1))
                .thenReturn(List.of(new ArtistProfileService.Profile("duo", "Duo", "GROUP", oldPath, "LOCAL", null, "READY")));
        when(profiles.markAvatarRecropped(eq("duo"), eq(oldPath), anyString(), eq(1))).thenReturn(true);
        when(profiles.countProfilesUsingAvatarPath(oldPath)).thenReturn(1L);

        ArtistAvatarRecropWorker worker = new ArtistAvatarRecropWorker(props, profiles, assets, normalizer);
        assertThat(worker.processNextBatch()).isEqualTo(1);
        assertThat(oldFile).exists();
    }

    @Test
    void marksCorruptHistoricalCacheFileProcessedInsteadOfLooping() throws Exception {
        AppProperties props = new AppProperties();
        Path dataDir = tempDir.resolve("corrupt");
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        AssetWriter assets = newWriter(dataDir, props);
        CoverImageNormalizer normalizer = new CoverImageNormalizer(
                bytes -> ArtistAvatarFaceDetector.DetectionResult.unavailable("disabled"));

        String badPath = assets.writeArtistCover("corrupt", new byte[]{0, 1, 2, 3, 4, 5}, "jpg");
        when(profiles.findPendingRecropProfiles(props.getArtistAvatar().getRecropBatchSize(), 1))
                .thenReturn(List.of(new ArtistProfileService.Profile("corrupt", "Corrupt", "PERSON", badPath, "LOCAL", null, "READY")));

        ArtistAvatarRecropWorker worker = new ArtistAvatarRecropWorker(props, profiles, assets, normalizer);
        assertThat(worker.processNextBatch()).isZero();
        verify(profiles).markAvatarCropVersionIfUnchanged("corrupt", badPath, 1);
    }

    @Test
    void skipsMissingCacheFilesWithoutStarvingLaterProfilesInBatch() throws Exception {
        AppProperties props = new AppProperties();
        Path dataDir = tempDir.resolve("missing");
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        AssetWriter assets = newWriter(dataDir, props);
        CoverImageNormalizer normalizer = new CoverImageNormalizer(
                bytes -> ArtistAvatarFaceDetector.DetectionResult.unavailable("disabled"));

        String validPath1 = assets.writeArtistCover("valid1", encodePng(200, 300), "png");
        String validPath2 = assets.writeArtistCover("valid2", encodePng(200, 300), "png");
        when(profiles.findPendingRecropProfiles(anyInt(), eq(1))).thenReturn(
                List.of(
                        new ArtistProfileService.Profile("missing1", "Missing", "PERSON", "artist-covers/00/missing.jpg", "LOCAL", null, "READY"),
                        new ArtistProfileService.Profile("valid1", "Valid1", "PERSON", validPath1, "LOCAL", null, "READY")),
                List.of(
                        new ArtistProfileService.Profile("missing1", "Missing", "PERSON", "artist-covers/00/missing.jpg", "LOCAL", null, "READY"),
                        new ArtistProfileService.Profile("valid2", "Valid2", "PERSON", validPath2, "LOCAL", null, "READY")));
        when(profiles.markAvatarRecropped(eq("valid1"), eq(validPath1), anyString(), eq(1))).thenReturn(true);
        when(profiles.markAvatarRecropped(eq("valid2"), eq(validPath2), anyString(), eq(1))).thenReturn(true);
        when(profiles.countProfilesUsingAvatarPath(validPath1)).thenReturn(0L);
        when(profiles.countProfilesUsingAvatarPath(validPath2)).thenReturn(0L);

        ArtistAvatarRecropWorker worker = new ArtistAvatarRecropWorker(props, profiles, assets, normalizer);
        assertThat(worker.processNextBatch()).isEqualTo(1);
        assertThat(worker.processNextBatch()).isEqualTo(1);
        verify(profiles, never()).markAvatarCropVersionIfUnchanged(eq("missing1"), anyString(), eq(1));
    }

    @Test
    void scheduledRecropSleepsAfterEmptyBatchAndResumesOnWake() throws Exception {
        AppProperties props = new AppProperties();
        ArtistProfileService profiles = mock(ArtistProfileService.class);
        AssetWriter assets = newWriter(tempDir.resolve("dormant"), props);
        CoverImageNormalizer normalizer = new CoverImageNormalizer(
                bytes -> ArtistAvatarFaceDetector.DetectionResult.unavailable("disabled"));
        when(profiles.findPendingRecropProfiles(anyInt(), eq(1))).thenReturn(List.of());

        ArtistAvatarRecropWorker worker = new ArtistAvatarRecropWorker(props, profiles, assets, normalizer);
        worker.scheduledRecrop();
        worker.scheduledRecrop();
        verify(profiles, org.mockito.Mockito.times(1)).findPendingRecropProfiles(anyInt(), eq(1));

        worker.wake();
        worker.scheduledRecrop();
        verify(profiles, org.mockito.Mockito.times(2)).findPendingRecropProfiles(anyInt(), eq(1));
    }

    private static byte[] encodePng(int w, int h) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(40, 80, 140));
        g.fillRect(0, 0, w, h);
        g.dispose();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return baos.toByteArray();
    }
}
