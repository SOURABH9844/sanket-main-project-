package com.triage.sos.scanner;

import android.graphics.ImageFormat;
import android.media.Image;

import java.nio.ByteBuffer;

/**
 * NativeImagePreprocessor
 *
 * Java-side bridge to the C++ preprocessing engine (snake_classifier.cpp).
 * Two responsibilities are deliberately split by language:
 *
 *   - YUV_420_888 -> RGBA8888 conversion happens HERE in Java, using
 *     Android's own plane strides. This is not performance-critical enough
 *     to justify re-deriving Android's YUV<->RGB tables in native code, and
 *     doing it in Java keeps the JNI boundary crossed exactly once per frame.
 *
 *   - Resize (bilinear, to the model's input size) + normalization into the
 *     float32 tensor happens in native code (nativePreprocess), since that
 *     runs on every analyzed frame and benefits from avoiding JVM object
 *     churn / bounds-check overhead on a tight per-pixel loop.
 */
public final class NativeImagePreprocessor {

    static {
        System.loadLibrary("snake_classifier");
    }

    public static final int MODEL_INPUT_SIZE = 224;

    /** True for models trained with [-1,1] (MobileNet-style) input normalization. */
    private final boolean signedNormalization;

    public NativeImagePreprocessor(boolean signedNormalization) {
        this.signedNormalization = signedNormalization;
    }

    /**
     * Converts a CameraX YUV_420_888 Image into a normalized float32 tensor
     * ready for TFLite Interpreter.run(). Returns null if conversion or
     * native preprocessing fails (caller should skip the frame, not crash
     * the scan session).
     */
    public ByteBuffer preprocess(Image image) {
        if (image.getFormat() != ImageFormat.YUV_420_888) {
            throw new IllegalArgumentException("Expected YUV_420_888, got format " + image.getFormat());
        }

        byte[] rgba = toRgba(image);
        int width = image.getWidth();
        int height = image.getHeight();

        ByteBuffer outputBuffer = ByteBuffer.allocateDirect(
                MODEL_INPUT_SIZE * MODEL_INPUT_SIZE * 3 * 4); // float32, 3 channels
        outputBuffer.order(java.nio.ByteOrder.nativeOrder());

        boolean ok = nativePreprocess(rgba, width, height, MODEL_INPUT_SIZE,
                signedNormalization, outputBuffer);

        if (!ok) return null;
        outputBuffer.rewind();
        return outputBuffer;
    }

    /**
     * Standard YUV_420_888 -> RGBA8888 conversion using the ITU-R BT.601
     * full-range coefficients (matches what CameraX/Camera2 emit on most
     * devices closely enough for classification purposes; this is not a
     * broadcast-quality color pipeline).
     */
    private byte[] toRgba(Image image) {
        int width = image.getWidth();
        int height = image.getHeight();

        Image.Plane yPlane = image.getPlanes()[0];
        Image.Plane uPlane = image.getPlanes()[1];
        Image.Plane vPlane = image.getPlanes()[2];

        ByteBuffer yBuffer = yPlane.getBuffer();
        ByteBuffer uBuffer = uPlane.getBuffer();
        ByteBuffer vBuffer = vPlane.getBuffer();

        int yRowStride = yPlane.getRowStride();
        int uvRowStride = uPlane.getRowStride();
        int uvPixelStride = uPlane.getPixelStride();

        byte[] rgba = new byte[width * height * 4];

        for (int row = 0; row < height; row++) {
            int yRowStart = row * yRowStride;
            int uvRow = row / 2;
            int uvRowStart = uvRow * uvRowStride;

            for (int col = 0; col < width; col++) {
                int yIndex = yRowStart + col;
                int uvCol = col / 2;
                int uvIndex = uvRowStart + uvCol * uvPixelStride;

                int y = yBuffer.get(yIndex) & 0xFF;
                int u = (uBuffer.get(uvIndex) & 0xFF) - 128;
                int v = (vBuffer.get(uvIndex) & 0xFF) - 128;

                int r = clamp(y + (int) (1.370705f * v));
                int g = clamp(y - (int) (0.337633f * u) - (int) (0.698001f * v));
                int b = clamp(y + (int) (1.732446f * u));

                int outIdx = (row * width + col) * 4;
                rgba[outIdx] = (byte) r;
                rgba[outIdx + 1] = (byte) g;
                rgba[outIdx + 2] = (byte) b;
                rgba[outIdx + 3] = (byte) 0xFF;
            }
        }
        return rgba;
    }

    private static int clamp(int v) {
        return Math.max(0, Math.min(255, v));
    }

    private native boolean nativePreprocess(byte[] rgbaBytes, int srcWidth, int srcHeight,
                                             int targetSize, boolean signedNormalization,
                                             ByteBuffer outputBuffer);
}
