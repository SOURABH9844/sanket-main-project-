package com.triage.sos.scanner;

/**
 * SnakeScanResult
 *
 * Immutable output of a single classification pass. Mirrors the fields
 * SOSActivity / SosPayload expect (see SOSActivity's commented-out
 * SnakeScannerResultCache hookup and SosPayload.snakeSpeciesGuess /
 * toxicityClass / aiConfidence) so the handoff between screens is a
 * straight field copy with no translation layer.
 */
public final class SnakeScanResult {

    public final String speciesLabel;      // e.g. "Russell's Viper" or "UNKNOWN"
    public final boolean venomous;
    public final String toxicityClass;     // NEUROTOXIC | HEMOTOXIC | CYTOTOXIC | MYOTOXIC | UNKNOWN | NON_VENOMOUS
    public final float confidence;         // 0.0 - 1.0
    public final long timestampEpochMillis;

    public SnakeScanResult(String speciesLabel, boolean venomous, String toxicityClass,
                            float confidence, long timestampEpochMillis) {
        this.speciesLabel = speciesLabel;
        this.venomous = venomous;
        this.toxicityClass = toxicityClass;
        this.confidence = confidence;
        this.timestampEpochMillis = timestampEpochMillis;
    }

    /** Conservative gate used by the UI before it trusts a result enough to act on it. */
    public boolean isConfident() {
        return confidence >= 0.60f;
    }
}
