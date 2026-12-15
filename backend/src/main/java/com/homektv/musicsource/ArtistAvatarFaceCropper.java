package com.homektv.musicsource;

import com.homektv.musicsource.ArtistAvatarFaceDetector.DetectionResult;
import com.homektv.musicsource.ArtistAvatarFaceDetector.FaceBox;

import java.awt.image.BufferedImage;
import java.util.Comparator;
import java.util.List;

/**
 * Computes 1:1 circular-friendly square crop windows centered on detected faces,
 * with solid-border trimming and top-biased fallback when no face is found.
 */
final class ArtistAvatarFaceCropper {

    static final int MIN_ZOOM_CROP_SIDE = 96;
    static final int MIN_FLOOR_SIDE = 64;
    private static final double MIN_FACE_SCORE = 0.55d;
    private static final double GROUP_MAIN_FACE_SCORE = 0.58d;
    private static final double GROUP_MIN_HEIGHT_RATIO = 0.40d;

    record CropRect(int x, int y, int side, boolean faceDetected) {}

    private final ArtistAvatarFaceDetector detector;

    ArtistAvatarFaceCropper(ArtistAvatarFaceDetector detector) {
        this.detector = detector;
    }

    CropRect computeCrop(BufferedImage image, byte[] encodedBytes) {
        if (image == null) {
            throw new IllegalArgumentException("image must not be null");
        }
        int width = image.getWidth();
        int height = image.getHeight();
        DetectionResult detection = (detector != null && encodedBytes != null && encodedBytes.length > 0)
                ? detector.detect(encodedBytes)
                : DetectionResult.unavailable("no_detector");
        return computeCrop(image, detection);
    }

    CropRect computeCrop(BufferedImage image, DetectionResult detection) {
        int imgW = image.getWidth();
        int imgH = image.getHeight();
        double scaleX = (detection != null && detection.width() > 0 && detection.width() != imgW)
                ? (double) imgW / detection.width() : 1.0d;
        double scaleY = (detection != null && detection.height() > 0 && detection.height() != imgH)
                ? (double) imgH / detection.height() : 1.0d;
        List<FaceBox> validFaces = detection == null ? List.of() : detection.safeFaces().stream()
                .filter(f -> f != null && f.score() >= MIN_FACE_SCORE && f.w() > 2.0d && f.h() > 2.0d)
                .map(f -> scaleFace(f, scaleX, scaleY))
                .filter(f -> f.x() + f.w() > 0 && f.y() + f.h() > 0 && f.x() < imgW && f.y() < imgH)
                .sorted(Comparator.comparingDouble((FaceBox f) -> f.w() * f.h()).reversed())
                .toList();

        if (!validFaces.isEmpty()) {
            return cropForFaces(imgW, imgH, validFaces);
        }
        return cropFallbackWithoutFace(image);
    }

    private static FaceBox scaleFace(FaceBox f, double sx, double sy) {
        if (sx == 1.0d && sy == 1.0d) return f;
        return new FaceBox(
                f.x() * sx, f.y() * sy, f.w() * sx, f.h() * sy,
                f.reX() * sx, f.reY() * sy, f.leX() * sx, f.leY() * sy,
                f.ntX() * sx, f.ntY() * sy, f.rcmX() * sx, f.rcmY() * sy,
                f.lcmX() * sx, f.lcmY() * sy, f.score());
    }

    static CropRect cropForFaces(int imgW, int imgH, List<FaceBox> orderedFaces) {
        FaceBox primary = orderedFaces.get(0);
        double maxFaceH = primary.h();
        List<FaceBox> mainFaces = orderedFaces.stream()
                .filter(f -> f == primary || (f.score() >= GROUP_MAIN_FACE_SCORE && f.h() >= maxFaceH * GROUP_MIN_HEIGHT_RATIO))
                .toList();

        int maxSquare = Math.min(imgW, imgH);
        int safeMinSide = Math.min(maxSquare, Math.max(MIN_FLOOR_SIDE, MIN_ZOOM_CROP_SIDE));

        if (mainFaces.size() == 1) {
            // Single-person framing: blend box center & eye midpoint horizontally,
            // protect crown/hairline headroom (~0.24 * fh) and chin margin inside a circle.
            double anchorX = primary.centerX() * 0.65d + primary.eyeMidX() * 0.35d;
            double crownY = primary.y() - primary.h() * 0.24d;
            double chinY = primary.y() + primary.h() * 1.12d;
            double headCenterY = (crownY + chinY) / 2.0d;
            double eyeBiasY = primary.eyeMidY() + primary.h() * 0.08d;
            double anchorY = headCenterY * 0.70d + eyeBiasY * 0.30d;

            double desiredSide = Math.max(primary.h() * 1.65d, primary.w() * 1.85d);
            // Never shrink tight portraits smaller than full head+hair height unless limited by image short side.
            double minFacePreserveSide = Math.max(safeMinSide, primary.h() * 1.48d);
            int side = clampInt((int) Math.round(Math.max(desiredSide, minFacePreserveSide)), safeMinSide, maxSquare);

            int cropX = clampInt((int) Math.round(anchorX - side / 2.0d), 0, imgW - side);
            int cropY = clampInt((int) Math.round(anchorY - side * 0.49d), 0, imgH - side);
            return new CropRect(cropX, cropY, side, true);
        }

        // Group / duo framing: union bounding box of main faces.
        double minX = Double.POSITIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        double avgFaceH = 0d;
        for (FaceBox f : mainFaces) {
            minX = Math.min(minX, f.x());
            minY = Math.min(minY, f.y());
            maxX = Math.max(maxX, f.x() + f.w());
            maxY = Math.max(maxY, f.y() + f.h());
            avgFaceH += f.h();
        }
        avgFaceH /= mainFaces.size();

        double unionW = Math.max(1.0d, maxX - minX);
        double unionH = Math.max(1.0d, maxY - minY);
        double desiredSide = Math.max(
                Math.max(unionW * 1.42d, unionH * 1.65d),
                maxFaceH * 1.75d);
        int side = clampInt((int) Math.round(desiredSide), safeMinSide, maxSquare);

        double anchorX = (minX + maxX) / 2.0d;
        double protectedTop = minY - avgFaceH * 0.20d;
        double protectedBottom = maxY + avgFaceH * 0.14d;
        double anchorY = (protectedTop + protectedBottom) / 2.0d;

        int cropX = clampInt((int) Math.round(anchorX - side / 2.0d), 0, imgW - side);
        int cropY = clampInt((int) Math.round(anchorY - side * 0.50d), 0, imgH - side);
        return new CropRect(cropX, cropY, side, true);
    }

    static CropRect cropFallbackWithoutFace(BufferedImage image) {
        int imgW = image.getWidth();
        int imgH = image.getHeight();
        int[] content = trimUniformBorders(image);
        int cx = content[0];
        int cy = content[1];
        int cw = content[2];
        int ch = content[3];

        int side = Math.min(cw, ch);
        if (side < Math.min(MIN_FLOOR_SIDE, Math.min(imgW, imgH))) {
            cx = 0;
            cy = 0;
            cw = imgW;
            ch = imgH;
            side = Math.min(imgW, imgH);
        }

        int cropX;
        int cropY;
        if (ch > cw) {
            cropX = cx;
            // Portrait bias (~18% from top) preserves heads even when detector misses back/profile shots.
            cropY = cy + (int) Math.round((ch - side) * 0.18d);
        } else if (cw > ch) {
            cropX = cx + (cw - side) / 2;
            cropY = cy;
        } else {
            cropX = cx;
            cropY = cy;
        }
        cropX = clampInt(cropX, 0, Math.max(0, imgW - side));
        cropY = clampInt(cropY, 0, Math.max(0, imgH - side));
        return new CropRect(cropX, cropY, side, false);
    }

    private static int[] trimUniformBorders(BufferedImage image) {
        int w = image.getWidth();
        int h = image.getHeight();
        if (w < 48 || h < 48) {
            return new int[]{0, 0, w, h};
        }
        int cornerRgb = image.getRGB(0, 0);
        if (!isLikelyFlatMarginColor(cornerRgb)) {
            return new int[]{0, 0, w, h};
        }

        int maxTrimX = (int) (w * 0.28d);
        int maxTrimY = (int) (h * 0.28d);

        int top = 0;
        while (top < maxTrimY && isRowUniform(image, top, w, cornerRgb)) top++;
        int bottom = h - 1;
        while (bottom > h - 1 - maxTrimY && bottom > top + 32 && isRowUniform(image, bottom, w, cornerRgb)) bottom--;
        int left = 0;
        while (left < maxTrimX && isColUniform(image, left, top, bottom, cornerRgb)) left++;
        int right = w - 1;
        while (right > w - 1 - maxTrimX && right > left + 32 && isColUniform(image, right, top, bottom, cornerRgb)) right--;

        int cw = right - left + 1;
        int ch = bottom - top + 1;
        if (cw < Math.max(48, w / 2) || ch < Math.max(48, h / 2)) {
            return new int[]{0, 0, w, h};
        }
        return new int[]{left, top, cw, ch};
    }

    private static boolean isLikelyFlatMarginColor(int rgb) {
        int r = (rgb >>> 16) & 0xff;
        int g = (rgb >>> 8) & 0xff;
        int b = rgb & 0xff;
        int lum = (r * 299 + g * 587 + b * 114) / 1000;
        int chroma = Math.max(Math.abs(r - g), Math.max(Math.abs(g - b), Math.abs(r - b)));
        return chroma <= 18 && (lum <= 24 || lum >= 232);
    }

    private static boolean isRowUniform(BufferedImage image, int y, int width, int refRgb) {
        int step = Math.max(1, width / 24);
        for (int x = 0; x < width; x += step) {
            if (colorDistance(image.getRGB(x, y), refRgb) > 22) return false;
        }
        return true;
    }

    private static boolean isColUniform(BufferedImage image, int x, int top, int bottom, int refRgb) {
        int span = bottom - top + 1;
        int step = Math.max(1, span / 24);
        for (int y = top; y <= bottom; y += step) {
            if (colorDistance(image.getRGB(x, y), refRgb) > 22) return false;
        }
        return true;
    }

    private static int colorDistance(int rgbA, int rgbB) {
        int dr = Math.abs(((rgbA >>> 16) & 0xff) - ((rgbB >>> 16) & 0xff));
        int dg = Math.abs(((rgbA >>> 8) & 0xff) - ((rgbB >>> 8) & 0xff));
        int db = Math.abs((rgbA & 0xff) - (rgbB & 0xff));
        return Math.max(dr, Math.max(dg, db));
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
