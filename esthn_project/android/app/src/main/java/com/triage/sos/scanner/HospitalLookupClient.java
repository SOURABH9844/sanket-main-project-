package com.triage.sos.scanner;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * HospitalLookupClient
 *
 * Queries GET /api/v1/hospitals/nearest on the ESTHN backend (see
 * server.js, Section 4) for hospitals within range that have active
 * antivenom stock and, ideally, an ICU bed free. Used by
 * SnakeScannerActivity to show "nearest hospital stocking the required
 * antivenom" right after a venomous classification, before the patient
 * even presses SOS.
 *
 * Deliberately mirrors HttpAlertSender's dependency-free style (plain
 * HttpURLConnection, short timeout, single background executor) so both
 * network call sites in the app behave consistently.
 */
public class HospitalLookupClient {

    private static final String TAG = "HospitalLookupClient";
    private static final String BASE_URL = "https://api.esthn.example.org/api/v1/hospitals/nearest";
    private static final int TIMEOUT_MS = 8000;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    public static final class NearestHospital {
        public final String hospitalId;
        public final String name;
        public final double distanceMeters;
        public final int asvVialsAvailable;
        public final int icuBedsAvailable;
        public final String phoneDispatch;

        NearestHospital(String hospitalId, String name, double distanceMeters,
                         int asvVialsAvailable, int icuBedsAvailable, String phoneDispatch) {
            this.hospitalId = hospitalId;
            this.name = name;
            this.distanceMeters = distanceMeters;
            this.asvVialsAvailable = asvVialsAvailable;
            this.icuBedsAvailable = icuBedsAvailable;
            this.phoneDispatch = phoneDispatch;
        }
    }

    public interface Callback {
        void onSuccess(List<NearestHospital> hospitals);
        void onFailure(Exception e);
    }

    /**
     * @param toxicityClass e.g. "NEUROTOXIC" — mapped server-side to the
     *                      matching ASV type filter (see server.js
     *                      TOXICITY_TO_ASV_TYPE).
     */
    public void findNearest(double latitude, double longitude, String toxicityClass,
                             double radiusKm, Callback callback) {
        executor.execute(() -> {
            HttpURLConnection conn = null;
            try {
                String query = String.format(java.util.Locale.US,
                        "?lat=%s&lon=%s&toxicity_class=%s&radius_km=%s",
                        URLEncoder.encode(String.valueOf(latitude), "UTF-8"),
                        URLEncoder.encode(String.valueOf(longitude), "UTF-8"),
                        URLEncoder.encode(toxicityClass == null ? "UNKNOWN" : toxicityClass, "UTF-8"),
                        URLEncoder.encode(String.valueOf(radiusKm), "UTF-8"));

                URL url = new URL(BASE_URL + query);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(TIMEOUT_MS);
                conn.setReadTimeout(TIMEOUT_MS);

                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    callback.onFailure(new IOException("Server responded HTTP " + code));
                    return;
                }

                String body = readStream(conn.getInputStream());
                List<NearestHospital> results = parseResponse(body);
                callback.onSuccess(results);
            } catch (Exception e) {
                Log.e(TAG, "Hospital lookup failed", e);
                callback.onFailure(e);
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    private List<NearestHospital> parseResponse(String body) throws Exception {
        List<NearestHospital> results = new ArrayList<>();
        JSONObject root = new JSONObject(body);
        JSONArray hospitals = root.getJSONArray("hospitals");
        for (int i = 0; i < hospitals.length(); i++) {
            JSONObject h = hospitals.getJSONObject(i);
            results.add(new NearestHospital(
                    h.getString("hospital_id"),
                    h.getString("name"),
                    h.getDouble("distance_m"),
                    h.getInt("asv_available"),
                    h.optInt("icu_beds_available", 0),
                    h.optString("phone_dispatch", "")));
        }
        return results;
    }

    private String readStream(InputStream is) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        int len;
        while ((len = is.read(buffer)) != -1) {
            result.write(buffer, 0, len);
        }
        return result.toString(StandardCharsets.UTF_8.name());
    }
}
