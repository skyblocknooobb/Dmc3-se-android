package com.dmc3recomp.probe

object NativeDiag {
    init {
        System.loadLibrary("dmc3_diag")
    }

    @JvmStatic external fun mergeProbeReport(
        deviceJson: String,
        driverEntriesJson: String,
        appVersion: String,
        timestampUtc: String,
        outputPath: String
    ): String

    @JvmStatic external fun sha256File(path: String): String

    @JvmStatic external fun exportDiagnosticZip(
        probeJsonPath: String,
        logcatText: String,
        zipPath: String
    ): Boolean

    @JvmStatic external fun exportM2Zip(
        m2JsonPath: String,
        stagePath: String,
        logcatText: String,
        zipPath: String
    ): Boolean
}
