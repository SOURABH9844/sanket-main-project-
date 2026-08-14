package com.triage.sos.scanner;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.util.Log;

import org.tensorflow.lite.Interpreter;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;

/**
 * SnakeClassifierModel
 *
 * Loads snake_classifier.tflite (MobileNetV3-based, 224x224x3 input) plus
 * its label map from assets, and runs inference on tensors produced by
 * NativeImagePreprocessor. Output layer is expected to be a single
 * softmax vector over `labels.txt`, where each label line is formatted:
 *
 *   <species name>|<VENOMOUS|NON_VENOMOUS>|<toxicity class>
 *
 * e.g.  "Russell's Viper|VENOMOUS|HEMOTOXIC"
 *       "Rat Snake|NON_VENOMOUS|NON_VENOMOUS"
 *
 * This keeps species -> venom-class mapping a data-file concern (easy to
 * update as the model is retrained) rather than hardcoded in Java.
 */
public class SnakeClassifierModel implements AutoCloseable {

    private static final String TAG = "SnakeClassifierModel";
    private static final String MODEL_ASSET = "snake_classifier.tflite";
    private static final String LABELS_ASSET = "labels.txt";

    private final Interpreter interpreter;
    private final List<LabelEntry> labels;

    private static final class LabelEntry {
        final String species;
        final boolean venomous;
        final String toxicityClass;

        LabelEntry(String species, boolean venomous, String toxicityClass) {
            this.species = species;
            this.venomous = venomous;
            this.toxicityClass = toxicityClass;
        }
    }

    public SnakeClassifierModel(Context context) throws IOException {
        Interpreter.Options options = new Interpreter.Options();
        options.setNumThreads(4);
        // options.addDelegate(new NnApiDelegate()); // enable if device supports NNAPI accel
        this.interpreter = new Interpreter(loadModelFile(context), options);
        this.labels = loadLabels(context);
    }

    private MappedByteBuffer loadModelFile(Context context) throws IOException {
        AssetFileDescriptor fd = context.getAssets().openFd(MODEL_ASSET);
        try (FileInputStream inputStream = new FileInputStream(fd.getFileDescriptor())) {
            FileChannel channel = inputStream.getChannel();
            long startOffset = fd.getStartOffset();
            long declaredLength = fd.getDeclaredLength();
            return channel.map(FileChannel.MapMode.READ_ONLY, startOffset, declaredLength);
        }
    }

    private List<LabelEntry> loadLabels(Context context) throws IOException {
        List<LabelEntry> result = new ArrayList<>();
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new InputStreamReader(context.getAssets().open(LABELS_ASSET)))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                String[] parts = line.split("\\|");
                if (parts.length != 3) {
                    Log.w(TAG, "Skipping malformed label line: " + line);
                    continue;
                }
                result.add(new LabelEntry(parts[0], "VENOMOUS".equals(parts[1]), parts[2]));
            }
        }
        return result;
    }

    /**
     * Runs inference on a preprocessed [1,224,224,3] float32 tensor and
     * returns the top-scoring class as a SnakeScanResult.
     */
    public synchronized SnakeScanResult classify(ByteBuffer inputTensor) {
        int numClasses = labels.size();
        float[][] output = new float[1][numClasses];

        interpreter.run(inputTensor, output);

        int bestIdx = 0;
        float bestScore = output[0][0];
        for (int i = 1; i < numClasses; i++) {
            if (output[0][i] > bestScore) {
                bestScore = output[0][i];
                bestIdx = i;
            }
        }

        LabelEntry best = labels.get(bestIdx);
        return new SnakeScanResult(
                best.species,
                best.venomous,
                best.toxicityClass,
                bestScore,
                System.currentTimeMillis());
    }

    @Override
    public void close() {
        interpreter.close();
    }
}
