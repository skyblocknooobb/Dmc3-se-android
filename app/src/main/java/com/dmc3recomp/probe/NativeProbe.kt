package com.dmc3recomp.probe

import android.view.Surface

/**
 * JNI bridge to Claude's C++ Vulkan probe (runtime/gfx/probe.cpp -> libdmc3_probe.so).
 * Must only be invoked inside ProbeService (android:process=":probe").
 */
object NativeProbe {
    init {
        System.loadLibrary("dmc3_probe")
    }

    @JvmStatic
    external fun runProbe(
        driverId: String,
        driverPath: String?,
        surface: Surface?,
        workDir: String
    ): String

    @JvmStatic
    external fun getRuntimePageSize(): Long
}
