package com.homektv.library;
import com.homektv.common.LibraryMode;

import com.homektv.config.AppProperties;
import com.homektv.repo.SongFileRepository;
import com.homektv.repo.SongRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/** Builds the small public catalogue/status contract without exposing filesystem diagnostics. */
@Service
public class LibraryStatusService {
    private final AppProperties props;
    private final SongRepository songs;
    private final SongFileRepository files;
    private final LibraryScanStateStore stateStore;
    private final LibraryCatalogStatsService catalogStats;
    private final AtomicReference<RootHealth> cachedRootHealth = new AtomicReference<>();
    private CatalogRevisionService catalogRevisionService;

    public LibraryStatusService(AppProperties props, SongRepository songs,
                                SongFileRepository files, LibraryScanStateStore stateStore) {
        this(props, songs, files, stateStore, null);
    }

    @Autowired
    public LibraryStatusService(AppProperties props, SongRepository songs,
                                SongFileRepository files, LibraryScanStateStore stateStore,
                                LibraryCatalogStatsService catalogStats) {
        this.props = props;
        this.songs = songs;
        this.files = files;
        this.stateStore = stateStore;
        this.catalogStats = catalogStats;
    }

    @Autowired(required = false)
    void setCatalogRevisionService(CatalogRevisionService catalogRevisionService) {
        this.catalogRevisionService = catalogRevisionService;
    }

    public PublicStatus status() {
        LibraryScanStateStore.Snapshot snapshot = stateStore.find().orElse(null);
        String role = LibraryModePolicy.isExternalReadOnly(props)
                ? LibraryModePolicy.EXTERNAL_FILE_ROLE : "LIBRARY";
        Optional<LibraryCatalogStatsService.Stats> cached = catalogStats == null
                ? Optional.empty() : catalogStats.find();
        long totalSongs = cached.map(LibraryCatalogStatsService.Stats::totalSongs).orElseGet(songs::count);
        long indexedSongs = cached.map(LibraryCatalogStatsService.Stats::indexedSongs)
                .orElseGet(() -> songs.countIndexedSongs("ok", role));
        long readySongs = cached.map(LibraryCatalogStatsService.Stats::readySongs)
                .orElseGet(() -> songs.countReadySongs("ok", role));
        long pendingFiles = cached.map(LibraryCatalogStatsService.Stats::probePendingFiles)
                .orElseGet(() -> files.countByFileRoleAndProbePendingTrue(role));
        long statusRevision = snapshot == null ? 0 : snapshot.generation();
        long catalogRevision = catalogRevisionService == null
                ? snapshot != null && snapshot.state() == LibraryScanStateStore.State.COMPLETED
                    ? snapshot.generation() : 0
                : catalogRevisionService.current();

        String configuredRoot = normalizedConfiguredRoot();
        RootHealth observed = cachedRootHealth.get();
        boolean hasMatchingObservation = observed != null && observed.normalizedRoot().equals(configuredRoot);
        String currentRootState = hasMatchingObservation
                ? observed.rootState()
                : deriveRootState(snapshot);
        String rootIdentityState = hasMatchingObservation
                ? observed.rootIdentityState()
                : deriveIdentityState(configuredRoot, snapshot);
        boolean countsKnown = "READABLE".equals(currentRootState)
                && "MATCH".equals(rootIdentityState);
        boolean scanRequestSupported = LibraryModePolicy.isExternalReadOnly(props)
                && (snapshot == null
                    ? !"NOT_FOUND".equals(currentRootState) && !"NOT_READABLE".equals(currentRootState)
                    : "READABLE".equals(currentRootState)
                        && ("MATCH".equals(rootIdentityState) || "UNKNOWN".equals(rootIdentityState)));

        return new PublicStatus(
                totalSongs,
                props == null || props.getLibraryMode() == null ? "UNKNOWN" : props.getLibraryMode().name(),
                currentRootState,
                rootIdentityState,
                countsKnown,
                snapshot == null ? LibraryScanStateStore.State.IDLE.name() : snapshot.state().name(),
                snapshot == null || snapshot.phase() == null ? "IDLE" : snapshot.phase(),
                snapshot == null ? 0 : snapshot.discoveredFiles(),
                snapshot == null ? 0 : snapshot.indexedFiles(),
                indexedSongs,
                readySongs,
                pendingFiles,
                catalogRevision,
                statusRevision,
                scanRequestSupported,
                snapshot == null ? null : snapshot.errorCode(),
                snapshot == null ? null : snapshot.updatedAt());
    }

    /** Records a filesystem root check performed during an explicit scan or rebind. */
    public void recordRootObservation(Path root, String rootState, String rootIdentityState) {
        if (root == null) return;
        String normalized = root.toAbsolutePath().normalize().toString();
        cachedRootHealth.set(new RootHealth(
                normalized,
                rootState == null || rootState.isBlank() ? "UNKNOWN" : rootState,
                rootIdentityState == null || rootIdentityState.isBlank() ? "UNKNOWN" : rootIdentityState));
    }

    /** Clears cached filesystem health after configuration or explicit rebind changes. */
    public void clearRootObservation() {
        cachedRootHealth.set(null);
    }

    private String normalizedConfiguredRoot() {
        if (props == null) return "";
        try {
            return LibraryModePolicy.activeLibraryRoot(props).toAbsolutePath().normalize().toString();
        } catch (RuntimeException failure) {
            return "";
        }
    }

    private static String deriveRootState(LibraryScanStateStore.Snapshot snapshot) {
        if (snapshot == null) return "UNKNOWN";
        if ("LIBRARY_ROOT_UNAVAILABLE".equals(snapshot.errorCode())) return "NOT_READABLE";
        return "READABLE";
    }

    private static String deriveIdentityState(String configuredRoot, LibraryScanStateStore.Snapshot snapshot) {
        if (snapshot == null || configuredRoot == null || configuredRoot.isBlank()) return "UNKNOWN";
        String storedRoot = snapshot.configuredRoot();
        if (storedRoot == null || storedRoot.isBlank()) return "UNKNOWN";
        String normalizedStored = Path.of(storedRoot).toAbsolutePath().normalize().toString();
        if (!configuredRoot.equals(normalizedStored)) return "MISMATCH";
        String storedIdentity = snapshot.rootIdentity();
        if (storedIdentity != null && !storedIdentity.isBlank()) return "MATCH";
        return "UNKNOWN";
    }

    private record RootHealth(String normalizedRoot, String rootState, String rootIdentityState) {}

    public record PublicStatus(
            long totalSongs,
            String libraryMode,
            String rootState,
            String rootIdentityState,
            boolean countsKnown,
            String scanState,
            String phase,
            long discoveredFiles,
            long indexedFiles,
            long indexedSongs,
            long readySongs,
            long probePendingFiles,
            long catalogRevision,
            long statusRevision,
            boolean scanRequestSupported,
            String errorCode,
            OffsetDateTime updatedAt) {
        public PublicStatus(long totalSongs, String libraryMode, String rootState,
                            String scanState, String phase, long discoveredFiles,
                            long indexedFiles, long indexedSongs, long readySongs,
                            long probePendingFiles, long catalogRevision,
                            long statusRevision, String errorCode,
                            OffsetDateTime updatedAt) {
            this(totalSongs, libraryMode, rootState, "UNKNOWN", true, scanState, phase,
                    discoveredFiles, indexedFiles, indexedSongs, readySongs,
                    probePendingFiles, catalogRevision, statusRevision, false, errorCode, updatedAt);
        }
    }
}
