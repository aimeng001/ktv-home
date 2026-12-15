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

/** Serves only application-owned cached artist avatars. */
@RestController
@RequestMapping("/api/artists")
public class ArtistAvatarController {
    private final ArtistProfileService profiles;
    private final AssetWriter assets;

    public ArtistAvatarController(ArtistProfileService profiles, AssetWriter assets) {
        this.profiles = profiles;
        this.assets = assets;
    }

    public ResponseEntity<Resource> avatar(String key) {
        return avatar(key, null);
    }

    @GetMapping("/avatar")
    public ResponseEntity<Resource> avatar(@RequestParam String key, WebRequest request) {
        ArtistProfileService.Profile profile = profiles.find(key).orElse(null);
        if (profile == null || profile.avatarPath() == null || profile.avatarPath().isBlank()) {
            return ResponseEntity.notFound().build();
        }
        Path file = assets.readableCachePath(profile.avatarPath()).orElse(null);
        if (file == null) {
            return ResponseEntity.notFound().build();
        }
        String etag = buildEtag(profile.avatarPath(), file);
        CacheControl cacheControl = CacheControl.noCache().cachePublic();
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
        try {
            String detected = Files.probeContentType(file);
            if (detected != null) return MediaType.parseMediaType(detected);
        } catch (Exception ignored) {}
        return MediaType.IMAGE_JPEG;
    }
}
