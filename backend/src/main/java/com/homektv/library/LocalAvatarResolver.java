package com.homektv.library;
import com.homektv.common.ArtistCreditParser;
import com.homektv.common.ArtistKindClassifier;

import com.homektv.config.AppProperties;
import com.homektv.musicsource.CoverImageNormalizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Local artist avatar matching engine (P0 Local-First).
 * Automatically indexes local directories in dataPath, avatarLibraryPath,
 * and sourceLibraryPath, and connects them directly to artist_profiles.
 */
@Service
public class LocalAvatarResolver {
    private static final Logger log = LoggerFactory.getLogger(LocalAvatarResolver.class);
    private static final Set<String> IMAGE_EXTENSIONS = Set.of(".jpg", ".jpeg", ".png", ".webp");
    private static final Set<String> EXCLUDED_DIRS = Set.of(
            "artist-covers", "covers", "lyrics", "standby", "secrets", "postgres", ".git", "cache");
    static final long MAX_FILE_SIZE = 10 * 1024 * 1024; // 与统一图片输入上限一致
    private static final Pattern BRACKET_PATTERN = Pattern.compile("[\\[\\(（【](.*?)[\\]\\)）】]");

    private final AppProperties props;
    private final AssetWriter assetWriter;
    private final ArtistProfileService profileService;
    private CoverImageNormalizer coverImageNormalizer;
    private ArtistAvatarRecropWorker artistAvatarRecropWorker;
    private final AtomicBoolean resolving = new AtomicBoolean(false);

    public LocalAvatarResolver(AppProperties props, AssetWriter assetWriter, ArtistProfileService profileService) {
        this.props = props;
        this.assetWriter = assetWriter;
        this.profileService = profileService;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setCoverImageNormalizer(CoverImageNormalizer coverImageNormalizer) {
        this.coverImageNormalizer = coverImageNormalizer;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setArtistAvatarRecropWorker(ArtistAvatarRecropWorker artistAvatarRecropWorker) {
        this.artistAvatarRecropWorker = artistAvatarRecropWorker;
    }

    /**
     * Resolves and imports avatars from all candidate local directories into application-owned cache.
     *
     * @return count of successfully matched and ready artist avatars
     */
    public int resolveAllCandidates() {
        return resolveAllCandidates(true);
    }

    /**
     * Resolves local avatars while optionally skipping source-library portrait subfolders
     * so automatic startup/post-scan refreshes never wake sleeping external HDDs.
     */
    public int resolveAllCandidates(boolean includeSourceLibrary) {
        if (!resolving.compareAndSet(false, true)) {
            log.info("本地歌手头像匹配任务正在执行中，跳过重复触发");
            return 0;
        }
        try {
            profileService.requeueMissingCachedAvatars(assetWriter);
            int reclaimed = reclaimExistingCachedAvatars();
            List<Path> candidateRoots = collectCandidateDirectories(includeSourceLibrary);
            if (candidateRoots.isEmpty()) return reclaimed;

            Map<String, Path> imageIndex = new HashMap<>();
            for (Path root : candidateRoots) {
                indexDirectory(root, imageIndex);
            }
            if (imageIndex.isEmpty()) return reclaimed;

            List<ArtistProfileService.Profile> unresolved = profileService.unresolvedProfiles(50_000);
            int matched = 0;
            BoundedCoverCache coverCache = new BoundedCoverCache(COVER_CACHE_MAX_ENTRIES, COVER_CACHE_MAX_BYTES);

            for (var profile : unresolved) {
                if (profile == null || profile.artistKey() == null) continue;
                if (ArtistKindClassifier.isPlaceholder(profile.displayName())) continue;

                String key = profile.artistKey();
                Path imagePath = imageIndex.get(key);
                if (imagePath == null && profile.displayName() != null) {
                    imagePath = imageIndex.get(ArtistCreditParser.key(profile.displayName()));
                }
                if (imagePath == null && profile.displayName() != null) {
                    String leadArtist = extractLeadArtist(profile.displayName());
                    if (!leadArtist.isBlank()) {
                        String leadKey = ArtistCreditParser.key(leadArtist);
                        if (!leadKey.isBlank() && !leadKey.equals(key)) {
                            imagePath = imageIndex.get(leadKey);
                        }
                    }
                }

                if (isRegularNonLink(imagePath)) {
                    try {
                        ProcessedCover cached = coverCache.get(imagePath);
                        byte[] bytes;
                        String ext;
                        if (cached != null) {
                            bytes = cached.bytes();
                            ext = cached.extension();
                        } else {
                            if (Files.size(imagePath) > MAX_FILE_SIZE) {
                                log.warn("本地头像文件过大(>10MB)，跳过自动导入: {}", imagePath);
                                continue;
                            }
                            bytes = readBounded(imagePath);
                            if (bytes == null) {
                                log.warn("本地头像文件在读取期间超过 10MB，跳过自动导入: {}", imagePath);
                                continue;
                            }
                            ext = extractExtension(imagePath);
                            if (coverImageNormalizer != null) {
                                bytes = coverImageNormalizer.normalizeAvatar(bytes);
                                ext = "jpg";
                            }
                            coverCache.put(imagePath, new ProcessedCover(bytes, ext));
                        }
                        String relPath = assetWriter.writeArtistCover(profile.artistKey(), bytes, ext);
                        profileService.setAvatarReady(profile.artistKey(), "LOCAL_PACK", relPath);
                        matched++;
                    } catch (Exception e) {
                        log.warn("读取本地歌手头像失败：{} - {}", imagePath, e.getMessage());
                    }
                }
            }
            if (matched > 0) {
                log.info("本地头像匹配完成：共扫描 {} 个有效本地头像，成功匹配并导入 {} 位歌手", imageIndex.size(), matched);
            }
            return reclaimed + matched;
        } finally {
            resolving.set(false);
        }
    }

    /**
     * Reclaims existing hashed avatar cache files already present under /data/artist-covers
     * when artist profiles are PENDING/RETRY/AUTO_INITIAL (e.g. after DB rebuild or container upgrade).
     */
    private int reclaimExistingCachedAvatars() {
        if (assetWriter == null || !assetWriter.isCacheStorageAvailable()) return 0;
        List<ArtistProfileService.Profile> unresolved = profileService.unresolvedProfiles(50_000);
        if (unresolved == null || unresolved.isEmpty()) return 0;
        int reclaimed = 0;
        for (var profile : unresolved) {
            if (profile == null || profile.artistKey() == null || profile.artistKey().isBlank()) continue;
            if (ArtistKindClassifier.isPlaceholder(profile.displayName())) continue;
            var relOpt = assetWriter.findExistingArtistCover(profile.artistKey());
            if (relOpt.isEmpty()) continue;
            String relPath = relOpt.get();
            Path realPath = assetWriter.readableCachePath(relPath).orElse(null);
            if (realPath == null
                    || !com.homektv.musicsource.AvatarImageQualityValidator.isUsableCachedAvatarFile(realPath)) {
                continue;
            }
            if (profileService.setAvatarReady(profile.artistKey(), "CACHED_RECOVERY", relPath, 0)) {
                reclaimed++;
            }
        }
        if (reclaimed > 0) {
            if (artistAvatarRecropWorker != null) {
                artistAvatarRecropWorker.wake();
            }
            log.info("从 /data/artist-covers 既有缓存反向复用恢复 {} 位歌手头像", reclaimed);
        }
        return reclaimed;
    }

    /** Resolves a single artist portrait from local candidate directories without scanning the whole library DB. */
    public boolean resolveSingleArtist(ArtistProfileService.Profile profile) {
        if (profile == null || profile.artistKey() == null || ArtistKindClassifier.isPlaceholder(profile.displayName())) {
            return false;
        }
        List<Path> candidateRoots = collectCandidateDirectories();
        if (candidateRoots.isEmpty()) return false;
        java.util.Set<String> targetKeys = new java.util.LinkedHashSet<>();
        targetKeys.add(profile.artistKey());
        if (profile.displayName() != null) {
            String displayKey = ArtistCreditParser.key(profile.displayName());
            if (!displayKey.isBlank()) targetKeys.add(displayKey);
            String lead = extractLeadArtist(profile.displayName());
            if (!lead.isBlank()) {
                String leadKey = ArtistCreditParser.key(lead);
                if (!leadKey.isBlank()) targetKeys.add(leadKey);
            }
        }
        targetKeys.removeIf(String::isBlank);
        if (targetKeys.isEmpty()) return false;

        Map<String, Path> matchedFiles = new HashMap<>();
        for (Path root : candidateRoots) {
            indexMatchingDirectory(root, targetKeys, matchedFiles);
        }
        Path imagePath = null;
        for (String key : targetKeys) {
            imagePath = matchedFiles.get(key);
            if (isRegularNonLink(imagePath)) break;
            imagePath = null;
        }
        if (imagePath == null) return false;
        try {
            if (Files.size(imagePath) > MAX_FILE_SIZE) return false;
            byte[] bytes = readBounded(imagePath);
            if (bytes == null) return false;
            String ext = extractExtension(imagePath);
            if (coverImageNormalizer != null) {
                bytes = coverImageNormalizer.normalizeAvatar(bytes);
                ext = "jpg";
            }
            String relPath = assetWriter.writeArtistCover(profile.artistKey(), bytes, ext);
            profileService.setAvatarReady(profile.artistKey(), "LOCAL_PACK", relPath);
            return true;
        } catch (Exception e) {
            log.warn("读取单歌手本地头像失败：{} - {}", imagePath, e.getMessage());
            return false;
        }
    }

    private void indexMatchingDirectory(Path dir, java.util.Set<String> targetKeys, Map<String, Path> index) {
        if (dir == null || !Files.isDirectory(dir)) return;
        final Path realRoot;
        try {
            realRoot = dir.toRealPath();
        } catch (IOException e) {
            return;
        }
        try (Stream<Path> stream = Files.walk(dir, 3)) {
            stream.filter(file -> isRegularFileUnderRoot(realRoot, file)).forEach(file -> {
                for (Path parent = file.getParent(); parent != null && !parent.equals(dir.getParent()); parent = parent.getParent()) {
                    String parentName = parent.getFileName() != null ? parent.getFileName().toString().toLowerCase(Locale.ROOT) : "";
                    if (EXCLUDED_DIRS.contains(parentName)) return;
                }
                String filename = file.getFileName().toString();
                int dot = filename.lastIndexOf('.');
                if (dot <= 0) return;
                String ext = filename.substring(dot).toLowerCase(Locale.ROOT);
                if (!IMAGE_EXTENSIONS.contains(ext)) return;
                Map<String, Path> localKeys = new HashMap<>(4);
                indexCandidateKeys(filename.substring(0, dot).trim(), file, localKeys);
                for (String targetKey : targetKeys) {
                    if (localKeys.containsKey(targetKey)) {
                        index.putIfAbsent(targetKey, file);
                    }
                }
            });
        } catch (IOException ignored) {}
    }

    /**
     * Reads an image with a second, streamed size boundary. The initial Files.size check is
     * only advisory because a file can be replaced or grow before it is opened.
     */
    static byte[] readBounded(Path imagePath) throws IOException {
        if (!isRegularNonLink(imagePath)) return null;
        try (var input = Files.newInputStream(imagePath, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes((int) MAX_FILE_SIZE + 1);
            return bytes.length > MAX_FILE_SIZE ? null : bytes;
        }
    }

    public List<Path> collectCandidateDirectories() {
        return collectCandidateDirectories(true);
    }

    public List<Path> collectCandidateDirectories(boolean includeSourceLibrary) {
        List<Path> paths = new ArrayList<>();
        // 1. avatar-library 独立头像库目录
        if (props.getAvatarLibraryPath() != null && !props.getAvatarLibraryPath().isBlank()) {
            Path p = Path.of(props.getAvatarLibraryPath());
            if (Files.isDirectory(p)) {
                paths.add(p);
            }
        }
        // 2. data 目录（仅手动全量扫描时检索，避免启动/后台刷新递归遍历 /data；自动跳过 EXCLUDED_DIRS）
        if (includeSourceLibrary && props.getDataPath() != null && !props.getDataPath().isBlank()) {
            Path dataDir = Path.of(props.getDataPath());
            if (Files.isDirectory(dataDir)) {
                paths.add(dataDir);
            }
        }
        // 3. source-music 目录下的写真/头像子目录（自动后台刷新在 EXTERNAL_READ_ONLY 模式下跳过，避免唤醒机械盘）
        boolean scanSourceLibrary = includeSourceLibrary || !LibraryModePolicy.isExternalReadOnly(props);
        if (scanSourceLibrary && props.getSourceLibraryPath() != null && !props.getSourceLibraryPath().isBlank()) {
            Path src = Path.of(props.getSourceLibraryPath());
            if (Files.isDirectory(src)) {
                for (String sub : List.of("avatars", "artist-covers", "artist-packs", "歌手头像", "歌手写真")) {
                    Path subDir = src.resolve(sub);
                    if (Files.isDirectory(subDir)) paths.add(subDir);
                }
            }
        }
        return paths;
    }

    public void indexDirectory(Path dir, Map<String, Path> index) {
        if (dir == null || !Files.isDirectory(dir)) return;
        final Path realRoot;
        try {
            realRoot = dir.toRealPath();
        } catch (IOException e) {
            log.debug("本地头像目录无法解析真实路径，跳过: {} - {}", dir, e.getMessage());
            return;
        }
        try (Stream<Path> stream = Files.walk(dir, 3)) {
            stream.filter(file -> isRegularFileUnderRoot(realRoot, file)).forEach(file -> {
                // 确保跳过被排除系统目录下的文件
                for (Path parent = file.getParent(); parent != null && !parent.equals(dir.getParent()); parent = parent.getParent()) {
                    String parentName = parent.getFileName() != null ? parent.getFileName().toString().toLowerCase(Locale.ROOT) : "";
                    if (EXCLUDED_DIRS.contains(parentName)) {
                        return;
                    }
                }
                String filename = file.getFileName().toString();
                int dot = filename.lastIndexOf('.');
                if (dot > 0) {
                    String ext = filename.substring(dot).toLowerCase(Locale.ROOT);
                    if (IMAGE_EXTENSIONS.contains(ext)) {
                        String rawName = filename.substring(0, dot).trim();
                        indexCandidateKeys(rawName, file, index);
                    }
                }
            });
        } catch (IOException e) {
            log.debug("扫描本地头像目录跳过: {} - {}", dir, e.getMessage());
        }
    }

    private static boolean isRegularNonLink(Path path) {
        return path != null && !Files.isSymbolicLink(path)
                && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean isRegularFileUnderRoot(Path realRoot, Path candidate) {
        if (candidate == null || Files.isSymbolicLink(candidate)) return false;
        try {
            Path realFile = candidate.toRealPath();
            return realFile.startsWith(realRoot)
                    && Files.isRegularFile(realFile, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            return false;
        }
    }

    private void indexCandidateKeys(String rawName, Path file, Map<String, Path> index) {
        if (rawName == null || rawName.isBlank()) return;
        // 1. 原始文件名 Key（如 "王力宏 (Leehom Wang)"）
        String rawKey = ArtistCreditParser.key(rawName);
        if (!rawKey.isBlank()) index.putIfAbsent(rawKey, file);

        // 2. 去除括号的主名（如 "王力宏"）
        String cleaned = BRACKET_PATTERN.matcher(rawName).replaceAll(" ").trim();
        String cleanedKey = ArtistCreditParser.key(cleaned);
        if (!cleanedKey.isBlank()) index.putIfAbsent(cleanedKey, file);

        // 3. 括号内的别名/英文名（如 "Leehom Wang"）
        Matcher matcher = BRACKET_PATTERN.matcher(rawName);
        while (matcher.find()) {
            String bracketContent = matcher.group(1).trim();
            String bracketKey = ArtistCreditParser.key(bracketContent);
            if (!bracketKey.isBlank()) index.putIfAbsent(bracketKey, file);
        }
    }

    private String extractExtension(Path path) {
        String fn = path.getFileName().toString();
        int dot = fn.lastIndexOf('.');
        return dot > 0 ? fn.substring(dot + 1).toLowerCase(Locale.ROOT) : "jpg";
    }

    private static final Pattern LEAD_ARTIST_SPLIT = Pattern.compile(
            "\\s*(?:[_&＆、/／,，;；+]|(?<=[\\p{IsHan}\\p{IsHangul}\\p{IsHiragana}\\p{IsKatakana}])\\s+(?=[\\p{IsHan}\\p{IsHangul}\\p{IsHiragana}\\p{IsKatakana}]))\\s*");

    static String extractLeadArtist(String displayName) {
        if (displayName == null || displayName.isBlank()) return "";
        String[] parts = LEAD_ARTIST_SPLIT.split(displayName.trim());
        if (parts.length <= 1) return parts.length == 1 && !ArtistKindClassifier.isPlaceholder(parts[0].trim())
                && parts[0].trim().length() >= 2 ? parts[0].trim() : "";
        for (String part : parts) {
            String trimmed = part.trim();
            if (trimmed.length() >= 2 && !ArtistKindClassifier.isPlaceholder(trimmed)) {
                return trimmed;
            }
        }
        return "";
    }
    static final int COVER_CACHE_MAX_ENTRIES = 256;
    static final long COVER_CACHE_MAX_BYTES = 64L * 1024 * 1024;

    record ProcessedCover(byte[] bytes, String extension) {}

    /** 有界 LRU 头像处理缓存，同时限制条目数与总字节数，防止单次扫描长期驻留过大内存。 */
    static final class BoundedCoverCache {
        private final int maxEntries;
        private final long maxBytes;
        private final java.util.LinkedHashMap<Path, ProcessedCover> entries;
        private long totalBytes;

        BoundedCoverCache(int maxEntries, long maxBytes) {
            this.maxEntries = Math.max(0, maxEntries);
            this.maxBytes = Math.max(0L, maxBytes);
            this.entries = new java.util.LinkedHashMap<>(16, 0.75f, true);
        }

        ProcessedCover get(Path key) {
            return entries.get(key);
        }

        void put(Path key, ProcessedCover value) {
            if (key == null || value == null || value.bytes() == null) {
                return;
            }
            long entryBytes = value.bytes().length;
            if (maxEntries <= 0 || entryBytes > maxBytes) {
                ProcessedCover previous = entries.remove(key);
                if (previous != null) {
                    totalBytes -= previous.bytes().length;
                }
                return;
            }
            ProcessedCover previous = entries.put(key, value);
            if (previous != null) {
                totalBytes -= previous.bytes().length;
            }
            totalBytes += entryBytes;

            java.util.Iterator<java.util.Map.Entry<Path, ProcessedCover>> it = entries.entrySet().iterator();
            while ((entries.size() > maxEntries || totalBytes > maxBytes) && it.hasNext()) {
                java.util.Map.Entry<Path, ProcessedCover> eldest = it.next();
                totalBytes -= eldest.getValue().bytes().length;
                it.remove();
            }
        }

        int size() {
            return entries.size();
        }

        long totalBytes() {
            return totalBytes;
        }
    }
}
