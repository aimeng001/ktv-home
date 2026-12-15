package com.homektv.web;
import com.homektv.common.ApiException;

import com.homektv.library.ArtistLibraryService;
import com.homektv.library.ArtistAvatarJobService;
import com.homektv.library.ArtistGenderDictionaryService;
import com.homektv.library.ArtistGenderMatcher;
import com.homektv.library.ArtistProfileService;
import com.homektv.library.AssetWriter;
import com.homektv.library.LocalAvatarResolver;
import com.homektv.musicsource.CoverImageNormalizer;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/admin/artists")
public class ArtistLibraryController {
    private static final Set<String> ALLOWED_IMAGE_EXTS = Set.of(".jpg", ".jpeg", ".png", ".webp");
    private final ArtistLibraryService service;
    private final LocalAvatarResolver localAvatarResolver;
    private final AssetWriter assetWriter;
    private final ArtistProfileService profileService;
    private final ArtistAvatarJobService avatarJobs;
    private final ArtistGenderDictionaryService genderDictionary;
    private final ArtistGenderMatcher genderMatcher;
    private CoverImageNormalizer coverImageNormalizer;
    private com.homektv.musicsource.MusicSourceConfigService musicSourceConfigService;

    public ArtistLibraryController(ArtistLibraryService service,
                                   LocalAvatarResolver localAvatarResolver,
                                   AssetWriter assetWriter,
                                   ArtistProfileService profileService,
                                   ArtistAvatarJobService avatarJobs) {
        this(service, localAvatarResolver, assetWriter, profileService, avatarJobs, null, null);
    }
    @org.springframework.beans.factory.annotation.Autowired
    public ArtistLibraryController(ArtistLibraryService service,
                                   LocalAvatarResolver localAvatarResolver,
                                   AssetWriter assetWriter,
                                   ArtistProfileService profileService,
                                   ArtistAvatarJobService avatarJobs,
                                   ArtistGenderDictionaryService genderDictionary,
                                   ArtistGenderMatcher genderMatcher) {
        this.service = service;
        this.localAvatarResolver = localAvatarResolver;
        this.assetWriter = assetWriter;
        this.profileService = profileService;
        this.avatarJobs = avatarJobs;
        this.genderDictionary = genderDictionary;
        this.genderMatcher = genderMatcher;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setCoverImageNormalizer(CoverImageNormalizer coverImageNormalizer) {
        this.coverImageNormalizer = coverImageNormalizer;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMusicSourceConfigService(com.homektv.musicsource.MusicSourceConfigService musicSourceConfigService) {
        this.musicSourceConfigService = musicSourceConfigService;
    }

    @PostMapping("/{artistKey}/avatar")
    public Map<String, Object> uploadAvatar(@PathVariable String artistKey,
                                           @RequestParam("file") MultipartFile file) throws IOException {
        if (artistKey == null || artistKey.isBlank()) {
            throw new ApiException("INVALID_ARTIST_KEY", "歌手 Key 不能为空");
        }
        if (file == null || file.isEmpty()) {
            throw new ApiException("INVALID_FILE", "上传头像文件不能为空");
        }
        if (file.getSize() > 10 * 1024 * 1024) {
            throw new ApiException("FILE_TOO_LARGE", "头像图片不能超过 10MB");
        }
        String originalName = file.getOriginalFilename() != null ? file.getOriginalFilename() : "avatar.jpg";
        int dot = originalName.lastIndexOf('.');
        String ext = dot > 0 ? originalName.substring(dot).toLowerCase(java.util.Locale.ROOT) : "";
        if (!ALLOWED_IMAGE_EXTS.contains(ext)) {
            throw new ApiException("INVALID_IMAGE_TYPE", "仅支持 JPG、PNG 或 WEBP 格式图片");
        }
        String cleanExt = ext.startsWith(".") ? ext.substring(1) : ext;
        byte[] image = file.getBytes();
        if (coverImageNormalizer != null) {
            try {
                image = coverImageNormalizer.normalizeAvatar(image);
            } catch (ApiException failure) {
                throw new ApiException("INVALID_IMAGE", "头像图片无法识别或尺寸过大");
            }
        }
        String relPath = assetWriter.writeArtistCover(artistKey, image, "jpg");
        profileService.setAvatarReady(artistKey, "CUSTOM_UPLOAD", relPath);
        return Map.of("success", true, "avatarUrl", "/api/artists/avatar?key=" + artistKey);
    }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(required = false) String keyword,
                                          @RequestParam(required = false) String gender,
                                          @RequestParam(required = false) Boolean reviewed,
                                          @RequestParam(defaultValue = "500") int limit) {
        return service.listForCompatibility(keyword, gender, reviewed, limit);
    }

    @GetMapping("/page")
    public ArtistLibraryService.ArtistPage page(@RequestParam(required = false) String keyword,
                                                @RequestParam(required = false) String gender,
                                                @RequestParam(required = false) Boolean reviewed,
                                                @RequestParam(defaultValue = "0") int page,
                                                @RequestParam(defaultValue = "50") int size) {
        return service.page(keyword, gender, reviewed, page, size);
    }

    @PostMapping("/local-avatars/scan")
    public Map<String, Object> scanLocalAvatars() {
        int matched = localAvatarResolver.resolveAllCandidates();
        avatarJobs.enqueuePendingProfilesAfterCommit();
        return Map.of("success", true, "matched", matched);
    }

    @PostMapping("/avatars/retry")
    public Map<String, Object> retryMissingAvatars() {
        return avatarJobs.resetAndEnqueueMissingProfiles();
    }

    @GetMapping("/avatars/progress")
    public Map<String, Object> avatarProgress() {
        Map<String, Object> summary = new java.util.LinkedHashMap<>(profileService.avatarProgressSummary());
        if (musicSourceConfigService != null) {
            var config = musicSourceConfigService.getConfig();
            summary.put("enabled", config != null && config.enabled());
            summary.put("fallbackEnabled", musicSourceConfigService.isAvatarFallbackEnabled());
            summary.put("providerStatus", musicSourceConfigService.states(config != null ? config.dailyLimit() : 300));
        }
        return summary;
    }

    @PostMapping("/{artistKey}/avatar/scrape")
    public Map<String, Object> scrapeArtistAvatar(@PathVariable String artistKey) {
        return avatarJobs.scrapeSingleArtist(artistKey, localAvatarResolver);
    }

    @PostMapping("/gender-dictionary/import")
    public Map<String, Object> importGenderDictionary(@RequestBody DictionaryImportRequest request) {
        List<ArtistGenderDictionaryService.DictionaryEntry> entries = request == null || request.entries() == null
                ? List.of()
                : request.entries().stream()
                .map(entry -> entry == null ? null
                        : new ArtistGenderDictionaryService.DictionaryEntry(
                                entry.displayName(), entry.gender(), entry.aliases()))
                .toList();
        int imported = genderDictionary.importEntries(entries);
        return Map.of("success", true, "imported", imported);
    }

    @PostMapping("/gender-dictionary/apply")
    public Map<String, Object> applyGenderDictionary() {
        int changed = genderMatcher.applyDictionary();
        return Map.of("success", true, "changed", changed);
    }

    @PostMapping("/analyze")
    public Map<String, Object> analyze(@RequestBody AnalyzeRequest request) { return service.analyze(request.artist()); }

    @PostMapping("/analyze-batch")
    public List<Map<String, Object>> analyzeBatch(@RequestBody BatchAnalyzeRequest request) {
        return service.analyzeBatch(request == null ? List.of() : request.artists());
    }

    @PostMapping("/apply")
    public Map<String, Object> apply(@RequestBody ApplyRequest request) { return service.apply(request.artist(), request.gender()); }

    public record AnalyzeRequest(String artist) {}
    public record DictionaryImportRequest(List<DictionaryEntryRequest> entries) {}
    public record DictionaryEntryRequest(String displayName, String gender, List<String> aliases) {}
    public record BatchAnalyzeRequest(List<String> artists) {}
    public record ApplyRequest(String artist, String gender) {}
}
