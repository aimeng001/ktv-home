package com.homektv.musicsource;

import com.homektv.common.ApiException;
import com.homektv.resource.ResourceBudget;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@Component
public class CoverImageNormalizer {

    private static final Logger log = LoggerFactory.getLogger(CoverImageNormalizer.class);

    @FunctionalInterface
    interface ProcessLauncher {
        Process start(List<String> command) throws IOException;
    }
    private static final int MAX_DIMENSION = 2_048;
    static final int AVATAR_MAX_DIMENSION = 384;
    private static final int AVATAR_FALLBACK_MIN_DIMENSION = 120;
    private static final int AVATAR_SMALL_UPSCALE_CAP = 144;
    private static final int MAX_SOURCE_DIMENSION = 4_096;
    private static final long MAX_PIXELS = 2_048L * 2_048L;
    private static final long MAX_SOURCE_PIXELS = 4_096L * 4_096L;
    static final int MAX_INPUT_BYTES = 10 * 1024 * 1024;
    private static final int MAX_OUTPUT_BYTES = 10 * 1024 * 1024;
    private static final long CONVERT_TIMEOUT_SECONDS = 20;

    private final String ffmpegPath;
    private final ProcessLauncher processLauncher;
    private final Semaphore decodePermits;
    private volatile ResourceBudget resourceBudget;
    private final ArtistAvatarFaceDetector ownedFaceDetector;
    private final ArtistAvatarFaceCropper faceCropper;
    private final Path extractedVisionDir;

    @Autowired
    public CoverImageNormalizer(@Value("${app.transcode.ffmpeg-path:ffmpeg}") String ffmpegPath) {
        this(ffmpegPath, CoverImageNormalizer::startProcess, new Semaphore(2, true), null, null);
    }

    @Autowired(required = false)
    void setResourceBudget(ResourceBudget resourceBudget) {
        this.resourceBudget = resourceBudget;
    }

    public CoverImageNormalizer(String ffmpegPath, ResourceBudget resourceBudget) {
        this(ffmpegPath, CoverImageNormalizer::startProcess, new Semaphore(2, true), resourceBudget, null);
    }

    public CoverImageNormalizer(ArtistAvatarFaceDetector customFaceDetector) {
        this("ffmpeg", CoverImageNormalizer::startProcess, new Semaphore(2, true), null, customFaceDetector);
    }

    CoverImageNormalizer(String ffmpegPath, ProcessLauncher processLauncher) {
        this(ffmpegPath, processLauncher, new Semaphore(2, true), null, null);
    }

    CoverImageNormalizer(String ffmpegPath, ProcessLauncher processLauncher,
                         Semaphore decodePermits) {
        this(ffmpegPath, processLauncher, decodePermits, null, null);
    }

    CoverImageNormalizer(String ffmpegPath, ProcessLauncher processLauncher,
                         Semaphore decodePermits, ResourceBudget resourceBudget) {
        this(ffmpegPath, processLauncher, decodePermits, resourceBudget, null);
    }

    CoverImageNormalizer(String ffmpegPath, ProcessLauncher processLauncher,
                         Semaphore decodePermits, ResourceBudget resourceBudget,
                         ArtistAvatarFaceDetector customFaceDetector) {
        this.ffmpegPath = ffmpegPath;
        this.processLauncher = processLauncher;
        this.decodePermits = Objects.requireNonNull(decodePermits, "decodePermits");
        this.resourceBudget = resourceBudget;
        if (customFaceDetector != null) {
            this.extractedVisionDir = null;
            this.ownedFaceDetector = null;
            this.faceCropper = new ArtistAvatarFaceCropper(customFaceDetector);
        } else {
            VisionAssets assets = resolveVisionAssets();
            this.extractedVisionDir = assets.tempDir();
            if (assets.scriptPath() != null && assets.modelPath() != null) {
                this.ownedFaceDetector = new ArtistAvatarFaceDetector.PythonYuNetFaceDetector(
                        assets.scriptPath(), assets.modelPath(), null);
            } else {
                this.ownedFaceDetector = null;
            }
            this.faceCropper = new ArtistAvatarFaceCropper(this.ownedFaceDetector);
        }
    }

    @PreDestroy
    void shutdown() {
        if (ownedFaceDetector != null) {
            ownedFaceDetector.close();
        }
        if (extractedVisionDir != null) {
            deleteQuietly(extractedVisionDir.resolve("avatar_face_crop.py"));
            deleteQuietly(extractedVisionDir.resolve("face_detection_yunet_2023mar.onnx"));
            deleteQuietly(extractedVisionDir);
        }
    }

    public byte[] normalize(byte[] source) {
        if (!decodePermits.tryAcquire()) {
            throw new ApiException("IMAGE_BUSY", "封面处理繁忙，请稍后重试");
        }
        try {
            if (source == null || source.length == 0 || source.length > MAX_INPUT_BYTES) {
                throw invalid("原始封面无效或过大");
            }
            BufferedImage image = decode(source);
            if (image != null) {
                try {
                    return encodeJpeg(image);
                } finally {
                    image.flush();
                }
            }
            if (!hasSupportedFallbackImageMagic(source)) {
                throw invalid("原始封面不是受支持的图片格式");
            }
            return convertWithFfmpeg(source);
        } finally {
            decodePermits.release();
        }
    }

    /**
     * Normalizes an artist avatar into a 1:1 face-centered JPEG (max 384x384).
     * Song/playlist/standby covers continue to use {@link #normalize(byte[])} at 2048px max.
     */
    public byte[] normalizeAvatar(byte[] source) {
        if (!decodePermits.tryAcquire()) {
            throw new ApiException("IMAGE_BUSY", "封面处理繁忙，请稍后重试");
        }
        try {
            if (source == null || source.length == 0 || source.length > MAX_INPUT_BYTES) {
                throw invalid("原始头像无效或过大");
            }
            byte[] detectorBytes = source;
            BufferedImage image = decode(source);
            if (image == null) {
                if (!hasSupportedFallbackImageMagic(source)) {
                    throw invalid("原始头像不是受支持的图片格式");
                }
                detectorBytes = convertWithFfmpeg(source, 1024);
                image = decode(detectorBytes);
                if (image == null) {
                    throw invalid("转换后的头像不是有效图片");
                }
            }
            try {
                ArtistAvatarFaceCropper.CropRect crop = faceCropper.computeCrop(image, detectorBytes);
                int origMin = Math.min(image.getWidth(), image.getHeight());
                int cropSide = Math.max(1, crop.side());
                int targetSide;
                if (cropSide > AVATAR_MAX_DIMENSION) {
                    targetSide = AVATAR_MAX_DIMENSION;
                } else if (cropSide < AVATAR_FALLBACK_MIN_DIMENSION && origMin >= AVATAR_FALLBACK_MIN_DIMENSION) {
                    targetSide = Math.min(origMin, AVATAR_SMALL_UPSCALE_CAP);
                } else {
                    targetSide = cropSide;
                }
                BufferedImage cropped = image.getSubimage(crop.x(), crop.y(), cropSide, cropSide);
                BufferedImage squared = resizeSquareRgb(cropped, targetSide);
                try {
                    return encodeJpegWithQuality(squared, 0.90f);
                } finally {
                    squared.flush();
                }
            } finally {
                image.flush();
            }
        } finally {
            decodePermits.release();
        }
    }

    private byte[] convertWithFfmpeg(byte[] source) {
        byte[] converted = convertWithFfmpeg(source, MAX_DIMENSION);
        BufferedImage image = decode(converted);
        if (image == null) throw invalid("转换后的封面不是有效图片");
        try {
            return encodeJpeg(image);
        } finally {
            image.flush();
        }
    }

    private byte[] convertWithFfmpeg(byte[] source, int maxScaleDimension) {
        ResourceBudget.Permit budgetPermit = null;
        if (resourceBudget != null) {
            budgetPermit = resourceBudget.tryAcquireProbe(java.time.Duration.ofMillis(500))
                    .orElseThrow(() -> new ApiException("IMAGE_BUSY", "媒体处理繁忙，请稍后重试"));
        }
        Path input = null;
        Path output = null;
        Process process = null;
        try {
            input = Files.createTempFile("home-ktv-cover-", ".image");
            output = Files.createTempFile("home-ktv-cover-", ".jpg");
            Files.write(input, source);
            String scaleExpr = "scale=" + maxScaleDimension + ":" + maxScaleDimension
                    + ":force_original_aspect_ratio=decrease";
            process = processLauncher.start(List.of(
                    ffmpegPath, "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
                    "-protocol_whitelist", "file",
                    "-i", input.toString(), "-frames:v", "1",
                    "-vf", scaleExpr,
                    "-q:v", "2", output.toString()));
            if (!process.waitFor(CONVERT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                destroyAndWait(process);
                throw invalid("封面格式转换超时");
            }
            if (process.exitValue() != 0 || !Files.isReadable(output)) {
                throw invalid("封面格式无法识别或转换");
            }
            long size = Files.size(output);
            if (size == 0 || size > MAX_OUTPUT_BYTES) throw invalid("转换后的封面无效或过大");
            return Files.readAllBytes(output);
        } catch (ApiException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            destroyAndWait(process);
            Thread.currentThread().interrupt();
            throw invalid("封面格式转换被中断");
        } catch (IOException ex) {
            throw invalid("封面格式无法识别或转换");
        } finally {
            if (process != null && process.isAlive()) destroyAndWait(process);
            deleteQuietly(input);
            deleteQuietly(output);
            if (budgetPermit != null) budgetPermit.close();
        }
    }

    private static void destroyAndWait(Process process) {
        if (process == null || !process.isAlive()) return;
        process.destroyForcibly();
        try {
            process.waitFor(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static Process startProcess(List<String> command) throws IOException {
        return new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
    }

    private static BufferedImage decode(byte[] bytes) {
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            if (input == null) return null;
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return null;
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int sourceWidth = reader.getWidth(0);
                int sourceHeight = reader.getHeight(0);
                validateSourceDimensions(sourceWidth, sourceHeight);
                int subsampling = scaleForPixelBudget(sourceWidth, sourceHeight);
                ImageReadParam readParam = reader.getDefaultReadParam();
                if (subsampling > 1) {
                    readParam.setSourceSubsampling(subsampling, subsampling, 0, 0);
                }
                BufferedImage image = reader.read(0, readParam);
                validateDimensions(image.getWidth(), image.getHeight());
                return image;
            } finally {
                reader.dispose();
            }
        } catch (ApiException ex) {
            throw ex;
        } catch (IOException | RuntimeException ex) {
            return null;
        }
    }

    private static byte[] encodeJpeg(BufferedImage source) {
        return encodeJpegWithQuality(source, 0.92f);
    }

    private static byte[] encodeJpegWithQuality(BufferedImage source, float quality) {
        validateDimensions(source.getWidth(), source.getHeight());
        BufferedImage rgb = source;
        try {
            if (source.getColorModel().hasAlpha() || source.getType() != BufferedImage.TYPE_INT_RGB) {
                rgb = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_RGB);
                int[] row = new int[source.getWidth()];
                for (int y = 0; y < source.getHeight(); y++) {
                    source.getRGB(0, y, source.getWidth(), 1, row, 0, source.getWidth());
                    for (int x = 0; x < row.length; x++) row[x] = flattenOnWhite(row[x]);
                    rgb.setRGB(0, y, source.getWidth(), 1, row, 0, source.getWidth());
                }
            }
            try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpg");
                if (!writers.hasNext()) {
                    if (!ImageIO.write(rgb, "jpg", output)) throw invalid("服务器不支持 JPEG 封面编码");
                } else {
                    ImageWriter writer = writers.next();
                    try (ImageOutputStream ios = ImageIO.createImageOutputStream(output)) {
                        writer.setOutput(ios);
                        ImageWriteParam param = writer.getDefaultWriteParam();
                        if (param.canWriteCompressed()) {
                            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                            param.setCompressionQuality(quality);
                        }
                        writer.write(null, new IIOImage(rgb, null, null), param);
                    } finally {
                        writer.dispose();
                    }
                }
                byte[] normalized = output.toByteArray();
                if (normalized.length == 0 || normalized.length > MAX_OUTPUT_BYTES) {
                    throw invalid("转换后的封面无效或过大");
                }
                return normalized;
            } catch (IOException ex) {
                throw invalid("封面转换失败");
            }
        } finally {
            if (rgb != source) rgb.flush();
        }
    }

    private static BufferedImage resizeSquareRgb(BufferedImage square, int targetSide) {
        int currentSide = square.getWidth();
        BufferedImage current = new BufferedImage(currentSide, square.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D initG = current.createGraphics();
        try {
            initG.setColor(Color.WHITE);
            initG.fillRect(0, 0, current.getWidth(), current.getHeight());
            initG.drawImage(square, 0, 0, null);
        } finally {
            initG.dispose();
        }
        if (currentSide == targetSide) {
            return current;
        }
        while (currentSide / 2 > targetSide) {
            int nextSide = Math.max(targetSide, currentSide / 2);
            BufferedImage step = drawScaledRgb(current, nextSide, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            current.flush();
            current = step;
            currentSide = nextSide;
        }
        if (currentSide != targetSide) {
            BufferedImage finalImg = drawScaledRgb(current, targetSide, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            current.flush();
            return finalImg;
        }
        return current;
    }

    private static BufferedImage drawScaledRgb(BufferedImage source, int side, Object interpolation) {
        BufferedImage dest = new BufferedImage(side, side, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = dest.createGraphics();
        try {
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, interpolation);
            g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.drawImage(source, 0, 0, side, side, null);
        } finally {
            g2.dispose();
        }
        return dest;
    }

    private record VisionAssets(Path tempDir, Path scriptPath, Path modelPath) {}

    private static VisionAssets resolveVisionAssets() {
        Path containerScript = Path.of("/app/vision/avatar_face_crop.py");
        Path containerModel = Path.of("/app/vision/face_detection_yunet_2023mar.onnx");
        if (Files.isReadable(containerScript) && Files.isReadable(containerModel)) {
            return new VisionAssets(null, containerScript, containerModel);
        }
        try (InputStream scriptIn = CoverImageNormalizer.class.getResourceAsStream("/vision/avatar_face_crop.py");
             InputStream modelIn = CoverImageNormalizer.class.getResourceAsStream("/vision/face_detection_yunet_2023mar.onnx")) {
            if (scriptIn == null || modelIn == null) {
                return new VisionAssets(null, null, null);
            }
            Path dir = Files.createTempDirectory("home-ktv-vision-");
            Path script = dir.resolve("avatar_face_crop.py");
            Path model = dir.resolve("face_detection_yunet_2023mar.onnx");
            Files.copy(scriptIn, script, StandardCopyOption.REPLACE_EXISTING);
            Files.copy(modelIn, model, StandardCopyOption.REPLACE_EXISTING);
            script.toFile().deleteOnExit();
            model.toFile().deleteOnExit();
            dir.toFile().deleteOnExit();
            return new VisionAssets(dir, script, model);
        } catch (IOException ex) {
            log.debug("未能解压内置视觉模型，将回退至纯 Java 裁剪：{}", ex.getMessage());
            return new VisionAssets(null, null, null);
        }
    }

    private static int flattenOnWhite(int argb) {
        int alpha = argb >>> 24;
        if (alpha == 255) return argb & 0x00ffffff;
        int red = (argb >>> 16) & 0xff;
        int green = (argb >>> 8) & 0xff;
        int blue = argb & 0xff;
        red = (red * alpha + 255 * (255 - alpha)) / 255;
        green = (green * alpha + 255 * (255 - alpha)) / 255;
        blue = (blue * alpha + 255 * (255 - alpha)) / 255;
        return (red << 16) | (green << 8) | blue;
    }

    private static void validateDimensions(int width, int height) {
        if (width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION
                || (long) width * height > MAX_PIXELS) {
            throw invalid("封面尺寸无效或过大");
        }
    }

    private static void validateSourceDimensions(int width, int height) {
        if (width <= 0 || height <= 0 || width > MAX_SOURCE_DIMENSION
                || height > MAX_SOURCE_DIMENSION
                || (long) width * height > MAX_SOURCE_PIXELS) {
            throw invalid("封面源尺寸无效或过大");
        }
    }

    private static int scaleForPixelBudget(int width, int height) {
        int scale = Math.max(1,
                (int) Math.ceil(Math.sqrt((double) width * height / MAX_PIXELS)));
        while ((width + scale - 1L) / scale > MAX_DIMENSION
                || (height + scale - 1L) / scale > MAX_DIMENSION) {
            scale++;
        }
        return scale;
    }

    private static void deleteQuietly(Path path) {
        if (path == null) return;
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
        }
    }

    static boolean hasSupportedFallbackImageMagic(byte[] bytes) {
        if (bytes == null || bytes.length < 4) return false;
        // WebP: RIFF....WEBP
        if (bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return true;
        }
        // AVIF / HEIF / HEIC: ....ftyp<brand>
        if (bytes.length >= 12 && bytes[4] == 'f' && bytes[5] == 't' && bytes[6] == 'y' && bytes[7] == 'p') {
            String brand = new String(bytes, 8, 4, java.nio.charset.StandardCharsets.US_ASCII);
            if (brand.equals("avif") || brand.equals("avis") || brand.equals("heic")
                    || brand.equals("heix") || brand.equals("hevc") || brand.equals("hevx")
                    || brand.equals("mif1") || brand.equals("msf1")) {
                return true;
            }
        }
        // JPEG / PNG / GIF / BMP / TIFF / ICO
        if ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF) return true;
        if (bytes.length >= 8 && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') {
            return true;
        }
        if (bytes.length >= 6 && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8') {
            return true;
        }
        if (bytes[0] == 'B' && bytes[1] == 'M') return true;
        if ((bytes[0] == 'I' && bytes[1] == 'I' && bytes[2] == 0x2A && bytes[3] == 0x00)
                || (bytes[0] == 'M' && bytes[1] == 'M' && bytes[2] == 0x00 && bytes[3] == 0x2A)) {
            return true;
        }
        return bytes[0] == 0x00 && bytes[1] == 0x00 && bytes[2] == 0x01 && bytes[3] == 0x00;
    }

    private static ApiException invalid(String message) {
        return new ApiException("EXTERNAL_COVER_INVALID", message);
    }
}
