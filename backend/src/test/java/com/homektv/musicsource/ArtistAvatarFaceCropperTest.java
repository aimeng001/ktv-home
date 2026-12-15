package com.homektv.musicsource;

import com.homektv.musicsource.ArtistAvatarFaceCropper.CropRect;
import com.homektv.musicsource.ArtistAvatarFaceDetector.DetectionResult;
import com.homektv.musicsource.ArtistAvatarFaceDetector.FaceBox;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ArtistAvatarFaceCropperTest {

    @Test
    void singleOffCenterPortraitZoomsAndCentersOnFace() {
        BufferedImage image = new BufferedImage(121, 176, BufferedImage.TYPE_INT_RGB);
        FaceBox face = new FaceBox(
                15.69, 29.64, 75.13, 103.55,
                38.0, 68.0, 68.0, 66.0,
                53.0, 91.0, 41.0, 112.0, 66.0, 110.0,
                0.9312);
        ArtistAvatarFaceCropper cropper = new ArtistAvatarFaceCropper(bytes ->
                new DetectionResult(true, 121, 176, List.of(face), null));

        CropRect rect = cropper.computeCrop(image, new byte[]{1, 2, 3});

        assertThat(rect.faceDetected()).isTrue();
        assertThat(rect.side()).isBetween(96, 121);
        double eyeMidX = face.eyeMidX();
        double eyeMidY = face.eyeMidY();
        assertThat(eyeMidX).isBetween((double) rect.x(), (double) (rect.x() + rect.side()));
        assertThat(eyeMidY).isBetween((double) rect.y(), (double) (rect.y() + rect.side()));
        double relY = (eyeMidY - rect.y()) / rect.side();
        assertThat(relY).isBetween(0.25d, 0.60d);
    }

    @Test
    void wideImageSingleOffCenterFaceCentersHorizontally() {
        BufferedImage image = new BufferedImage(800, 400, BufferedImage.TYPE_INT_RGB);
        FaceBox rightSideFace = new FaceBox(
                600, 60, 120, 150,
                635, 115, 685, 115,
                660, 150, 640, 180, 680, 180,
                0.91);
        ArtistAvatarFaceCropper cropper = new ArtistAvatarFaceCropper(bytes ->
                new DetectionResult(true, 800, 400, List.of(rightSideFace), null));

        CropRect rect = cropper.computeCrop(image, new byte[]{1});

        assertThat(rect.faceDetected()).isTrue();
        assertThat(rect.side()).isLessThanOrEqualTo(400);
        assertThat(rect.x()).isGreaterThan(400);
        assertThat(rightSideFace.centerX()).isBetween((double) rect.x(), (double) (rect.x() + rect.side()));
    }

    @Test
    void multiFaceGroupUsesUnionOfMainFacesAndIgnoresTinyBackgroundFace() {
        BufferedImage image = new BufferedImage(600, 400, BufferedImage.TYPE_INT_RGB);
        FaceBox memberLeft = new FaceBox(140, 80, 90, 110, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0.92);
        FaceBox memberRight = new FaceBox(320, 90, 95, 115, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0.89);
        FaceBox tinyBgFace = new FaceBox(10, 10, 20, 20, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0.65);

        ArtistAvatarFaceCropper cropper = new ArtistAvatarFaceCropper(bytes ->
                new DetectionResult(true, 600, 400, List.of(memberLeft, memberRight, tinyBgFace), null));

        CropRect rect = cropper.computeCrop(image, new byte[]{1});

        assertThat(rect.faceDetected()).isTrue();
        assertThat(rect.x()).isLessThanOrEqualTo(140);
        assertThat(rect.x() + rect.side()).isGreaterThanOrEqualTo(415);
        assertThat(rect.x()).isGreaterThan(35);
    }

    @Test
    void noFaceTrimsSolidWhiteBordersAndAppliesPortraitTopBias() {
        BufferedImage image = new BufferedImage(300, 400, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 300, 400);
        g.setColor(new Color(45, 90, 150));
        g.fillRect(30, 30, 240, 340);
        g.dispose();

        ArtistAvatarFaceCropper cropper = new ArtistAvatarFaceCropper(bytes ->
                new DetectionResult(true, 300, 400, List.of(), null));

        CropRect rect = cropper.computeCrop(image, new byte[]{1});

        assertThat(rect.faceDetected()).isFalse();
        assertThat(rect.x()).isEqualTo(30);
        assertThat(rect.side()).isEqualTo(240);
        // 30 + round((340 - 240) * 0.18) = 48
        assertThat(rect.y()).isEqualTo(48);
    }

    @Test
    void detectionDimensionMismatchRescalesFaceCoordinates() {
        BufferedImage image = new BufferedImage(400, 600, BufferedImage.TYPE_INT_RGB);
        // Reported on 200x300 detection coordinate space -> 2x rescale to 400x600.
        FaceBox scaledInput = new FaceBox(
                100, 50, 40, 50,
                112, 68, 128, 68,
                0, 0, 0, 0, 0, 0,
                0.90);
        ArtistAvatarFaceCropper cropper = new ArtistAvatarFaceCropper(bytes ->
                new DetectionResult(true, 200, 300, List.of(scaledInput), null));

        CropRect rect = cropper.computeCrop(image, new byte[]{1});

        assertThat(rect.faceDetected()).isTrue();
        double expectedCenterX = 240.0;
        assertThat(expectedCenterX).isBetween((double) rect.x(), (double) (rect.x() + rect.side()));
        assertThat(rect.x() + rect.side() / 2.0d).isBetween(200.0d, 280.0d);
    }
}
