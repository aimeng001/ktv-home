package com.homektv.musicsource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homektv.common.ApiException;
import com.homektv.common.LibraryMode;
import com.homektv.config.AppProperties;
import com.homektv.domain.Song;
import com.homektv.domain.SongFile;
import com.homektv.library.AssetWriter;
import com.homektv.library.CatalogRevisionService;
import com.homektv.library.LyricType;
import com.homektv.repo.SongFileRepository;
import com.homektv.repo.SongRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LyricFetchServiceAlignTest {

    @TempDir
    Path tempDir;

    private Path sourceDir;
    private Path dataDir;
    private Path mediaFile;
    private AppProperties props;
    private AssetWriter assetWriter;
    private SongRepository songRepo;
    private SongFileRepository songFileRepo;
    private CatalogRevisionService revisionService;
    private LyricAudioAligner aligner;
    private LyricFetchService service;
    private Song song;

    @BeforeEach
    void setUp() throws Exception {
        sourceDir = Files.createDirectories(tempDir.resolve("source"));
        dataDir = Files.createDirectories(tempDir.resolve("data"));
        mediaFile = Files.write(sourceDir.resolve("段奥娟-一生一念-国语-流行.mp4"), new byte[]{1, 2, 3, 4});

        props = new AppProperties();
        props.setLibraryMode(LibraryMode.EXTERNAL_READ_ONLY);
        props.setSourceLibraryPath(sourceDir.toString());
        props.setKtvLibraryPath(tempDir.resolve("music").toString());
        props.setDataPath(dataDir.toString());

        assetWriter = new AssetWriter(props);
        songRepo = mock(SongRepository.class);
        songFileRepo = mock(SongFileRepository.class);
        revisionService = mock(CatalogRevisionService.class);
        aligner = mock(LyricAudioAligner.class);

        service = new LyricFetchService(songRepo, assetWriter, new ObjectMapper(), mock(ProviderCallGuard.class));
        service.setSongFileRepo(songFileRepo);
        service.setAppProperties(props);
        service.setLyricAudioAligner(aligner);
        service.setCatalogRevisionService(revisionService);

        song = new Song();
        song.setId(42L);
        song.setTitle("一生一念");
        song.setArtist("段奥娟");
        song.setFingerprint("fp42abcdef");
        String initialLrc = "[00:21.350]<00:21.350>一<00:21.630>封<00:21.871>信<00:22.231>\n";
        String relPath = assetWriter.writeLyric(song.getFingerprint(), initialLrc);
        song.setLyricPath(relPath);
        song.setLyricType(LyricType.WORD);
        song.setLyricSource(Song.LYRIC_SOURCE_SIDECAR);

        SongFile sf = new SongFile();
        sf.setId(100L);
        sf.setSongId(42L);
        sf.setFilePath(mediaFile.toString());
        sf.setValid(true);

        when(songRepo.findById(42L)).thenReturn(Optional.of(song));
        when(songFileRepo.findBySongIdAndValidTrueOrderByPriorityDesc(42L)).thenReturn(List.of(sf));
    }

    @Test
    void alignsCachedLyricPersistsToDataDirAndLeavesReadOnlySourceUntouched() throws Exception {
        byte[] originalMediaBytes = Files.readAllBytes(mediaFile);
        when(aligner.align(any(Path.class), anyString(), anyInt()))
                .thenReturn(new LyricAudioAligner.AlignResult(
                        true, -420, 0.6315, true, -370, -420, -50, false, 43, 236300, 1180, null, null));

        LyricFetchService.LyricAlignResult res = service.alignLyric(42L, null, true, false, 15_000);

        assertThat(res.applied()).isTrue();
        assertThat(res.confident()).isTrue();
        assertThat(res.offsetMs()).isEqualTo(-420);
        assertThat(res.warning()).isNull();
        assertThat(res.alignedLrc()).contains("[00:20.930]<00:20.930>一<00:21.210>封<00:21.451>信<00:21.811>");
        assertThat(song.getLyricSource()).isEqualTo(Song.LYRIC_SOURCE_MANUAL);
        assertThat(song.getLyricType()).isEqualTo(LyricType.WORD);

        String saved = Files.readString(dataDir.resolve(song.getLyricPath()), StandardCharsets.UTF_8);
        assertThat(saved).contains("[00:20.930]");
        assertThat(Files.readAllBytes(mediaFile)).containsExactly(originalMediaBytes);
        verify(songRepo).save(song);
        verify(revisionService).bumpIfChanged(true);
    }

    @Test
    void doesNotOverwriteLyricWhenConfidenceIsLowUnlessForced() throws Exception {
        when(aligner.align(any(Path.class), anyString(), anyInt()))
                .thenReturn(new LyricAudioAligner.AlignResult(
                        true, -1200, 0.14, false, -1200, -1200, 0, false, 40, 200000, 900, null, null));

        LyricFetchService.LyricAlignResult blocked = service.alignLyric(42L, null, true, false, null);

        assertThat(blocked.applied()).isFalse();
        assertThat(blocked.confident()).isFalse();
        assertThat(blocked.warning()).contains("匹配度较低");
        assertThat(blocked.alignedLrc()).contains("[00:21.350]");
        verify(songRepo, never()).save(any());

        LyricFetchService.LyricAlignResult forced = service.alignLyric(42L, null, true, true, null);
        assertThat(forced.applied()).isTrue();
        assertThat(forced.alignedLrc()).contains("[00:20.150]");
        verify(songRepo).save(song);
    }

    @Test
    void reportsDriftWarningWhileStillApplyingConfidentAlignment() {
        when(aligner.align(any(Path.class), anyString(), anyInt()))
                .thenReturn(new LyricAudioAligner.AlignResult(
                        true, -800, 0.52, true, -500, -1100, -600, true, 40, 220000, 1020, null, null));

        LyricFetchService.LyricAlignResult res = service.alignLyric(42L, null, true, false, null);

        assertThat(res.applied()).isTrue();
        assertThat(res.driftWarning()).isTrue();
        assertThat(res.warning()).contains("漂移");
    }

    @Test
    void rejectsMediaPathOutsideActiveLibraryBoundary() throws Exception {
        Path outsideFile = Files.write(tempDir.resolve("escape.mp4"), new byte[]{9, 9});
        SongFile bad = new SongFile();
        bad.setId(101L);
        bad.setSongId(42L);
        bad.setFilePath(outsideFile.toString());
        bad.setValid(true);
        when(songFileRepo.findBySongIdAndValidTrueOrderByPriorityDesc(42L)).thenReturn(List.of(bad));

        assertThatThrownBy(() -> service.alignLyric(42L, null, true, false, null))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("code", "FILE_PATH_OUTSIDE_LIBRARY");
        verify(aligner, never()).align(any(), any(), anyInt());
    }
}
