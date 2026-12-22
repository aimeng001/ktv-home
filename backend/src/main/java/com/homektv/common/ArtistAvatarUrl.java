package com.homektv.common;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** Builds a stable server-local avatar URL from the first real artist credit. */
public final class ArtistAvatarUrl {
    private ArtistAvatarUrl() {}

    public static String primaryArtistKey(String credit) {
        return ArtistCreditParser.parse(credit).stream()
                .filter(name -> !ArtistKindClassifier.isPlaceholder(name))
                .map(ArtistCreditParser::key)
                .filter(key -> !key.isBlank())
                .findFirst()
                .orElse(null);
    }

    public static String forKey(String artistKey) {
        if (artistKey == null || artistKey.isBlank()) {
            return null;
        }
        return "/api/artists/avatar?key=" + URLEncoder.encode(artistKey, StandardCharsets.UTF_8);
    }

    public static String forKey(String artistKey, String version) {
        String base = forKey(artistKey);
        if (base == null || version == null || version.isBlank()) {
            return base;
        }
        return base + "&v=" + URLEncoder.encode(version.trim(), StandardCharsets.UTF_8);
    }

    /** Computes a compact deterministic cache-busting token for an avatar asset path and crop version. */
    public static String versionToken(String avatarPath, int cropVersion) {
        if (avatarPath == null || avatarPath.isBlank()) {
            return null;
        }
        int hash = 31 * avatarPath.hashCode() + cropVersion;
        return Integer.toUnsignedString(hash, 36);
    }

    public static String forCredit(String credit) {
        return forKey(primaryArtistKey(credit));
    }

    /** Returns an avatar endpoint only when the profile has a cached file. */
    public static String forCachedKey(String artistKey, String avatarPath) {
        if (artistKey == null || artistKey.isBlank() || avatarPath == null || avatarPath.isBlank()) {
            return null;
        }
        return forKey(artistKey);
    }
}
