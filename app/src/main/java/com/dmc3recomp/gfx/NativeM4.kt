package com.dmc3recomp.gfx

import android.view.Surface

object NativeM4 {
    init {
        System.loadLibrary("dmc3_m4")
    }

    @JvmStatic external fun nativeStart(
        surface: Surface,
        soPath: String,
        exePath: String,
        workDir: String,
        width: Int,
        height: Int
    ): Boolean

    @JvmStatic external fun nativeStop()
    @JvmStatic external fun nativeStatus(): String
    @JvmStatic external fun nativeSetInput(buttons: Int, lx: Int, ly: Int, rx: Int, ry: Int)
}
