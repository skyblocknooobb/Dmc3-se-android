package com.dmc3recomp.gfx

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class M4Activity : AppCompatActivity(), SurfaceHolder.Callback {
    private lateinit var surfaceView: SurfaceView
    private lateinit var touchOverlay: M5TouchOverlay
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workDir by lazy { File(filesDir, "m4/run_${System.currentTimeMillis()}").apply { mkdirs() } }
    private val started = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)

    private var touchMask = 0
    private var padMask = 0
    private var padLx = 0
    private var padLy = 0
    private var touchLx = 0
    private var touchLy = 0
    private var touchRx = 0
    private var touchRy = 0

    private var lastPollFrames = -1L
    private var lastPollTime = 0L
    private var smoothedFps = 0f

    private fun applyImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.isNavigationBarContrastEnforced = false
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyImmersiveFullscreen()
        val root = FrameLayout(this)
        surfaceView = SurfaceView(this)
        surfaceView.holder.setFixedSize(854, 480)
        surfaceView.holder.addCallback(this)
        root.addView(surfaceView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        touchOverlay = M5TouchOverlay(
            context = this,
            onInput = { btns, lx, ly, rx, ry ->
                touchMask = btns
                touchLx = lx; touchLy = ly
                touchRx = rx; touchRy = ry
                pushInput()
            },
            onStop = { shutdownAndKill() }
        )
        root.addView(touchOverlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        setContentView(root)
    }

    private fun pushInput() {
        runCatching {
            val outLx = if (touchLx != 0 || touchLy != 0) touchLx else padLx
            val outLy = if (touchLx != 0 || touchLy != 0) touchLy else padLy
            NativeM4.nativeSetInput(touchMask or padMask, outLx, outLy, touchRx, touchRy)
        }
    }

    private fun updateStatus(message: String, toast: Boolean = false) {
        touchOverlay.setStatusMessage(message)
        if (toast && message.isNotEmpty()) {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun keyBit(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> 0
        KeyEvent.KEYCODE_DPAD_DOWN -> 1
        KeyEvent.KEYCODE_DPAD_LEFT -> 2
        KeyEvent.KEYCODE_DPAD_RIGHT -> 3
        KeyEvent.KEYCODE_BUTTON_A -> 4
        KeyEvent.KEYCODE_BUTTON_B -> 5
        KeyEvent.KEYCODE_BUTTON_X -> 6
        KeyEvent.KEYCODE_BUTTON_Y -> 7
        KeyEvent.KEYCODE_BUTTON_L1 -> 8
        KeyEvent.KEYCODE_BUTTON_R1 -> 9
        KeyEvent.KEYCODE_BUTTON_L2 -> 10
        KeyEvent.KEYCODE_BUTTON_R2 -> 11
        KeyEvent.KEYCODE_BUTTON_START -> 12
        KeyEvent.KEYCODE_BUTTON_SELECT -> 13
        KeyEvent.KEYCODE_BUTTON_THUMBL -> 14
        KeyEvent.KEYCODE_BUTTON_THUMBR -> 15
        else -> -1
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val bit = keyBit(keyCode)
        if (bit >= 0) {
            padMask = padMask or (1 shl bit)
            pushInput()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        val bit = keyBit(keyCode)
        if (bit >= 0) {
            padMask = padMask and (1 shl bit).inv()
            pushInput()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onGenericMotionEvent(ev: MotionEvent): Boolean {
        if ((ev.source and InputDevice.SOURCE_JOYSTICK) != 0) {
            padLx = (ev.getAxisValue(MotionEvent.AXIS_X) * 32767f).toInt()
            padLy = (ev.getAxisValue(MotionEvent.AXIS_Y) * 32767f).toInt()
            val hx = ev.getAxisValue(MotionEvent.AXIS_HAT_X)
            val hy = ev.getAxisValue(MotionEvent.AXIS_HAT_Y)
            padMask = padMask and 0xF.inv()
            if (hy < -0.5f) padMask = padMask or (1 shl 0)
            if (hy >  0.5f) padMask = padMask or (1 shl 1)
            if (hx < -0.5f) padMask = padMask or (1 shl 2)
            if (hx >  0.5f) padMask = padMask or (1 shl 3)
            pushInput()
            return true
        }
        return super.onGenericMotionEvent(ev)
    }

    private fun resolveGameSo(): File {
        val dst = File(filesDir, "libdmc3game.so")
        val dl = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "libdmc3game.so")
        if (dl.exists() && dl.canRead() && (!dst.exists() || dl.lastModified() > dst.lastModified())) {
            dl.copyTo(dst, overwrite = true)
            dst.setExecutable(true, false)
            dst.setReadOnly()
        }
        return dst
    }

    private fun resolveExe(): File {
        val sd = Environment.getExternalStorageDirectory()
        return File(sd, "GAMES/DMC-3/DMC-3-FILES/dmc3se.exe")
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (!started.compareAndSet(false, true)) return
        if (!Environment.isExternalStorageManager()) {
            updateStatus("Grant All files access, reopen M4", toast = true)
            startActivity(Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName")
            ))
            return
        }
        val lf = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "m4_log.txt")
        runCatching { lf.writeText("M5 Kotlin: surfaceCreated\n") }
        Thread.setDefaultUncaughtExceptionHandler { _, e ->
            runCatching { lf.appendText("KOTLIN CRASH: ${e.stackTraceToString()}\n") }
        }
        updateStatus("Preparing...")
        Thread {
            val soFile = resolveGameSo()
            val exeFile = resolveExe()
            mainHandler.post {
                if (stopping.get()) return@post
                if (!soFile.exists()) { updateStatus("Put libdmc3game.so in Download/", toast = true); return@post }
                if (!exeFile.exists()) { updateStatus("Missing: ${exeFile.absolutePath}", toast = true); return@post }
                val ok = NativeM4.nativeStart(
                    holder.surface, soFile.absolutePath, exeFile.absolutePath,
                    workDir.absolutePath, 854, 480
                )
                if (!ok) { updateStatus("ERR: ${NativeM4.nativeStatus()}", toast = true); return@post }
                updateStatus("")
                startPollLoop()
            }
        }.start()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
    override fun surfaceDestroyed(holder: SurfaceHolder) {}

    private fun startPollLoop() {
        val r = object : Runnable {
            override fun run() {
                if (stopping.get()) return
                val obj = JSONObject(NativeM4.nativeStatus())
                val stage = obj.optString("stage", "?")
                val frames = obj.optLong("frames", 0)
                val running = obj.optBoolean("running", false)
                val now = SystemClock.elapsedRealtime()
                if (lastPollFrames >= 0 && now > lastPollTime) {
                    val inst = (frames - lastPollFrames).coerceAtLeast(0L).toFloat() *
                        1000f / (now - lastPollTime)
                    smoothedFps = if (smoothedFps == 0f) inst else smoothedFps * 0.65f + inst * 0.35f
                }
                lastPollFrames = frames
                lastPollTime = now
                touchOverlay.updateTelemetry(stage, frames, smoothedFps, running)
                mainHandler.postDelayed(this, 400)
            }
        }
        mainHandler.post(r)
    }

    private fun shutdownAndKill() {
        if (!stopping.compareAndSet(false, true)) return
        NativeM4.nativeStop()
        finish()
        Process.killProcess(Process.myPid())
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!stopping.get() && started.get()) shutdownAndKill()
    }
}
