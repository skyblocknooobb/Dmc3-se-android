package com.dmc3recomp.probe

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

/**
 * M1 Vulkan probe launcher UI.
 * Runs panvk-kbase and system-vk sequentially, each in a fresh `:probe` process
 * guarded by a 30-second hang watchdog and a 2-crash circuit breaker keyed by
 * driver sha256 + appVersion.
 */
class MainActivity : AppCompatActivity() {

    private data class DriverSpec(
        val id: String,
        val source: String,
        val driverPath: String?,
        val expectedTierHint: String
    )

    private lateinit var statusView: TextView
    private lateinit var outputView: TextView
    private lateinit var runBtn: Button
    private lateinit var exportBtn: Button

    private val executor = Executors.newSingleThreadExecutor()
    private val probeRootDir by lazy { File(filesDir, "probe").apply { mkdirs() } }
    private val exportDir by lazy { File(filesDir, "exports").apply { mkdirs() } }
    private val probeJsonFile by lazy { File(filesDir, "probe.json") }
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val title = TextView(this).apply {
            text = "DMC3SE M1 Vulkan Probe"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
        }
        statusView = TextView(this).apply {
            text = "Ready — Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), " +
                "pageSize=${readHostPageSize()}"
            setPadding(0, pad / 2, 0, pad / 2)
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        runBtn = Button(this).apply {
            text = "Run Probe"
            setOnClickListener { startProbeSuite() }
        }
        exportBtn = Button(this).apply {
            text = "Export Zip"
            isEnabled = probeJsonFile.exists()
            setOnClickListener { exportBundle() }
        }
        btnRow.addView(runBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        btnRow.addView(exportBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val fpsModes = intArrayOf(0, 60, 30, 90)
        val fpsLabels = arrayOf("FPS: Max", "FPS: 60", "FPS: 30", "FPS: 90")
        var fpsIdx = 0
        var fpsCap = 0
        val fpsBtn = Button(this).apply { text = fpsLabels[0]; setOnClickListener { fpsIdx = (fpsIdx + 1) % fpsModes.size; fpsCap = fpsModes[fpsIdx]; text = fpsLabels[fpsIdx] } }
        btnRow.addView(fpsBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val m2aBtn = Button(this).apply { text = "M2a Test"; setOnClickListener { startActivity(Intent(this@MainActivity, com.dmc3recomp.gfx.M2aActivity::class.java).putExtra(com.dmc3recomp.gfx.M2aActivity.EXTRA_TARGET_FPS, fpsCap)) } }
        btnRow.addView(m2aBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        outputView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(0, pad / 2, 0, pad)
            text = if (probeJsonFile.exists()) probeJsonFile.readText() else "Tap 'Run Probe' to test drivers."
        }
        val scroll = ScrollView(this).apply { addView(outputView) }

        root.addView(title)
        root.addView(statusView)
        root.addView(btnRow)
        root.addView(scroll, LinearLayout.LayoutParams(
        root.addView(m2bBtn)
