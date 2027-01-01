package com.dmc3recomp.probe

/**
 * JNI bridge to Rust diagnostics crate (runtime/diag -> libdmc3_diag.so).
 * Runs in the main app process to validate/merge probe fragments, compute selectedTier,
 * hash driver binaries, and export diagnostic zip bundles.
 */
object NativeDiag {
    init {
        System.loadLibrary("dmc3_diag")
    }

    /**
     * Merges per-driver JSON fragments into canonical probe.json v1.
     *
     * @param deviceJson JSON object with model, soc, android, sdkInt, ramMB, pageSize, maliDev
     * @param driverEntriesJson JSON array of enriched driver objects (fragment + host metadata)
     * @param appVersion App version string (e.g. "0.1.0-m1")
     * @param timestampUtc ISO-8601 UTC timestamp
     * @param outputPath Absolute path where probe.json will be written atomically
     * @return Final probe.json string
     */
    @JvmStatic
    external fun mergeProbeReport(
        deviceJson: String,
        driverEntriesJson: String,
        appVersion: String,
        timestampUtc: String,
        outputPath: String
    ): String

    /**
     * Computes lowercase hex SHA-256 of a file, or empty string if unreadable/missing.
     */
    @JvmStatic
    external fun sha256File(path: String): String

    /**
     * Packages probe.json and optional logcat snapshot into a zip at zipPath.
     * Returns true on success.
     */
    @JvmStatic
    external fun exportDiagnosticZip(
        probeJsonPath: String,
        logcatText: String,
        zipPath: String
    ): Boolean
}
