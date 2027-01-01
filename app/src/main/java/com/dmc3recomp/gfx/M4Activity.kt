package com.dmc3recomp.gfx

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class M4Activity : AppCompatActivity(), SurfaceHolder.Callback {
    private lateinit var surfaceView: SurfaceView
    private lateinit var hudText: TextView
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workDir by lazy { File(filesDir, "m4/run_${System.currentTimeMillis()}").apply { mkdirs() } }
    private val started = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this)
        surfaceView = SurfaceView(this)
        surfaceView.holder.setFixedSize(854, 480)
        surfaceView.holder.addCallback(this)
        root.addView(surfaceView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0x99000000.toInt())
            setPadding(36, 72, 24, 16)
        }
        hudText = TextView(this).apply {
            setTextColor(Color.WHITE)
            typeface = Typeface.MONOSPACE
            textSize = 11f
            text = "M4 DMC3SE starting..."
        }
        val stopBtn = Button(this).apply {
            text = "Stop"
            setOnClickListener { shutdownAndKill() }
        }
        overlay.addView(hudText)
        overlay.addView(stopBtn)
        root.addView(overlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START))
        setContentView(root)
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
            hudText.text = "Grant All files access, then reopen M4"
            startActivity(Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName")
            ))
            return
        }
        val lf = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "m4_log.txt")
        runCatching { lf.writeText("M4 Kotlin: surfaceCreated\n") }
        Thread.setDefaultUncaughtExceptionHandler { _, e ->
            runCatching { lf.appendText("KOTLIN CRASH: ${e.stackTraceToString()}\n") }
        }
        hudText.text = "Preparing libdmc3game.so..."
        Thread {
            val soFile = resolveGameSo()
            val exeFile = resolveExe()
            mainHandler.post {
                if (stopping.get()) return@post
                if (!soFile.exists()) {
                    hudText.text = "Put libdmc3game.so in /sdcard/Download/"
                    return@post
                }
                if (!exeFile.exists()) {
                    hudText.text = "Missing: ${exeFile.absolutePath}"
                    return@post
                }
                val ok = NativeM4.nativeStart(
                    holder.surface, soFile.absolutePath, exeFile.absolutePath,
                    workDir.absolutePath, 854, 480
                )
                if (!ok) {
                    hudText.text = "nativeStart failed: ${NativeM4.nativeStatus()}"
                    return@post
                }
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
                val err = if (obj.isNull("lastError")) "none" else obj.optString("lastError")
                hudText.text = "M4 DMC3SE | stage=$stage | frames=$frames | err=$err"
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
