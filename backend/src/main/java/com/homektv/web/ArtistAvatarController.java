package com.homektv.web;

import com.homektv.library.AssetWriter;
import com.homektv.library.ArtistProfileService;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.WebRequest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Serves only application-owned cached artist avatars. */
@RestController
@RequestMapping("/api/artists")
public class ArtistAvatarController {
    private static final CacheControl IMMUTABLE_CACHE = CacheControl.maxAge(365, TimeUnit.DAYS).cachePublic().immutable();
    private static final CacheControl REVALIDATE_CACHE = CacheControl.noCache().cachePublic();

    private final ArtistProfileService profiles;
    private final AssetWriter assets;

    public ArtistAvatarController(ArtistProfileService profiles, AssetWriter assets) {
        this.profiles = profiles;
        this.assets = assets;
    }

    public ResponseEntity<Resource> avatar(String key) {
        return avatar(key, null, null);
    }

    public ResponseEntity<Resource> avatar(String key, WebRequest request) {
        return avatar(key, null, request);
    }

    @GetMapping("/avatar")
    public ResponseEntity<Resource> avatar(@RequestParam String key,
                                           @RequestParam(required = false) String v,
                                           WebRequest request) {
        ArtistProfileService.Profile profile = profiles.find(key).orElse(null);
        if (profile == null || profile.avatarPath() == null || profile.avatarPath().isBlank()) {
            return ResponseEntity.notFound().build();
        }
        Path file = assets.readableCachePath(profile.avatarPath()).orElse(null);
        if (file == null) {
            return ResponseEntity.notFound().build();
        }
        String etag = buildEtag(profile.avatarPath(), file);
        boolean versioned = v != null && !v.isBlank();
        CacheControl cacheControl = versioned ? IMMUTABLE_CACHE : REVALIDATE_CACHE;
        if (request != null && request.checkNotModified(etag)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .eTag(etag)
                    .cacheControl(cacheControl)
                    .build();
        }
        MediaType mediaType = mediaType(file);
        return ResponseEntity.ok()
                .contentType(mediaType)
                .eTag(etag)
                .cacheControl(cacheControl)
                .body(new FileSystemResource(file));
    }

    private String buildEtag(String avatarPath, Path file) {
        long size = 0L;
        long mtime = 0L;
        try {
            size = Files.size(file);
            mtime = Files.getLastModifiedTime(file).toMillis();
        } catch (IOException ignored) {
            // Fall back to avatar path hash if stat fails concurrently.
        }
        String hash = Integer.toUnsignedString(avatarPath.hashCode(), 16);
        return "\"av-" + size + "-" + mtime + "-" + hash + "\"";
    }

    private static MediaType mediaType(Path file) {
        String name = file.getFileName() == null ? "" : file.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1) : "";
        return switch (ext) {
            case "png" -> MediaType.IMAGE_PNG;
            case "webp" -> MediaType.parseMediaType("image/webp");
            case "gif" -> MediaType.IMAGE_GIF;
            case "bmp" -> MediaType.parseMediaType("image/bmp");
            case "svg" -> MediaType.parseMediaType("image/svg+xml");
            case "jpg", "jpeg" -> MediaType.IMAGE_JPEG;
            default -> MediaType.IMAGE_JPEG;
        };
    }
}
