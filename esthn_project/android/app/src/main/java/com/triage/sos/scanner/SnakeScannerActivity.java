package com.triage.sos.scanner;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.Image;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.LocationServices;
import com.google.common.util.concurrent.ListenableFuture;
import com.triage.sos.R;
import com.triage.sos.SOSActivity;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * SnakeScannerActivity
 *
 * On-device AI snake identification screen.
 *
 * Flow:
 *   1. CameraX preview + ImageAnalysis use case streams frames.
 *   2. Each analyzed frame is converted + resized/normalized by the native
 *      preprocessing engine (NativeImagePreprocessor -> snake_classifier.cpp)
 *      and classified by the on-device TFLite model (SnakeClassifierModel).
 *   3. Results are throttled and smoothed on-screen; once a confident
 *      result is reached, analysis pauses and:
 *        - The result + first-aid guidelines (offline, from FirstAidGuidelines)
 *          are shown immediately.
 *        - The result is cached (SnakeScannerResultCache) so a follow-up
 *          SOS alert automatically includes species/toxicity/confidence.
 *        - If a location + network are available, HospitalLookupClient
 *          queries the backend for the nearest hospital stocking the
 *          matching antivenom.
 *   4. A prominent "Send SOS Now" button jumps straight to SOSActivity at
 *      any point — the scanner never blocks the emergency path.
 */
public class SnakeScannerActivity extends AppCompatActivity {

    private static final String TAG = "SnakeScannerActivity";
    private static final int REQ_CAMERA_PERMISSION = 2001;
    private static final double DEFAULT_SEARCH_RADIUS_KM = 50.0;

    private PreviewView previewView;
    private TextView tvResult;
    private TextView tvFirstAidDo;
    private TextView tvFirstAidDont;
    private TextView tvHospitalStatus;
    private ProgressBar progressScanning;
    private Button btnSendSos;
    private Button btnRescan;

    private ExecutorService cameraExecutor;
    private SnakeClassifierModel classifierModel;
    private NativeImagePreprocessor preprocessor;
    private HospitalLookupClient hospitalLookupClient;
    private FusedLocationProviderClient fusedLocationClient;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean analysisPaused = false;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_snake_scanner);

        previewView = findViewById(R.id.previewView);
        tvResult = findViewById(R.id.tvResult);
        tvFirstAidDo = findViewById(R.id.tvFirstAidDo);
        tvFirstAidDont = findViewById(R.id.tvFirstAidDont);
        tvHospitalStatus = findViewById(R.id.tvHospitalStatus);
        progressScanning = findViewById(R.id.progressScanning);
        btnSendSos = findViewById(R.id.btnSendSos);
        btnRescan = findViewById(R.id.btnRescan);

        cameraExecutor = Executors.newSingleThreadExecutor();
        preprocessor = new NativeImagePreprocessor(/* signedNormalization= */ true);
        hospitalLookupClient = new HospitalLookupClient();
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this);

        try {
            classifierModel = new SnakeClassifierModel(this);
        } catch (Exception e) {
            Log.e(TAG, "Failed to load classifier model", e);
            Toast.makeText(this, "Could not load AI model — you can still send an SOS directly.",
                    Toast.LENGTH_LONG).show();
        }

        btnSendSos.setOnClickListener(v -> startActivity(new Intent(this, SOSActivity.class)));
        btnRescan.setOnClickListener(v -> resumeScanning());

        if (hasCameraPermission()) {
            startCamera();
        } else {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.CAMERA}, REQ_CAMERA_PERMISSION);
        }
    }

    private boolean hasCameraPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                            @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA_PERMISSION) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startCamera();
            } else {
                Toast.makeText(this, R.string.scanner_camera_permission_denied, Toast.LENGTH_LONG).show();
                tvResult.setText(R.string.scanner_camera_permission_denied);
            }
        }
    }

    // =========================================================
    // CAMERA SETUP
    // =========================================================

    private void startCamera() {
        ListenableFuture<ProcessCameraProvider> cameraProviderFuture =
                ProcessCameraProvider.getInstance(this);

        cameraProviderFuture.addListener(() -> {
            try {
                ProcessCameraProvider cameraProvider = cameraProviderFuture.get();
                bindCameraUseCases(cameraProvider);
            } catch (ExecutionException | InterruptedException e) {
                Log.e(TAG, "Failed to start camera", e);
                tvResult.setText(R.string.scanner_camera_error);
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void bindCameraUseCases(ProcessCameraProvider cameraProvider) {
        Preview preview = new Preview.Builder().build();
        preview.setSurfaceProvider(previewView.getSurfaceProvider());

        ImageAnalysis imageAnalysis = new ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build();
        imageAnalysis.setAnalyzer(cameraExecutor, this::analyzeFrame);

        CameraSelector cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA;

        cameraProvider.unbindAll();
        Camera camera = cameraProvider.bindToLifecycle(
                this, cameraSelector, preview, imageAnalysis);
    }

    // =========================================================
    // FRAME ANALYSIS
    // =========================================================

    private void analyzeFrame(@NonNull ImageProxy imageProxy) {
        if (analysisPaused || classifierModel == null) {
            imageProxy.close();
            return;
        }

        try {
            Image image = imageProxy.getImage();
            if (image == null) return;

            ByteBuffer tensor = preprocessor.preprocess(image);
            if (tensor == null) return;

            SnakeScanResult result = classifierModel.classify(tensor);
            mainHandler.post(() -> onResult(result));
        } catch (Exception e) {
            Log.e(TAG, "Frame analysis failed", e);
        } finally {
            imageProxy.close();
        }
    }

    private void onResult(SnakeScanResult result) {
        if (analysisPaused) return;

        String statusLine = getString(
                result.venomous ? R.string.scanner_result_venomous : R.string.scanner_result_non_venomous,
                result.speciesLabel, Math.round(result.confidence * 100));
        tvResult.setText(statusLine);

        if (!result.isConfident()) {
            return; // keep scanning until confidence clears the threshold
        }

        // Confident result reached: lock it in, show guidance, cache it, look up a hospital.
        analysisPaused = true;
        progressScanning.setVisibility(View.GONE);
        btnRescan.setVisibility(View.VISIBLE);

        SnakeScannerResultCache.put(result);
        showFirstAidGuidance(result);

        if (result.venomous) {
            lookUpNearestHospital(result.toxicityClass);
        }
    }

    private void showFirstAidGuidance(SnakeScanResult result) {
        List<String> doList = FirstAidGuidelines.UNIVERSAL_DO;
        List<String> dontList = FirstAidGuidelines.UNIVERSAL_DONT;
        List<String> specific = FirstAidGuidelines.forToxicityClass(result.toxicityClass);

        StringBuilder doText = new StringBuilder();
        for (String line : doList) doText.append("• ").append(line).append('\n');
        for (String line : specific) doText.append("• ").append(line).append('\n');
        tvFirstAidDo.setText(doText.toString().trim());

        StringBuilder dontText = new StringBuilder();
        for (String line : dontList) dontText.append("• ").append(line).append('\n');
        tvFirstAidDont.setText(dontText.toString().trim());
    }

    // =========================================================
    // HOSPITAL LOOKUP
    // =========================================================

    @SuppressWarnings("MissingPermission") // guarded by SOSActivity flow / manifest; scanner degrades gracefully if absent
    private void lookUpNearestHospital(String toxicityClass) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            tvHospitalStatus.setText(R.string.scanner_hospital_location_unavailable);
            return;
        }

        tvHospitalStatus.setText(R.string.scanner_hospital_searching);

        fusedLocationClient.getLastLocation()
                .addOnSuccessListener(location -> {
                    if (location == null) {
                        tvHospitalStatus.setText(R.string.scanner_hospital_location_unavailable);
                        return;
                    }
                    hospitalLookupClient.findNearest(
                            location.getLatitude(), location.getLongitude(),
                            toxicityClass, DEFAULT_SEARCH_RADIUS_KM,
                            new HospitalLookupClient.Callback() {
                                @Override
                                public void onSuccess(List<HospitalLookupClient.NearestHospital> hospitals) {
                                    mainHandler.post(() -> displayHospitalResult(hospitals));
                                }

                                @Override
                                public void onFailure(Exception e) {
                                    mainHandler.post(() ->
                                            tvHospitalStatus.setText(R.string.scanner_hospital_lookup_failed));
                                }
                            });
                })
                .addOnFailureListener(e -> tvHospitalStatus.setText(R.string.scanner_hospital_location_unavailable));
    }

    private void displayHospitalResult(List<HospitalLookupClient.NearestHospital> hospitals) {
        if (hospitals == null || hospitals.isEmpty()) {
            tvHospitalStatus.setText(R.string.scanner_hospital_none_found);
            return;
        }
        HospitalLookupClient.NearestHospital nearest = hospitals.get(0);
        double distanceKm = nearest.distanceMeters / 1000.0;
        tvHospitalStatus.setText(getString(R.string.scanner_hospital_found,
                nearest.name, distanceKm, nearest.asvVialsAvailable));
    }

    // =========================================================
    // RESCAN
    // =========================================================

    private void resumeScanning() {
        analysisPaused = false;
        tvResult.setText(R.string.scanner_scanning);
        tvFirstAidDo.setText("");
        tvFirstAidDont.setText("");
        tvHospitalStatus.setText("");
        progressScanning.setVisibility(View.VISIBLE);
        btnRescan.setVisibility(View.GONE);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (classifierModel != null) classifierModel.close();
        cameraExecutor.shutdown();
    }
}
