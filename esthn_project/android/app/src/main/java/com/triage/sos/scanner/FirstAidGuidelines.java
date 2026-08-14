package com.triage.sos.scanner;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * FirstAidGuidelines
 *
 * Static, offline-available first-aid guidance shown immediately after a
 * scan, before any network round-trip. Content follows the WHO Guidelines
 * for the Prevention and Clinical Management of Snakebite and commonly
 * published national snakebite-management protocols. This is general
 * pre-hospital guidance, not a substitute for professional medical care —
 * the UI must always pair this with "get to a hospital immediately".
 *
 * Kept data-only (no Android framework dependency) so it's trivially unit
 * testable and reusable from both SnakeScannerActivity and SOSActivity.
 */
public final class FirstAidGuidelines {

    private FirstAidGuidelines() {}

    public static final List<String> UNIVERSAL_DO = Collections.unmodifiableList(Arrays.asList(
            "Keep the patient calm and still — movement speeds venom spread.",
            "Remove rings, watches, and tight clothing near the bite before swelling starts.",
            "Immobilize the bitten limb at or below heart level using a splint.",
            "Note the time of the bite and, if safe, the snake's appearance (do not chase or catch it).",
            "Get to a hospital as fast as possible — first aid buys time, it does not treat the bite."
    ));

    public static final List<String> UNIVERSAL_DONT = Collections.unmodifiableList(Arrays.asList(
            "Do not cut, suck, or apply ice to the bite wound.",
            "Do not apply a tight tourniquet — it can worsen tissue damage.",
            "Do not give the patient food, alcohol, or stimulant drinks.",
            "Do not try to catch or kill the snake for identification — a photo from a safe distance is enough.",
            "Do not wait for symptoms to appear before seeking care."
    ));

    /**
     * Additional guidance specific to how the venom acts, shown alongside
     * the universal list above once a toxicity class is known.
     */
    public static List<String> forToxicityClass(String toxicityClass) {
        if (toxicityClass == null) toxicityClass = "UNKNOWN";
        switch (toxicityClass) {
            case "NEUROTOXIC":
                return Collections.unmodifiableList(Arrays.asList(
                        "Watch for drooping eyelids, blurred vision, or difficulty swallowing/breathing.",
                        "A pressure-immobilization bandage (firm, not tight, wrapped from the bite upward) is recommended for neurotoxic bites — do not attempt if you are not trained.",
                        "Be ready to support breathing; neurotoxic envenomation can progress to respiratory failure."
                ));
            case "HEMOTOXIC":
                return Collections.unmodifiableList(Arrays.asList(
                        "Watch for unusual bleeding, bruising, or blood in urine/gums.",
                        "Do NOT use a pressure-immobilization bandage for suspected hemotoxic bites — it can worsen local tissue damage.",
                        "Avoid any unnecessary cuts, injections, or intramuscular medication before hospital assessment."
                ));
            case "CYTOTOXIC":
                return Collections.unmodifiableList(Arrays.asList(
                        "Expect swelling, blistering, and pain at the bite site — keep the limb immobilized and elevated slightly if possible.",
                        "Do not apply any tight bandage over the swelling area.",
                        "Monitor for spreading swelling as a sign of progression."
                ));
            case "MYOTOXIC":
                return Collections.unmodifiableList(Arrays.asList(
                        "Watch for muscle pain, weakness, or dark urine (a sign of muscle breakdown).",
                        "Keep the patient still to limit toxin circulation.",
                        "Hospital care may need to monitor kidney function — mention dark urine to responders."
                ));
            case "NON_VENOMOUS":
                return Collections.singletonList(
                        "Clean the wound with soap and water and monitor for infection; " +
                                "still seek medical review if identification confidence is not high.");
            default:
                return Collections.singletonList(
                        "Species/toxicity could not be confidently determined — treat as a venomous bite and follow the universal guidance above.");
        }
    }
}
