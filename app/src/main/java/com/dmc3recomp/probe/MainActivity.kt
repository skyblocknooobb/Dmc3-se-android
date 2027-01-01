package com.dmc3recomp.probe
import com.dmc3recomp.gfx.M4Activity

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
            text = "DMC3SE M1/M2a/M2b Probe"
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
        val m2aBtn = Button(this).apply {
            text = "M2a Test"
            setOnClickListener {
                startActivity(Intent(this@MainActivity, com.dmc3recomp.gfx.M2aActivity::class.java))
            }
        }
        val m2bBtn = Button(this).apply {
            text = "M2b DXVK"
            setOnClickListener {
                startActivity(Intent(this@MainActivity, com.dmc3recomp.gfx.M2bActivity::class.java))
            }
        }
        btnRow.addView(runBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        btnRow.addView(exportBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        btnRow.addView(m2aBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        btnRow.addView(m2bBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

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
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        
        val m4Btn = Button(this).apply {
            text = "Launch DMC3SE (M4)"
            setOnClickListener {
                startActivity(Intent(this@MainActivity, M4Activity::class.java))
            }
        }
        root.addView(m4Btn)
        setContentView(root)
    }

    private fun startProbeSuite() {
        runBtn.isEnabled = false
        exportBtn.isEnabled = false
        statusView.text = "Running probes (fresh :probe process per driver)..."

        executor.execute {
            val appVersion = packageManager.getPackageInfo(packageName, 0).versionName ?: "0.1.0-m1"
            val drivers = listOf(
                DriverSpec(
                    id = "panvk-kbase",
                    source = "bundled",
                    driverPath = "libvulkan_panfrost.so",
                    expectedTierHint = "A"
                ),
                DriverSpec(
                    id = "system-vk",
                    source = "system",
                    driverPath = null,
                    expectedTierHint = "B"
                )
            )

            val enrichedEntries = JSONArray()
            var detectedMaliDev = "missing"
            var detectedPageSize = readHostPageSize()

            for (spec in drivers) {
                runOnUiThread {
                    statusView.text = "Probing ${spec.id} (30s watchdog)..."
                }
                val (entry, maliDev, pageSize) = runSingleDriver(spec, appVersion)
                if (maliDev != "missing" || detectedMaliDev == "missing") {
                    detectedMaliDev = maliDev
                }
                if (pageSize > 0) {
                    detectedPageSize = pageSize
                }
                enrichedEntries.put(entry)
            }

            val deviceJson = JSONObject().apply {
                put("model", Build.MODEL ?: "unknown")
                put("soc", readSocModel())
                put("android", Build.VERSION.RELEASE ?: "unknown")
                put("sdkInt", Build.VERSION.SDK_INT)
                put("ramMB", readTotalRamMB())
                put("pageSize", detectedPageSize)
                put("maliDev", detectedMaliDev)
            }

            val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date())

            Log.i(
                TAG,
                "merging report appVersion=$appVersion pageSize=$detectedPageSize maliDev=$detectedMaliDev"
            )

            val merged = NativeDiag.mergeProbeReport(
                deviceJson = deviceJson.toString(),
                driverEntriesJson = enrichedEntries.toString(),
                appVersion = appVersion,
                timestampUtc = timestamp,
                outputPath = probeJsonFile.absolutePath
            )

            runOnUiThread {
                statusView.text = "Done — pageSize=$detectedPageSize, maliDev=$detectedMaliDev"
                outputView.text = merged
                runBtn.isEnabled = true
                exportBtn.isEnabled = true
            }
        }
    }

    private data class DriverResult(
        val json: JSONObject,
        val maliDev: String,
        val pageSize: Long
    )

    private fun runSingleDriver(spec: DriverSpec, appVersion: String): DriverResult {
        val driverSha256 = resolveDriverSha256(spec)
        val crashKey = "crash_${driverSha256}_${appVersion}"
        var crashCount = prefs.getInt(crashKey, 0)

        // Fresh workDir per driver run per CONTRACT.md #4.
        val runDir = File(probeRootDir, "${spec.id}_${System.currentTimeMillis()}").apply {
            mkdirs()
        }
        val fragmentFile = File(runDir, "fragment.json")
        val metaFile = File(runDir, "meta.txt")
        val stageFile = File(runDir, "stage.txt")

        // Ensure no leftover :probe process is hanging around before starting.
        killExistingProbeProcess()

        // Circuit breaker: skip if this exact driver hash + appVersion crashed/hung twice.
        if (crashCount >= MAX_CRASHES_BEFORE_SKIP) {
            Log.w(TAG, "skipping ${spec.id}: circuit breaker tripped ($crashCount crashes)")
            val skipped = JSONObject().apply {
                put("id", spec.id)
                put("tier", spec.expectedTierHint)
                put("source", spec.source)
                put("sha256", driverSha256)
                put("loaded", false)
                put("error", "skipped by 2-crash circuit breaker")
                put("crashed", false)
                put("crashCount", crashCount)
                put("exitDetail", "circuit_breaker_open")
            }
            return DriverResult(skipped, "missing", readHostPageSize())
        }

        val intent = Intent(this, ProbeService::class.java).apply {
            putExtra(ProbeService.EXTRA_DRIVER_ID, spec.id)
            putExtra(ProbeService.EXTRA_DRIVER_PATH, spec.driverPath)
            putExtra(ProbeService.EXTRA_WORK_DIR, runDir.absolutePath)
            putExtra(ProbeService.EXTRA_FRAGMENT_PATH, fragmentFile.absolutePath)
            putExtra(ProbeService.EXTRA_META_PATH, metaFile.absolutePath)
        }
        startService(intent)

        val startMs = System.currentTimeMillis()
        var probePid: Int? = null
        var maliDev = "missing"
        var pageSize = readHostPageSize()
        var timedOut = false

        while (!fragmentFile.exists()) {
            if (metaFile.exists()) {
                metaFile.readLines().forEach { line ->
                    when {
                        line.startsWith("pid=") -> probePid = line.substringAfter('=').toIntOrNull()
                        line.startsWith("maliDev=") -> maliDev = line.substringAfter('=')
                        line.startsWith("pageSize=") -> {
                            pageSize = line.substringAfter('=').toLongOrNull() ?: pageSize
                        }
                    }
                }
            }

            if (System.currentTimeMillis() - startMs >= WATCHDOG_TIMEOUT_MS) {
                timedOut = true
                break
            }

            // If :probe already started and died without writing fragment.json, bail immediately.
            if (probePid != null && !isPidAlive(probePid!!)) {
                break
            }

            Thread.sleep(100L)
        }

        val lastStage = if (stageFile.exists()) stageFile.readText().trim() else "unknown"

        if (fragmentFile.exists()) {
            // Give :probe a moment to self-terminate; force-kill if still alive.
            probePid?.let { if (isPidAlive(it)) Process.killProcess(it) }
            val frag = JSONObject(fragmentFile.readText())
            frag.put("source", spec.source)
            frag.put("sha256", driverSha256)
            frag.put("tier", deriveTier(spec, frag))
            frag.put("crashed", false)
            frag.put("crashCount", crashCount)
            frag.put("exitDetail", JSONObject.NULL)
            return DriverResult(frag, maliDev, pageSize)
        }

        // Hang or native crash!
        if (timedOut) {
            probePid?.let { Process.killProcess(it) }
            killExistingProbeProcess()
        }
        crashCount += 1
        prefs.edit().putInt(crashKey, crashCount).apply()

        val exitDetail = if (timedOut) "hang_timeout_30s@stage:$lastStage" else "crash@stage:$lastStage"
        Log.e(TAG, "driver=${spec.id} failed ($exitDetail) crashCount=$crashCount")

        val crashedObj = JSONObject().apply {
            put("id", spec.id)
            put("tier", spec.expectedTierHint)
            put("source", spec.source)
            put("sha256", driverSha256)
            put("loaded", false)
            put("error", exitDetail)
            put("crashed", true)
            put("crashCount", crashCount)
            put("exitDetail", exitDetail)
        }
        return DriverResult(crashedObj, maliDev, pageSize)
    }

    private fun deriveTier(spec: DriverSpec, frag: JSONObject): String {
        if (spec.id == "panvk-kbase") return "A"
        val api = frag.optString("apiVersion", "")
        val complete = frag.optJSONArray("missingDxvk262")?.length() == 0
        return if (complete && (api.startsWith("1.3") || api.startsWith("1.4"))) "B" else "C"
    }

    private fun resolveDriverSha256(spec: DriverSpec): String {
        if (spec.driverPath == null) return "system-vk"
        val libFile = File(applicationInfo.nativeLibraryDir, spec.driverPath)
        val hash = NativeDiag.sha256File(libFile.absolutePath)
        return hash.ifEmpty { "missing:${spec.driverPath}" }
    }

    private fun isPidAlive(pid: Int): Boolean {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return am.runningAppProcesses?.any { it.pid == pid } == true
    }

    private fun killExistingProbeProcess() {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val probeProcName = "$packageName:probe"
        am.runningAppProcesses?.forEach { proc ->
            if (proc.processName == probeProcName) {
                Process.killProcess(proc.pid)
            }
        }
    }

    private fun exportBundle() {
        if (!probeJsonFile.exists()) return
        executor.execute {
            val logcatText = runCatching {
                val proc = ProcessBuilder(
                    "logcat", "-d", "-v", "time",
                    "DMC3RuntimeProbe:V", "DMC3Launcher:V", "*:S"
                ).redirectErrorStream(true).start()
                proc.inputStream.bufferedReader().readText()
            }.getOrDefault("")

            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val zipFile = File(exportDir, "dmc3-m1-probe-$stamp.zip")
            val ok = NativeDiag.exportDiagnosticZip(
                probeJsonPath = probeJsonFile.absolutePath,
                logcatText = logcatText,
                zipPath = zipFile.absolutePath
            )

            runOnUiThread {
                if (!ok) {
                    Toast.makeText(this, "Failed to build diagnostic zip", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", zipFile)
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "application/zip"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(share, "Share M1 Probe Bundle"))
            }
        }
    }

    private fun readSocModel(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL ?: Build.HARDWARE ?: "unknown"
        } else {
            Build.HARDWARE ?: "unknown"
        }
    }

    private fun readTotalRamMB(): Long {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return mi.totalMem / (1024L * 1024L)
    }

    private fun readHostPageSize(): Long = Os.sysconf(OsConstants._SC_PAGESIZE)

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "DMC3Launcher"
        private const val PREFS_NAME = "dmc3_m1_probe_prefs"
        private const val WATCHDOG_TIMEOUT_MS = 30_000L
        private const val MAX_CRASHES_BEFORE_SKIP = 2
    }
}
