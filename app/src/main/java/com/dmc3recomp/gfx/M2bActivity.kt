package com.dmc3recomp.gfx

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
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
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class M2bActivity : AppCompatActivity(), SurfaceHolder.Callback {
    private lateinit var surfaceView: SurfaceView
    private lateinit var hudText: TextView
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workDir by lazy { File(filesDir, "m2b/run_${System.currentTimeMillis()}").apply { mkdirs() } }
    private val m2bJsonFile by lazy { File(filesDir, "m2b.json") }
    private val started = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private var initialCallbackSkipped = false
    private var pixelCopyDone = false
    private var pixelCopyPass = false
    private var pixelCopyDetail = "pending"
    private var targetFps = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        targetFps = intent.getIntExtra("targetFps", 0)
        val root = FrameLayout(this)
        surfaceView = SurfaceView(this)
        surfaceView.holder.setFixedSize(854, 480)
        surfaceView.holder.addCallback(this)
        root.addView(surfaceView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0x99000000.toInt())
            setPadding(24, 16, 24, 16)
        }
        hudText = TextView(this).apply {
            setTextColor(Color.WHITE)
            typeface = Typeface.MONOSPACE
            textSize = 11f
            text = "M2b DXVK DXT1/DXT5 starting..."
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val exportBtn = Button(this).apply {
            text = "Export M2b"
            setOnClickListener { exportZip() }
        }
        val stopBtn = Button(this).apply {
            text = "Stop"
            setOnClickListener { shutdownAndKill() }
        }
        row.addView(exportBtn)
        row.addView(stopBtn)
        overlay.addView(hudText)
        overlay.addView(row)
        root.addView(overlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START))
        setContentView(root)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (!started.compareAndSet(false, true)) return
        val ok = NativeM2b.nativeStart(holder.surface, workDir.absolutePath, targetFps)
        if (!ok) {
            hudText.text = "M2b nativeStart returned false"
            return
        }
        startPollLoop()
        mainHandler.postDelayed({ runPixelCopyCheck() }, 1200)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (!initialCallbackSkipped) {
            initialCallbackSkipped = true
            return
        }
        if (started.get() && !stopping.get()) {
            NativeM2b.nativeSetSurface(holder.surface)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (started.get() && !stopping.get()) {
            NativeM2b.nativeSetSurface(null)
        }
    }

    private fun startPollLoop() {
        val r = object : Runnable {
            override fun run() {
                if (stopping.get()) return
                val raw = NativeM2b.nativeStatus()
                val obj = JSONObject(raw)
                val frames = obj.optLong("frames", 0)
                val fps = obj.optDouble("fpsAvg", 0.0)
                val p99 = obj.optDouble("frameMsP99", 0.0)
                val stage = obj.optString("stage", "?")
                val err = if (obj.isNull("lastError")) null else obj.optString("lastError")
                hudText.text = "M2b DXVK | stage=$stage | frames=$frames | fps=%.2f | p99=%.2fms\nPixelCopy: $pixelCopyDetail\nerr=${err ?: "none"}".format(fps, p99)
                writeReport(obj)
                mainHandler.postDelayed(this, 350)
            }
        }
        mainHandler.post(r)
    }

    private fun runPixelCopyCheck() {
        if (pixelCopyDone || stopping.get()) return
        val b1 = Bitmap.createBitmap(854, 480, Bitmap.Config.ARGB_8888)
        PixelCopy.request(surfaceView, b1, { res1 ->
            if (res1 != PixelCopy.SUCCESS) {
                pixelCopyDetail = "fail1=$res1"
                pixelCopyDone = true
                return@request
            }
            mainHandler.postDelayed({
                val b2 = Bitmap.createBitmap(854, 480, Bitmap.Config.ARGB_8888)
                PixelCopy.request(surfaceView, b2, { res2 ->
                    if (res2 != PixelCopy.SUCCESS) {
                        pixelCopyDetail = "fail2=$res2"
                        pixelCopyDone = true
                        return@request
                    }
                    var nb1 = 0; var nb2 = 0; var diff = 0; var total = 0
                    for (y in 0 until 480 step 4) {
                        for (x in 0 until 854 step 4) {
                            val p1 = b1.getPixel(x, y)
                            val p2 = b2.getPixel(x, y)
                            if ((p1 and 0xFFFFFF) != 0) nb1++
                            if ((p2 and 0xFFFFFF) != 0) nb2++
                            if (p1 != p2) diff++
                            total++
                        }
                    }
                    val r1 = nb1.toDouble() / total
                    val r2 = nb2.toDouble() / total
                    val dr = diff.toDouble() / total
                    pixelCopyPass = r1 > 0.5 && r2 > 0.5 && dr > 0.002
                    pixelCopyDetail = "%.2f/%.2f d=%.3f %s".format(r1, r2, dr, if (pixelCopyPass) "OK" else "FAIL")
                    pixelCopyDone = true
                    Log.i("DMC3M2B", "PixelCopy: $pixelCopyDetail")
                }, mainHandler)
            }, 500)
        }, mainHandler)
    }

    private fun writeReport(obj: JSONObject) {
        val out = JSONObject().apply {
            put("gate", "m2b")
            put("model", Build.MODEL)
            put("android", Build.VERSION.RELEASE)
            put("stage", obj.optString("stage"))
            put("frames", obj.optLong("frames"))
            put("fpsAvg", obj.optDouble("fpsAvg"))
            put("frameMsP99", obj.optDouble("frameMsP99"))
            put("surfaceGen", obj.optInt("surfaceGen"))
            put("pixelCopyPass", pixelCopyPass)
            put("pixelCopyDetail", pixelCopyDetail)
            put("lastError", if (obj.isNull("lastError")) JSONObject.NULL else obj.optString("lastError"))
        }
        m2bJsonFile.writeText(out.toString(2))
    }

    private fun exportZip() {
        try {
            val outZip = File(getExternalFilesDir(null) ?: filesDir, "m2b-export.zip")
            ZipOutputStream(FileOutputStream(outZip)).use { zos ->
                listOfNotNull(
                    m2bJsonFile.takeIf { it.exists() },
                    File(workDir, "stage.txt").takeIf { it.exists() }
                ).forEach { f ->
                    zos.putNextEntry(ZipEntry(f.name))
                    f.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
                workDir.listFiles()?.filter { it.name.endsWith(".log") }?.forEach { f ->
                    zos.putNextEntry(ZipEntry(f.name))
                    f.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
                val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "threadtime"))
                zos.putNextEntry(ZipEntry("logcat.txt"))
                proc.inputStream.use { it.copyTo(zos) }
                zos.closeEntry()
            }
            Toast.makeText(this, "Saved ${outZip.absolutePath}", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun shutdownAndKill() {
        if (!stopping.compareAndSet(false, true)) return
        NativeM2b.nativeStop()
        finish()
        Process.killProcess(Process.myPid())
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!stopping.get() && started.get()) shutdownAndKill()
    }
}
