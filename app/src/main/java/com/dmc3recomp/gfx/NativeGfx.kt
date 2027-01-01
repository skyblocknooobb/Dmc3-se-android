package com.dmc3recomp.gfx

import android.view.Surface

object NativeGfx {
    init {
        System.loadLibrary("dmc3_gfx")
    }

    @JvmStatic external fun nativeStart(surface: Surface, configJson: String): Boolean
    @JvmStatic external fun nativeSetSurface(surface: Surface?)
    @JvmStatic external fun nativeStop()
    @JvmStatic external fun nativeStatus(): String
}
