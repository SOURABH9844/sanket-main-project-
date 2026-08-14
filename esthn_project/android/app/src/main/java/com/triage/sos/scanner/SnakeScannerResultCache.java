package com.triage.sos.scanner;

/**
 * SnakeScannerResultCache
 *
 * Simple in-memory, process-scoped singleton holding the most recent scan
 * result so SOSActivity can pull it into the outgoing SosPayload without a
 * database round-trip (see SOSActivity.onLocationAcquired, which reads
 * from here). Deliberately NOT persisted to disk — a scan result is only
 * ever relevant to the emergency session it was captured in.
 *
 * Thread-safety: writes happen on the CameraX analyzer thread, reads happen
 * on the main thread from SOSActivity; the volatile field + immutable
 * SnakeScanResult make that safe without extra locking.
 */
public final class SnakeScannerResultCache {

    private static volatile SnakeScanResult lastResult;

    private SnakeScannerResultCache() {}

    public static void put(SnakeScanResult result) {
        lastResult = result;
    }

    public static SnakeScanResult getLast() {
        return lastResult;
    }

    /** Convenience accessors matching the field names SosPayload expects. */
    public static String getLastSpecies() {
        return lastResult != null ? lastResult.speciesLabel : null;
    }

    public static String getLastToxicityClass() {
        return lastResult != null ? lastResult.toxicityClass : null;
    }

    public static double getLastConfidence() {
        return lastResult != null ? lastResult.confidence : 0.0;
    }

    public static void clear() {
        lastResult = null;
    }
}
