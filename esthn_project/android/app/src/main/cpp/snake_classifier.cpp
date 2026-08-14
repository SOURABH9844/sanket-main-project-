/*
 * snake_classifier.cpp
 *
 * Implementation of the native image preprocessing pipeline described in
 * snake_classifier.h:
 *   1. Read RGBA8888 pixel data handed over from Java (already converted
 *      from the CameraX ImageProxy YUV_420_888 planes on the Java side via
 *      NativeImagePreprocessor.toRgba(), since that conversion is a cheap
 *      well-understood operation and keeping it in Java avoids duplicating
 *      Android's own YUV<->RGB color tables here).
 *   2. Bilinear-resize to targetSize x targetSize (the model's expected
 *      input, 224x224 for the current MobileNetV3-based snake classifier).
 *   3. Normalize into a float32 tensor, written straight into a direct
 *      ByteBuffer so the Java-side TFLite Interpreter can consume it with
 *      zero extra copies.
 *
 * No dynamic allocation on the hot path beyond what's already provided by
 * the caller — everything is written directly into the caller's buffer.
 */

#include "snake_classifier.h"

#include <algorithm>
#include <android/log.h>
#include <cmath>
#include <vector>

#define LOG_TAG "SnakeClassifierNative"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct Rgba8 {
    uint8_t r, g, b, a;
};

inline Rgba8 samplePixel(const uint8_t *src, int width, int height, int x, int y) {
    x = std::min(std::max(x, 0), width - 1);
    y = std::min(std::max(y, 0), height - 1);
    const uint8_t *p = src + (static_cast<size_t>(y) * width + x) * 4;
    return Rgba8{p[0], p[1], p[2], p[3]};
}

/**
 * Bilinear sample of the source image at floating point coordinates
 * (srcX, srcY), returning interpolated R, G, B channels (alpha dropped —
 * the classifier tensor is 3-channel).
 */
inline void bilinearSample(const uint8_t *src, int srcWidth, int srcHeight,
                            float srcX, float srcY,
                            float &outR, float &outG, float &outB) {
    int x0 = static_cast<int>(std::floor(srcX));
    int y0 = static_cast<int>(std::floor(srcY));
    int x1 = x0 + 1;
    int y1 = y0 + 1;

    float dx = srcX - static_cast<float>(x0);
    float dy = srcY - static_cast<float>(y0);

    Rgba8 p00 = samplePixel(src, srcWidth, srcHeight, x0, y0);
    Rgba8 p10 = samplePixel(src, srcWidth, srcHeight, x1, y0);
    Rgba8 p01 = samplePixel(src, srcWidth, srcHeight, x0, y1);
    Rgba8 p11 = samplePixel(src, srcWidth, srcHeight, x1, y1);

    auto lerp = [](float a, float b, float t) { return a + (b - a) * t; };

    float top_r = lerp(p00.r, p10.r, dx);
    float bot_r = lerp(p01.r, p11.r, dx);
    outR = lerp(top_r, bot_r, dy);

    float top_g = lerp(p00.g, p10.g, dx);
    float bot_g = lerp(p01.g, p11.g, dx);
    outG = lerp(top_g, bot_g, dy);

    float top_b = lerp(p00.b, p10.b, dx);
    float bot_b = lerp(p01.b, p11.b, dx);
    outB = lerp(top_b, bot_b, dy);
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_triage_sos_scanner_NativeImagePreprocessor_nativePreprocess(
        JNIEnv *env,
        jobject /*thiz*/,
        jbyteArray rgbaBytes,
        jint srcWidth,
        jint srcHeight,
        jint targetSize,
        jboolean signedNormalization,
        jobject outputBuffer) {

    if (srcWidth <= 0 || srcHeight <= 0 || targetSize <= 0) {
        LOGE("Invalid dimensions: src=%dx%d target=%d", srcWidth, srcHeight, targetSize);
        return JNI_FALSE;
    }

    jsize expectedSrcLen = static_cast<jsize>(srcWidth) * srcHeight * 4;
    jsize actualSrcLen = env->GetArrayLength(rgbaBytes);
    if (actualSrcLen < expectedSrcLen) {
        LOGE("Source buffer too small: got %d, expected %d", actualSrcLen, expectedSrcLen);
        return JNI_FALSE;
    }

    float *out = static_cast<float *>(env->GetDirectBufferAddress(outputBuffer));
    jlong outCapacity = env->GetDirectBufferCapacity(outputBuffer);
    jlong expectedOutBytes = static_cast<jlong>(targetSize) * targetSize * 3 * sizeof(float);
    if (out == nullptr || outCapacity < expectedOutBytes) {
        LOGE("Output buffer invalid or too small (capacity=%lld, need=%lld)",
             static_cast<long long>(outCapacity), static_cast<long long>(expectedOutBytes));
        return JNI_FALSE;
    }

    jbyte *srcBytes = env->GetByteArrayElements(rgbaBytes, nullptr);
    if (srcBytes == nullptr) {
        LOGE("Failed to pin source byte array");
        return JNI_FALSE;
    }
    const uint8_t *src = reinterpret_cast<const uint8_t *>(srcBytes);

    // Scale factors map destination pixel centers back into source space.
    const float scaleX = static_cast<float>(srcWidth) / static_cast<float>(targetSize);
    const float scaleY = static_cast<float>(srcHeight) / static_cast<float>(targetSize);

    size_t outIdx = 0;
    for (int y = 0; y < targetSize; ++y) {
        float srcY = (static_cast<float>(y) + 0.5f) * scaleY - 0.5f;
        for (int x = 0; x < targetSize; ++x) {
            float srcX = (static_cast<float>(x) + 0.5f) * scaleX - 0.5f;

            float r, g, b;
            bilinearSample(src, srcWidth, srcHeight, srcX, srcY, r, g, b);

            if (signedNormalization) {
                // MobileNet-style [-1, 1] normalization.
                out[outIdx++] = (r / 127.5f) - 1.0f;
                out[outIdx++] = (g / 127.5f) - 1.0f;
                out[outIdx++] = (b / 127.5f) - 1.0f;
            } else {
                // Simple [0, 1] normalization.
                out[outIdx++] = r / 255.0f;
                out[outIdx++] = g / 255.0f;
                out[outIdx++] = b / 255.0f;
            }
        }
    }

    env->ReleaseByteArrayElements(rgbaBytes, srcBytes, JNI_ABORT);
    return JNI_TRUE;
}
