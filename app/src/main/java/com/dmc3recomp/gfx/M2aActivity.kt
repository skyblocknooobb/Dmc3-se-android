package com.dmc3recomp.gfx

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.PixelCopy
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.dmc3recomp.probe.NativeDiag
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

class M2aActivity : AppCompatActivity(), SurfaceHolder.Callback {
    private lateinit var surfaceView: SurfaceView
    private lateinit var hudText: TextView
    private lateinit var exportBtn: Button
    private lateinit var stopBtn: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private val gfxRootDir by lazy { File(filesDir, "m2a").apply { mkdirs() } }
    private val workDir by lazy { File(gfxRootDir, "run_${System.currentTimeMillis()}").apply { mkdirs() } }
    private val stageFile by lazy { File(workDir, "stage.txt") }
    private val m2JsonFile by lazy { File(filesDir, "m2.json") }
    private val exportDir by lazy { File(filesDir, "exports").apply { mkdirs() } }
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    private val started = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val pixelCopyInFlight = AtomicBoolean(false)
    private val pixelCopyDone = AtomicBoolean(false)

    @Volatile private var skipNextSurfaceChanged = false
    @Volatile private var lastStage = "idle"
    @Volatile private var lastFrames = 0L
    @Volatile private var lastFpsAvg = 0.0
    @Volatile private var lastFrameMsP99 = 0.0
    @Volatile private var lastSurfaceGen = 0
    @Volatile private var lastError: String? = null
    @Volatile private var pixelCopyPass = false
    @Volatile private var pixelCopyDetail = "pending"
    @Volatile private var driverSha256 = "unknown"
    @Volatile private var crashCount = 0
    @Volatile private var appVersion = "0.1.0-m1"
    @Volatile private var rebootDetected = false

    private var lastFrameProgressMs = 0L
    private var lastProgressFrameCount = -1L
    private var initStageSinceMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appVersion = packageManager.getPackageInfo(packageName, 0).versionName ?: "0.1.0-m1"
        val driverFile = File(applicationInfo.nativeLibraryDir, DRIVER_LIB)
        driverSha256 = NativeDiag.sha256File(driverFile.absolutePath).ifEmpty { "missing:$DRIVER_LIB" }
        val crashKey = crashPrefKey()
        crashCount = prefs.getInt(crashKey, 0)

        val currentBoot = readBootCount()
        val prevBoot = prefs.getInt(KEY_ACTIVE_BOOT_COUNT, -1)
        if (prefs.getBoolean(KEY_ACTIVE_RUN_FLAG, false) && prevBoot >= 0 && currentBoot > prevBoot) {
            rebootDetected = true
            crashCount += 1
            prefs.edit().putInt(crashKey, crashCount).putBoolean(KEY_ACTIVE_RUN_FLAG, false).apply()
            Log.e(TAG, "BOOT_COUNT increased ($prevBoot -> $currentBoot)!")
        }

        val root = FrameLayout(this)
        surfaceView = SurfaceView(this).apply {
            holder.setFixedSize(TARGET_WIDTH, TARGET_HEIGHT)
            holder.addCallback(this@M2aActivity)
        }
        root.addView(surfaceView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val pad = (10 * resources.displayMetrics.density).toInt()
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(180, 0, 0, 0))
            setPadding(pad, pad, pad, pad)
        }
        hudText = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextColor(Color.WHITE)
            text = if (crashCount >= MAX_CRASHES) "M2a SKIPPED (2-crash breaker)" else "M2a starting..."
        }
        exportBtn = Button(this).apply { text = "Export M2"; setOnClickListener { stopAndExport(true) } }
        stopBtn = Button(this).apply { text = "Stop"; setOnClickListener { stopAndExport(false) } }
        bar.addView(hudText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(exportBtn)
        bar.addView(stopBtn)
        root.addView(bar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        setContentView(root)

        if (crashCount >= MAX_CRASHES) {
            lastError = "skipped by 2-crash circuit breaker ($crashCount crashes)"
            writeM2Json(false, lastError)
            Toast.makeText(this, "M2a breaker tripped — tap Export M2", Toast.LENGTH_LONG).show()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (crashCount >= MAX_CRASHES || stopping.get()) return
        skipNextSurfaceChanged = true
        if (started.compareAndSet(false, true)) {
            prefs.edit().putBoolean(KEY_ACTIVE_RUN_FLAG, true)
                .putInt(KEY_ACTIVE_BOOT_COUNT, readBootCount()).apply()
            val cfg = JSONObject().apply {
                put("gate", GATE)
                put("driverPath", DRIVER_LIB)
                put("width", TARGET_WIDTH)
                put("height", TARGET_HEIGHT)
                put("targetFps", intent.getIntExtra(EXTRA_TARGET_FPS, 0))
                put("deferSurfaceCreation", false)
                put("workDir", workDir.absolutePath)
                put("dxvkLogPath", File(workDir, "dxvk.log").absolutePath)
            }
            if (!NativeGfx.nativeStart(holder.surface, cfg.toString())) {
                failAndRecord("nativeStart returned false")
                return
            }
            startWatchdog()
        } else {
            Thread({ NativeGfx.nativeSetSurface(holder.surface) }, "m2a-resume").start()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (skipNextSurfaceChanged) { skipNextSurfaceChanged = false; return }
        if (!started.get() || stopping.get()) return
        Thread({ NativeGfx.nativeSetSurface(holder.surface) }, "m2a-resize").start()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (!started.get() || stopping.get()) return
        val t = Thread({ NativeGfx.nativeSetSurface(null) }, "m2a-detach")
        t.start()
        t.join(DETACH_WAIT_MS)
    }

    private fun startWatchdog() {
        val now = System.currentTimeMillis()
        lastFrameProgressMs = now
        initStageSinceMs = now
        Thread({
            while (!stopping.get()) {
                val s = runCatching { JSONObject(NativeGfx.nativeStatus()) }.getOrNull()
                if (s != null) {
                    val stage = s.optString("stage", "idle")
                    val frames = s.optLong("frames", 0L)
                    val fpsAvg = s.optDouble("fpsAvg", 0.0)
                    val p99 = s.optDouble("frameMsP99", 0.0)
                    val sg = s.optInt("surfaceGen", 0)
                    val err = if (s.isNull("lastError")) null else s.optString("lastError")
                    lastStage = stage; lastFrames = frames; lastFpsAvg = fpsAvg
                    lastFrameMsP99 = p99; lastSurfaceGen = sg
                    if (!err.isNullOrEmpty()) lastError = err

                    val t = System.currentTimeMillis()
                    if (stage == "running") {
                        initStageSinceMs = t
                        if (frames > lastProgressFrameCount) {
                            lastProgressFrameCount = frames; lastFrameProgressMs = t
                        } else if (t - lastFrameProgressMs >= WATCHDOG_MS) {
                            failAndRecord("heartbeat_timeout_30s@stage:$stage,frames:$frames")
                            killGfxProcess(); return@Thread
                        }
                        if (frames >= 15 && !pixelCopyDone.get() && pixelCopyInFlight.compareAndSet(false, true)) {
                            runTwoFramePixelCopy()
                        }
                    } else if (stage == "paused") {
                        lastFrameProgressMs = t; initStageSinceMs = t
                    } else if (stage == "error") {
                        failAndRecord(err ?: "error@stage:${readStageFile()}")
                        return@Thread
                    } else if (t - initStageSinceMs >= WATCHDOG_MS) {
                        failAndRecord("init_timeout_30s@stage:$stage")
                        killGfxProcess(); return@Thread
                    }

                    val passed = frames >= PASS_FRAMES && lastError == null && pixelCopyPass
                    writeM2Json(passed, null)
                    mainHandler.post {
                        hudText.text = "M2a [${if (passed) "PASS" else stage}] f=$frames " +
                            "fps=%.1f p99=%.1fms sg=$sg pc=$pixelCopyDetail".format(Locale.US, fpsAvg, p99) +
                            if (lastError != null) "\nERR: $lastError" else ""
                    }
                }
                try { Thread.sleep(500L) } catch (_: InterruptedException) { return@Thread }
            }
        }, "m2a-watchdog").apply { isDaemon = true; start() }
    }

    private fun runTwoFramePixelCopy() {
        mainHandler.post {
            val b1 = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888)
            PixelCopy.request(surfaceView, b1, { r1 ->
                if (r1 != PixelCopy.SUCCESS) {
                    pixelCopyDetail = "fail1($r1)"; pixelCopyDone.set(true); pixelCopyInFlight.set(false)
                    b1.recycle(); return@request
                }
                mainHandler.postDelayed({
                    val b2 = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888)
                    PixelCopy.request(surfaceView, b2, { r2 ->
                        if (r2 != PixelCopy.SUCCESS) {
                            pixelCopyDetail = "fail2($r2)"
                        } else {
                            val nb1 = nonBlackRatio(b1); val nb2 = nonBlackRatio(b2)
                            val diff = diffRatio(b1, b2)
                            val ok = nb1 > 0.05 && nb2 > 0.05 && diff > 0.005
                            pixelCopyPass = ok
                            pixelCopyDetail = "%.2f/%.2f d=%.3f %s".format(Locale.US, nb1, nb2, diff, if (ok) "OK" else "FAIL")
                            Log.i(TAG, "PixelCopy: $pixelCopyDetail")
                        }
                        b1.recycle(); b2.recycle()
                        pixelCopyDone.set(true); pixelCopyInFlight.set(false)
                    }, mainHandler)
                }, 500L)
            }, mainHandler)
        }
    }

    private fun nonBlackRatio(b: Bitmap): Double {
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        var lit = 0
        for (c in px) if (Color.red(c) > 8 || Color.green(c) > 8 || Color.blue(c) > 8) lit++
        return lit.toDouble() / px.size
    }

    private fun diffRatio(a: Bitmap, b: Bitmap): Double {
        val pa = IntArray(a.width * a.height); val pb = IntArray(b.width * b.height)
        a.getPixels(pa, 0, a.width, 0, 0, a.width, a.height)
        b.getPixels(pb, 0, b.width, 0, 0, b.width, b.height)
        var d = 0
        for (i in pa.indices) {
            if (kotlin.math.abs(Color.red(pa[i]) - Color.red(pb[i])) +
                kotlin.math.abs(Color.green(pa[i]) - Color.green(pb[i])) +
                kotlin.math.abs(Color.blue(pa[i]) - Color.blue(pb[i])) > 12) d++
        }
        return d.toDouble() / pa.size
    }

    private fun failAndRecord(reason: String) {
        lastError = reason; crashCount += 1
        prefs.edit().putInt(crashPrefKey(), crashCount).putBoolean(KEY_ACTIVE_RUN_FLAG, false).apply()
        Log.e(TAG, "M2a fail: $reason")
        writeM2Json(false, reason)
        mainHandler.post { hudText.text = "M2a FAIL: $reason" }
    }

    private fun stopAndExport(shareAfter: Boolean) {
        if (!stopping.compareAndSet(false, true)) return
        exportBtn.isEnabled = false; stopBtn.isEnabled = false
        hudText.text = "Stopping & exporting..."
        Thread({
            if (started.get()) {
                val st = Thread({ NativeGfx.nativeStop() }, "m2a-stop")
                st.start(); st.join(5_000L)
            }
            prefs.edit().putBoolean(KEY_ACTIVE_RUN_FLAG, false).apply()
            val passed = lastFrames >= PASS_FRAMES && lastError == null && pixelCopyPass
            writeM2Json(passed, lastError)
            if (shareAfter) {
                val logcat = runCatching {
                    ProcessBuilder("logcat", "-d", "-v", "time").redirectErrorStream(true)
                        .start().inputStream.bufferedReader().readText()
                }.getOrDefault("")
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                val zipFile = File(exportDir, "dmc3-m2a-$stamp.zip")
                if (NativeDiag.exportM2Zip(m2JsonFile.absolutePath, stageFile.absolutePath, logcat, zipFile.absolutePath)) {
                    mainHandler.post {
                        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", zipFile)
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "application/zip"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(share, "Share M2a Bundle"))
                        mainHandler.postDelayed({ killGfxProcess() }, 1500L)
                    }
                    return@Thread
                }
            }
            killGfxProcess()
        }, "m2a-exit").start()
    }

    private fun writeM2Json(passed: Boolean, exitDetail: String?) {
        val ts = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
        val obj = JSONObject().apply {
            put("schema", 1); put("gate", GATE); put("appVersion", appVersion)
            put("timestampUtc", ts); put("driverPath", DRIVER_LIB); put("driverSha256", driverSha256)
            put("model", Build.MODEL ?: "unknown"); put("android", Build.VERSION.RELEASE ?: "unknown")
            put("sdkInt", Build.VERSION.SDK_INT); put("stage", lastStage)
            put("stageBreadcrumb", readStageFile()); put("frames", lastFrames)
            put("fpsAvg", lastFpsAvg); put("frameMsP99", lastFrameMsP99)
            put("surfaceGen", lastSurfaceGen); put("pixelCopyPass", pixelCopyPass)
            put("pixelCopyDetail", pixelCopyDetail); put("rebootDetected", rebootDetected)
            put("crashCount", crashCount); put("passed", passed)
            put("lastError", exitDetail ?: lastError ?: JSONObject.NULL)
        }
        val tmp = File(m2JsonFile.parentFile, "${m2JsonFile.name}.tmp")
        runCatching {
            FileOutputStream(tmp).use { it.write(obj.toString(2).toByteArray()); it.flush(); it.fd.sync() }
            if (!tmp.renameTo(m2JsonFile)) { m2JsonFile.delete(); tmp.renameTo(m2JsonFile) }
        }
    }

    private fun readStageFile() = if (stageFile.exists()) runCatching { stageFile.readText().trim() }.getOrDefault("unknown") else "missing"
    private fun readBootCount() = runCatching { Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1)
    private fun crashPrefKey() = "m2_crash_${driverSha256}_${appVersion}_$GATE"
    private fun killGfxProcess() { finish(); Process.killProcess(Process.myPid()) }

    companion object {
        private const val TAG = "DMC3D3D9"
        private const val PREFS_NAME = "dmc3_m2_prefs"
        private const val KEY_ACTIVE_RUN_FLAG = "m2_active_run"
        private const val KEY_ACTIVE_BOOT_COUNT = "m2_active_boot_count"
        private const val GATE = "m2a"
        private const val DRIVER_LIB = "libvulkan_panfrost.so"
        private const val TARGET_WIDTH = 854
        private const val TARGET_HEIGHT = 480
        const val EXTRA_TARGET_FPS = "target_fps"
        private const val PASS_FRAMES = 300L
        private const val WATCHDOG_MS = 30_000L
        private const val DETACH_WAIT_MS = 5_000L
        private const val MAX_CRASHES = 2
    }
}
