package com.dmc3recomp.probe

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * Runs a single Vulkan driver probe inside android:process=":probe" (non-isolated
 * so /dev/mali0 remains accessible), writes result fragment + meta atomically,
 * and kills its own process so Android cannot reuse dirty dlopen state.
 */
class ProbeService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopAndKill()
            return START_NOT_STICKY
        }

        val driverId = intent.getStringExtra(EXTRA_DRIVER_ID) ?: run {
            stopAndKill()
            return START_NOT_STICKY
        }
        val driverPath = intent.getStringExtra(EXTRA_DRIVER_PATH)
        val workDirPath = intent.getStringExtra(EXTRA_WORK_DIR) ?: run {
            stopAndKill()
            return START_NOT_STICKY
        }
        val fragmentPath = intent.getStringExtra(EXTRA_FRAGMENT_PATH) ?: run {
            stopAndKill()
            return START_NOT_STICKY
        }
        val metaPath = intent.getStringExtra(EXTRA_META_PATH) ?: run {
            stopAndKill()
            return START_NOT_STICKY
        }

        Thread({
            try {
                val workDir = File(workDirPath).apply { mkdirs() }
                val maliStatus = probeMaliDevice()
                val realPageSize = try {
                    NativeProbe.getRuntimePageSize()
                } catch (t: Throwable) {
                    Log.e(TAG, "getRuntimePageSize failed", t)
                    Os.sysconf(OsConstants._SC_PAGESIZE)
                }

                // Write PID + maliDev + pageSize before touching Vulkan so the host
                // watchdog knows which PID to kill if the driver hangs.
                val metaText = buildString {
                    append("pid=").append(Process.myPid()).append('\n')
                    append("maliDev=").append(maliStatus).append('\n')
                    append("pageSize=").append(realPageSize).append('\n')
                }
                writeAtomic(File(metaPath), metaText)

                Log.i(
                    TAG,
                    "start driver=$driverId path=${driverPath ?: "<system>"} " +
                        "pid=${Process.myPid()} pageSize=$realPageSize maliDev=$maliStatus"
                )

                val fragmentJson = NativeProbe.runProbe(
                    driverId = driverId,
                    driverPath = driverPath,
                    surface = null, // M1 is offscreen only per CONTRACT.md
                    workDir = workDir.absolutePath
                )

                writeAtomic(File(fragmentPath), fragmentJson)
                Log.i(TAG, "finished driver=$driverId fragment=$fragmentPath")
            } catch (t: Throwable) {
                Log.e(TAG, "probe exception for $driverId", t)
                val safeMsg = (t.message ?: t.javaClass.simpleName)
                    .replace('"', '\'')
                    .replace('\\', '\'')
                    .replace('\n', ' ')
                val fallbackJson =
                    """{"id":"$driverId","loaded":false,"error":"$safeMsg","durationMs":0}"""
                runCatching { writeAtomic(File(fragmentPath), fallbackJson) }
            } finally {
                stopAndKill()
            }
        }, "probe-$driverId").start()

        return START_NOT_STICKY
    }

    private fun probeMaliDevice(): String {
        val dev = File("/dev/mali0")
        if (!dev.exists()) return "missing"
        return try {
            val fd = Os.open("/dev/mali0", OsConstants.O_RDWR, 0)
            Os.close(fd)
            "rw"
        } catch (e: ErrnoException) {
            try {
                val fd = Os.open("/dev/mali0", OsConstants.O_RDONLY, 0)
                Os.close(fd)
                "ro"
            } catch (_: ErrnoException) {
                if (e.errno == OsConstants.EACCES || e.errno == OsConstants.EPERM) "denied" else "missing"
            }
        }
    }

    private fun writeAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun stopAndKill() {
        stopSelf()
        Process.killProcess(Process.myPid())
    }

    companion object {
        private const val TAG = "DMC3RuntimeProbe"
        const val EXTRA_DRIVER_ID = "driver_id"
        const val EXTRA_DRIVER_PATH = "driver_path"
        const val EXTRA_WORK_DIR = "work_dir"
        const val EXTRA_FRAGMENT_PATH = "fragment_path"
        const val EXTRA_META_PATH = "meta_path"
    }
}
