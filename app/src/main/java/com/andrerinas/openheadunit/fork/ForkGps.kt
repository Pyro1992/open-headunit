package com.andrerinas.openheadunit.fork

import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Fork-only GPS test options and live diagnostics. Every option defaults to upstream behaviour;
 * they live in their own preferences file so upstream merges never touch them.
 */
object ForkGps {

    private const val PREFS = "fork_gps"
    private const val KEY_SOURCE = "source"
    private const val KEY_SYSTEM_TIME = "system_time"
    private const val KEY_RETRY_START = "retry_start"

    enum class Source { STANDARD, GPS_AND_PASSIVE, FUSED }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun source(context: Context): Source =
        runCatching { Source.valueOf(prefs(context).getString(KEY_SOURCE, Source.STANDARD.name)!!) }
            .getOrDefault(Source.STANDARD)

    fun setSource(context: Context, s: Source) = prefs(context).edit().putString(KEY_SOURCE, s.name).apply()

    /** Stamp fixes sent to the phone with this unit's clock instead of the GNSS time. */
    fun useSystemTime(context: Context): Boolean = prefs(context).getBoolean(KEY_SYSTEM_TIME, false)
    fun setUseSystemTime(context: Context, v: Boolean) = prefs(context).edit().putBoolean(KEY_SYSTEM_TIME, v).apply()

    /** Keep retrying the subscription when the provider was off or permission missing at session start. */
    fun retryStart(context: Context): Boolean = prefs(context).getBoolean(KEY_RETRY_START, false)
    fun setRetryStart(context: Context, v: Boolean) = prefs(context).edit().putBoolean(KEY_RETRY_START, v).apply()

    /** The providers GpsLocation subscribes to; STANDARD is exactly upstream's single GPS provider. */
    fun providers(context: Context): List<String> = when (source(context)) {
        Source.STANDARD -> listOf(LocationManager.GPS_PROVIDER)
        Source.GPS_AND_PASSIVE -> listOf(LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)
        Source.FUSED -> if (Build.VERSION.SDK_INT >= 31) listOf(LocationManager.FUSED_PROVIDER)
                        else listOf(LocationManager.GPS_PROVIDER)
    }

    /** What actually goes to the phone: the fix itself, or a copy carrying this unit's clock. */
    fun forPhone(context: Context, location: Location): Location {
        if (!useSystemTime(context)) return location
        return Location(location).apply {
            time = System.currentTimeMillis()
            if (Build.VERSION.SDK_INT >= 17) elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }
    }

    // ---- live diagnostics (process-wide, read by the dialog) ----

    @Volatile var startResult: String = "noch nicht gestartet (keine Android-Auto-Verbindung)"
    @Volatile var subscribedProviders: List<String> = emptyList()
    @Volatile var fixCount = 0
    @Volatile var lastFix: Location? = null
    @Volatile var lastFixAtMs = 0L
    @Volatile var sentCount = 0
    @Volatile var lastSentAtMs = 0L
    @Volatile var phoneRequestedAtMs = 0L
    @Volatile var announced: Boolean? = null

    fun onStart(result: String, providers: List<String>) {
        startResult = result
        subscribedProviders = providers
        AppLog.i("ForkGps: start -> $result providers=$providers")
    }

    fun onStop() {
        startResult = "gestoppt (Verbindung beendet)"
        subscribedProviders = emptyList()
    }

    /** True when [location] repeats the previous fix (the passive provider echoes GPS fixes). */
    fun isDuplicate(location: Location): Boolean {
        val prev = lastFix ?: return false
        return prev.time == location.time && prev.latitude == location.latitude && prev.longitude == location.longitude
    }

    fun onFix(location: Location) {
        fixCount++
        lastFix = location
        lastFixAtMs = SystemClock.elapsedRealtime()
    }

    fun onSent() {
        sentCount++
        lastSentAtMs = SystemClock.elapsedRealtime()
    }

    fun onPhoneRequested(announces: Boolean) {
        phoneRequestedAtMs = SystemClock.elapsedRealtime()
        announced = announces
    }

    fun ageText(atMs: Long): String {
        if (atMs == 0L) return "nie"
        val s = (SystemClock.elapsedRealtime() - atMs) / 1000
        return if (s < 120) "vor ${s}s" else "vor ${s / 60} min"
    }
}
