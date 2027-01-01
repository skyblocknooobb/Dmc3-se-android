package com.dmc3recomp.gfx

import android.view.Surface

object NativeM2b {
    init {
        System.loadLibrary("dmc3_m2b")
    }

    @JvmStatic external fun nativeStart(surface: Surface, workDir: String, targetFps: Int): Boolean
    @JvmStatic external fun nativeSetSurface(surface: Surface?)
    @JvmStatic external fun nativeStop()
    @JvmStatic external fun nativeStatus(): String
}
