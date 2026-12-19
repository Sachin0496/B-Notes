package com.lenskart.bnotes.telemetry

import android.app.ActivityManager
import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong

data class LocalRoute(val useModel: Boolean, val reason: String)

data class DeviceBudget(
    val availableMb: Long, val lowMemory: Boolean, val batteryPercent: Int,
    val hot: Boolean, val qualityHold: Boolean
) {
    fun route(modelReady: Boolean, words: Int): LocalRoute = when {
        qualityHold -> LocalRoute(false, "Regression review pending")
        !modelReady -> LocalRoute(false, "Language model unavailable")
        hot -> LocalRoute(false, "Device is hot")
        lowMemory || availableMb < 1700 -> LocalRoute(false, "Low memory")
        batteryPercent in 0..14 -> LocalRoute(false, "Low battery")
        words > 1600 -> LocalRoute(false, "Long meeting · four-chunk budget")
        else -> LocalRoute(true, "Within device budget")
    }

    companion object {
        fun read(context: Context, qualityHold: Boolean): DeviceBudget {
            val am = context.getSystemService(ActivityManager::class.java)
            val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            val power = context.getSystemService(PowerManager::class.java)
            val battery = context.getSystemService(BatteryManager::class.java)
            return DeviceBudget(mem.availMem / 1_048_576, mem.lowMemory || am.isLowRamDevice,
                battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),
                Build.VERSION.SDK_INT >= 29 && power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE,
                qualityHold)
        }
    }
}

data class ImpactScenario(
    val audience: Long = 100_000_000L, val adoptionPercent: Double = 5.0,
    val monthlyHours: Double = 2.0, val cloudHourly: Double = 42.0, val supportHourly: Double = 0.0
) {
    val hours get() = audience * (adoptionPercent / 100.0) * monthlyHours
    val grossMonthly get() = hours * cloudHourly
    val netMonthly get() = grossMonthly - hours * supportHourly
}

data class RunMetrics(
    val meetingId: String, val firstPartialMs: Long?, val p95FinalLagMs: Long?,
    val stopToNotesMs: Long, val stopToPreviewMs: Long?, val batteryDropPerHour: Double?,
    val route: String, val audioSec: Double, val savedBytes: Long, val inference: String, val live: Boolean = false
)

/** Times are from the first audio actually received, including decoder startup and queuing.
 * Do not extrapolate battery from short, charging or unsupported measurements. */
class CaptureMetrics(private val battery: BatteryManager) {
    private val firstAudio = AtomicLong(-1)
    private val stop = AtomicLong(-1)
    private val firstPreview = AtomicLong(-1)
    private val firstPartial = AtomicLong(-1)
    private val delays = mutableListOf<Long>()
    private var initialCharge = -1
    @Volatile private var charging = false
    private fun now() = SystemClock.elapsedRealtime()
    private fun charge() = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
    fun received(count: Int, rate: Int) {
        if (firstAudio.compareAndSet(-1, now() - count * 1000L / rate)) {
            initialCharge = charge()
            charging = battery.isCharging
        }
    }
    fun partial() { firstPartial.compareAndSet(-1, now()) }
    fun stopped() { stop.compareAndSet(-1, now()) }
    fun preview() { firstPreview.compareAndSet(-1, now()) }
    fun finalTurn(endSec: Double): Long? {
        if (firstAudio.get() < 0) return null
        val lag = (now() - firstAudio.get() - (endSec * 1000).toLong()).coerceAtLeast(0)
        delays.add(lag)
        return lag
    }
    fun result(id: String, duration: Double, bytes: Long, route: String, inference: String): RunMetrics {
        val end = now()
        val elapsed = end - firstAudio.get()
        val endCharge = charge()
        val drop = if (elapsed >= 120_000 && !charging && !battery.isCharging &&
            initialCharge > 0 && endCharge in 1 until initialCharge)
            (initialCharge - endCharge) * 3600.0 / elapsed else null
        val stopped = stop.get().takeIf { it >= 0 } ?: end
        return RunMetrics(id, firstPartial.get().takeIf { it >= 0 }?.let { (it - firstAudio.get()).coerceAtLeast(0) },
            delays.sorted().getOrNull((delays.size * 95 - 1) / 100), (end - stopped).coerceAtLeast(0),
            firstPreview.get().takeIf { it >= 0 }?.let { (it - stopped).coerceAtLeast(0) },
            drop, route, duration, bytes, inference)
    }
}

/** Per-meeting diagnostics contain no transcript text. */
class MetricsStore(root: java.io.File) {
    private val dir = java.io.File(root, "local-runs")
    private val gson = com.google.gson.Gson()
    private fun file(id: String): java.io.File {
        require(id.matches(Regex("mtg-[A-Za-z0-9-]+")))
        return java.io.File(dir, id + ".json")
    }
    fun save(run: RunMetrics) {
        dir.mkdirs()
        file(run.meetingId).writeText(gson.toJson(run))
    }
    fun read(id: String): RunMetrics? = runCatching {
        gson.fromJson(file(id).readText(), RunMetrics::class.java)?.takeIf { it.meetingId == id }
    }.getOrNull()
    fun delete(id: String) { val target = file(id); check(!target.exists() || target.delete()) }
}
