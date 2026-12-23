package com.homektv.library;

import com.homektv.config.AppProperties;
import com.homektv.media.FFprobeService;
import com.homektv.media.MediaProbe;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import java.util.Comparator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Opt-in end-to-end scan stress test. By default it exercises the real scanAll()
 * pipeline against a temporary synthetic library. An explicit
 * nasReadOnlyScanRoot may select a real read-only library subtree containing at
 * most 10,000 regular files. Only the expensive ffprobe/tag process boundaries
 * are replaced with deterministic fakes.
 */
@SpringBootTest
@Testcontainers
@Isolated("Testcontainers JUnit extension does not support parallel test execution")
@Import(LargeExternalLibraryScanTest.TestDoubles.class)
@EnabledIfSystemProperty(named = "runLargeLibraryScanTest", matches = "true")
class LargeExternalLibraryScanTest {

    private static final int MAX_SCAN_FILES = 10_000;
    private static final String NAS_READ_ONLY_ROOT_PROPERTY = "nasReadOnlyScanRoot";

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ktv")
            .withUsername("ktv")
            .withPassword("ktv");

    private static final Path libraryDir;
    private static final Path dataDir;
    private static final int rows;
    private static final boolean externalReadOnlyRoot;

    static {
        String configuredRoot = System.getProperty(NAS_READ_ONLY_ROOT_PROPERTY);
        externalReadOnlyRoot = configuredRoot != null && !configuredRoot.isBlank();
        Integer configuredRows = Integer.getInteger("scanRows");
        if (configuredRows == null) configuredRows = Integer.getInteger("largeLibraryRows", 10_000);
        if (configuredRows > MAX_SCAN_FILES) {
            throw new ExceptionInInitializerError("scanRows is capped at " + MAX_SCAN_FILES);
        }
        try {
            Path selectedLibrary = externalReadOnlyRoot
                    ? Path.of(configuredRoot).toRealPath()
                    : Files.createTempDirectory("ktv-large-external-library");
            int selectedRows = externalReadOnlyRoot ? countExternalMediaFiles(selectedLibrary)
                    : Math.max(1_000, configuredRows);
            Path temporaryData = Files.createTempDirectory("ktv-large-external-data");
            libraryDir = selectedLibrary;
            dataDir = temporaryData;
            rows = selectedRows;
        } catch (IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    private static int countExternalMediaFiles(Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            throw new IllegalArgumentException("nasReadOnlyScanRoot must be a directory");
        }
        long regularFileCount;
        try (Stream<Path> paths = Files.walk(root)) {
            regularFileCount = paths
                    .filter(path -> !Files.isSymbolicLink(path) && Files.isRegularFile(path))
                    .limit(MAX_SCAN_FILES + 1L)
                    .count();
        }
        if (regularFileCount > MAX_SCAN_FILES) {
            throw new IllegalArgumentException("NAS scan root exceeds the 10,000-file test limit");
        }
        try (Stream<Path> paths = Files.walk(root)) {
            int mediaFiles = Math.toIntExact(paths
                    .filter(path -> !Files.isSymbolicLink(path) && Files.isRegularFile(path))
                    .filter(LibraryScanService::isMediaFile)
                    .count());
            if (mediaFiles == 0) {
                throw new IllegalArgumentException("NAS scan root contains no supported media files");
            }
            return mediaFiles;
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("app.source-library-path", libraryDir::toString);
        registry.add("app.ktv-library-path", () -> dataDir.resolve("managed").toString());
        registry.add("app.library-mode", () -> "EXTERNAL_READ_ONLY");
        registry.add("app.data-path", dataDir::toString);
        registry.add("app.music-sources.default-enabled", () -> "false");
        registry.add("app.artist-avatar.fallback-enabled", () -> "false");
        registry.add("app.artist-avatar.recrop-enabled", () -> "false");
        registry.add("app.artist-profile.refresh-retry-ms", () -> "3600000");
        registry.add("app.artist-avatar.pending-reconcile-ms", () -> "3600000");
        registry.add("app.artist-avatar.enqueue-retry-ms", () -> "3600000");
    }

    @BeforeAll
    static void createSyntheticLibrary() throws IOException {
        if (externalReadOnlyRoot) return;
        for (int index = 1; index <= rows; index++) {
            Files.createFile(libraryDir.resolve(
                    "stressartist%05d-stresstitle%05d-国语-流行.mkv".formatted(index, index)));
        }
    }

    @AfterAll
    static void removeSyntheticLibrary() throws IOException {
        if (!externalReadOnlyRoot) removeTree(libraryDir);
        removeTree(dataDir);
    }

    private static void removeTree(Path root) throws IOException {
        if (root == null || Files.notExists(root)) return;
        try (var paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException failure) {
                    throw new IllegalStateException("unable to clean synthetic library " + path, failure);
                }
            });
        }
    }

    @Autowired
    private LibraryScanService scanService;
    @Autowired
    private FFprobeService ffprobe;

    @Autowired
    private LibraryScanStateStore scanStateStore;

    @Autowired
    @Qualifier("artistProfileExecutor")
    private ThreadPoolTaskExecutor artistProfileExecutor;

    @Test
    void bootstrapHandlesLargeExternalLibraryAndNoChangeRescanDoesNotProbeAgain()
            throws InterruptedException {
        LibraryScanStateStore.Snapshot bootstrap = awaitCompletedBootstrap();
        assertThat(bootstrap.discoveredFiles()).isEqualTo(rows);
        assertThat(bootstrap.indexedFiles()).isEqualTo(rows);
        assertThat(bootstrap.probeCompletedFiles()).isEqualTo(rows);
        verify(ffprobe, times(rows)).probe(any(Path.class));

        // Bootstrap is the production entry point. Once it has fenced and
        // committed the first scan, direct rescans exercise the same
        // idempotent scan pipeline without racing its worker.
        clearInvocations(ffprobe);
        LibraryScanService.ScanResult first = scanService.scanAll();
        assertThat(first.scanned()).isEqualTo(rows);
        assertThat(first.fastIndexed()).isEqualTo(rows);
        assertThat(first.probeCalls()).isZero();

        clearInvocations(ffprobe);
        LibraryScanService.ScanResult second = scanService.scanAll();
        LibraryScanService.ScanResult third = scanService.scanAll();

        assertThat(second.scanned()).isEqualTo(rows);
        assertThat(second.probeCalls()).isZero();
        assertThat(third.probeCalls()).isZero();
        assertThat(second.missing()).isZero();
        awaitArtistProfileWork();
    }

    private void awaitArtistProfileWork() throws InterruptedException {
        var executor = artistProfileExecutor.getThreadPoolExecutor();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
        long idleSince = 0L;
        while (System.nanoTime() < deadline) {
            if (executor.getActiveCount() == 0 && executor.getQueue().isEmpty()) {
                if (idleSince == 0L) idleSince = System.nanoTime();
                if (System.nanoTime() - idleSince >= java.util.concurrent.TimeUnit.SECONDS.toNanos(1)) return;
            } else {
                idleSince = 0L;
            }
            Thread.sleep(50L);
        }
        assertThat(executor.getActiveCount()).as("artist profile tasks should finish before the test database closes")
                .isZero();
        assertThat(executor.getQueue()).as("artist profile task queue should be drained before container cleanup")
                .isEmpty();
    }

    private LibraryScanStateStore.Snapshot awaitCompletedBootstrap() throws InterruptedException {
        long timeoutSeconds = Math.max(60,
                Long.getLong("scanBootstrapTimeoutSeconds", 300L));
        long deadline = System.nanoTime()
                + java.util.concurrent.TimeUnit.SECONDS.toNanos(timeoutSeconds);
        LibraryScanStateStore.Snapshot current;
        do {
            current = scanStateStore.find().orElse(null);
            if (current != null && current.state() == LibraryScanStateStore.State.COMPLETED) {
                return current;
            }
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("bootstrap did not complete: " + current);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestDoubles {
        @Bean
        @Primary
        FFprobeService ffprobe() {
            FFprobeService fake = mock(FFprobeService.class);
            when(fake.probe(any(Path.class))).thenReturn(
                    new MediaProbe(180_000, 1, 0, true, "1920x1080"));
            return fake;
        }

        @Bean
        @Primary
        TagReader tagReader() {
            TagReader fake = mock(TagReader.class);
            when(fake.read(any())).thenReturn(new TagInfo());
            return fake;
        }
    }
}
