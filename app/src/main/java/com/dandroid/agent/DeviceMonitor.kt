package com.dandroid.agent

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import java.io.File

/**
 * What an app can read about its own cost without root: RAM, the QVAC worker's resident memory,
 * the thermal state and battery temperature. GPU load counters are root-only on MediaTek
 * (/sys/kernel/ged is denied), so GPU utilisation is measured from adb with Perfetto instead
 * (scripts/bench-gpu.sh).
 */
class DeviceMonitor(context: Context) {
    private val app = context.applicationContext
    private val activities = app.getSystemService(ActivityManager::class.java)!!
    private val power = app.getSystemService(PowerManager::class.java)!!

    data class Snapshot(
        val availMb: Long,
        val totalMb: Long,
        val lowMemory: Boolean,
        /** Resident and swapped memory of the QVAC worker process, or -1 when it isn't running. */
        val workerRssMb: Long,
        val workerSwapMb: Long,
        /** PowerManager.THERMAL_STATUS_*: 0 none … 6 shutdown. */
        val thermalStatus: Int,
        /** Forecast headroom in 10 s; 1.0 means throttling. NaN when the phone doesn't report it. */
        val headroom: Float,
        val batteryC: Float,
    ) {
        override fun toString() = "ram ${availMb}/${totalMb}MB free${if (lowMemory) " LOW" else ""}, " +
            "worker ${workerRssMb}MB rss+${workerSwapMb}MB swap, thermal $thermalStatus " +
            "headroom ${"%.2f".format(headroom)}, battery ${"%.1f".format(batteryC)}°C"
    }

    fun snapshot(): Snapshot {
        val memory = ActivityManager.MemoryInfo().also(activities::getMemoryInfo)
        val worker = workerPid()?.let(::procStatus)
        val battery = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return Snapshot(
            availMb = memory.availMem / MB,
            totalMb = memory.totalMem / MB,
            lowMemory = memory.lowMemory,
            workerRssMb = worker?.get("VmRSS") ?: -1,
            workerSwapMb = worker?.get("VmSwap") ?: -1,
            thermalStatus = power.currentThermalStatus,
            headroom = runCatching { power.getThermalHeadroom(10) }.getOrDefault(Float.NaN),
            batteryC = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f,
        )
    }

    /** Free RAM the phone could give a load right now, counting what the kernel can reclaim. */
    fun availableBytes(): Long = ActivityManager.MemoryInfo().also(activities::getMemoryInfo).availMem

    fun workerPid(): Int? = activities.runningAppProcesses.orEmpty()
        .firstOrNull { it.processName == app.packageName + ":qvac_worker" }?.pid

    /** VmRSS/VmSwap in MB from /proc/<pid>/status; readable because the worker runs as our uid. */
    private fun procStatus(pid: Int): Map<String, Long>? = runCatching {
        File("/proc/$pid/status").readLines().mapNotNull { line ->
            val key = line.substringBefore(':')
            if (key != "VmRSS" && key != "VmSwap") return@mapNotNull null
            key to (line.substringAfter(':').trim().substringBefore(' ').toLong() / 1024)
        }.toMap()
    }.getOrNull()

    companion object { private const val MB = 1_048_576L }
}
