/*
 * snake_classifier.h
 *
 * Native (C++) image preprocessing engine for the on-device Snake Scanner.
 * Responsible ONLY for turning a raw camera frame into a normalized float
 * tensor the TFLite interpreter can consume. Model inference itself stays
 * in Java via org.tensorflow.lite.Interpreter — this layer exists because
 * per-pixel resize + normalize on every camera frame is meaningfully faster
 * in native code than in the JVM, and keeps GC pressure off the analysis
 * thread during a time-critical scan.
 */

#ifndef ESTHN_SNAKE_CLASSIFIER_H
#define ESTHN_SNAKE_CLASSIFIER_H

#include <jni.h>
#include <cstdint>

extern "C" {

/**
 * Resizes an RGBA8888 source image to targetSize x targetSize using bilinear
 * interpolation and writes a normalized (per-channel [0,1] or [-1,1],
 * controlled by `signedNormalization`) float32 tensor directly into a
 * caller-supplied java.nio.ByteBuffer (must be allocateDirect'd, capacity
 * targetSize*targetSize*3*4 bytes, native byte order).
 *
 * Java signature:
 *   com.triage.sos.scanner.NativeImagePreprocessor
 *     .nativePreprocess(byte[] rgbaBytes, int srcWidth, int srcHeight,
 *                        int targetSize, boolean signedNormalization,
 *                        ByteBuffer outputBuffer) : boolean
 */
JNIEXPORT jboolean JNICALL
Java_com_triage_sos_scanner_NativeImagePreprocessor_nativePreprocess(
        JNIEnv *env,
        jobject thiz,
        jbyteArray rgbaBytes,
        jint srcWidth,
        jint srcHeight,
        jint targetSize,
        jboolean signedNormalization,
        jobject outputBuffer);

} // extern "C"

#endif // ESTHN_SNAKE_CLASSIFIER_H
