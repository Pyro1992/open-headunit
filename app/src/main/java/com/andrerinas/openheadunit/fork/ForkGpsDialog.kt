package com.andrerinas.openheadunit.fork

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** "GPS diagnostics & test options" dialog. Texts are German on purpose: fork-only, one user. */
object ForkGpsDialog {

    @SuppressLint("MissingPermission", "SetTextI18n")
    fun show(activity: Activity) {
        val lm = activity.getSystemService(android.content.Context.LOCATION_SERVICE) as LocationManager
        val handler = Handler(Looper.getMainLooper())
        val d = activity.resources.displayMetrics.density
        val pad = (20 * d).toInt()
        val fmt = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.GERMANY)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        fun header(t: String) = TextView(activity).apply {
            text = t
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, pad / 2, 0, pad / 4)
        }.also { root.addView(it) }

        // --- options ---
        header("GPS-Quelle (wirkt ab der nächsten Verbindung)")
        val labels = mapOf(
            ForkGps.Source.STANDARD to "Standard: nur GPS-Chip (wie Original)",
            ForkGps.Source.GPS_AND_PASSIVE to "GPS-Chip + passiv (auch Positionen, die andere Apps anfordern)",
            ForkGps.Source.FUSED to "Fused (Android kombiniert GPS & Co., ab Android 12)"
        )
        val group = RadioGroup(activity)
        val current = ForkGps.source(activity)
        labels.forEach { (src, label) ->
            val rb = RadioButton(activity).apply { text = label; id = src.ordinal + 1000 }
            group.addView(rb)
            if (src == current) rb.isChecked = true
        }
        group.setOnCheckedChangeListener { _, id ->
            ForkGps.Source.values().firstOrNull { it.ordinal + 1000 == id }?.let { ForkGps.setSource(activity, it) }
        }
        root.addView(group)

        fun switch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) =
            SwitchCompat(activity).apply {
                text = label
                isChecked = checked
                setPadding(0, pad / 4, 0, pad / 4)
                setOnCheckedChangeListener { _: CompoundButton, v: Boolean -> onChange(v) }
            }.also { root.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }

        switch("Zeitstempel = Systemzeit der Unit (hilft, wenn der GPS-Chip eine falsche Uhrzeit liefert)",
            ForkGps.useSystemTime(activity)) { ForkGps.setUseSystemTime(activity, it) }
        switch("GPS-Start wiederholen, falls GPS beim Verbindungsaufbau noch aus/nicht bereit war",
            ForkGps.retryStart(activity)) { ForkGps.setRetryStart(activity, it) }

        // --- live diagnostics ---
        header("Live-Diagnose")
        val diag = TextView(activity).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
        }
        root.addView(diag)

        // Live test: own subscription + satellite status while the dialog is open.
        var testFixes = 0
        var testLast: Location? = null
        var testLastAt = 0L
        var satsUsed = -1
        var satsSeen = -1
        val testListener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                testFixes++; testLast = location; testLastAt = SystemClock.elapsedRealtime()
            }
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        var gnssCallback: Any? = null
        val hasFine = ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        var testError: String? = null
        if (hasFine) {
            try {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, testListener, Looper.getMainLooper())
            } catch (e: Exception) { testError = e.message }
            if (Build.VERSION.SDK_INT >= 24) {
                val cb = object : GnssStatus.Callback() {
                    override fun onSatelliteStatusChanged(status: GnssStatus) {
                        satsSeen = status.satelliteCount
                        satsUsed = (0 until status.satelliteCount).count { status.usedInFix(it) }
                    }
                }
                try { lm.registerGnssStatusCallback(cb, handler); gnssCallback = cb } catch (_: Exception) {}
            }
        }

        fun fixLine(l: Location?, atMs: Long): String {
            if (l == null) return "keine"
            val offsetS = (l.time - System.currentTimeMillis()) / 1000
            val sats = l.extras?.getInt("satellites", -1) ?: -1
            return "${l.provider} ${ForkGps.ageText(atMs)}, ±${if (l.hasAccuracy()) l.accuracy.toInt() else -1}m" +
                (if (l.hasSpeed()) ", ${(l.speed * 3.6f).toInt()}km/h" else "") +
                (if (sats >= 0) ", Sat=$sats" else "") +
                "\n    GPS-Zeit ${fmt.format(Date(l.time))} (Abweichung ${offsetS}s)"
        }

        fun perm(p: String) = if (ContextCompat.checkSelfPermission(activity, p) == PackageManager.PERMISSION_GRANTED) "ja" else "NEIN"

        val refresh = object : Runnable {
            override fun run() {
                val app = App.provide(activity)
                val sb = StringBuilder()
                sb.append("Option 'GPS für Navigation': ${if (app.settings.useGpsForNavigation) "an" else "AUS"}\n")
                sb.append("Berechtigung genau: ${perm(Manifest.permission.ACCESS_FINE_LOCATION)}")
                if (Build.VERSION.SDK_INT >= 29) sb.append(", immer: ${perm(Manifest.permission.ACCESS_BACKGROUND_LOCATION)}")
                sb.append("\nAnbieter: ")
                sb.append(lm.allProviders.joinToString { p -> "$p=${if (runCatching { lm.isProviderEnabled(p) }.getOrDefault(false)) "an" else "aus"}" })
                sb.append("\nSystemzeit: ${fmt.format(Date())}\n")
                sb.append("\n[Live-Test, solange dieser Dialog offen ist]\n")
                if (testError != null) sb.append("  Fehler: $testError\n")
                sb.append("  Satelliten: ${if (satsSeen < 0) "keine Daten" else "$satsUsed genutzt / $satsSeen sichtbar"}\n")
                sb.append("  Positionen: $testFixes, letzte: ${fixLine(testLast, testLastAt)}\n")
                val sys = runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull()
                sb.append("  Letzte GPS-Position im System: ${sys?.let { "±${it.accuracy.toInt()}m, ${fmt.format(Date(it.time))}" } ?: "keine"}\n")
                sb.append("\n[Android-Auto-Sitzung]\n")
                sb.append("  Verbunden: ${if (app.commManager.isConnected) "ja" else "nein"}\n")
                sb.append("  GPS-Abo: ${ForkGps.startResult}\n")
                sb.append("  Abonnierte Quellen: ${ForkGps.subscribedProviders.ifEmpty { listOf("-") }.joinToString()}\n")
                sb.append("  Handy hat Fahrzeug-Standort angefragt: ${ForkGps.ageText(ForkGps.phoneRequestedAtMs)}")
                ForkGps.announced?.let { sb.append(if (it) " (wir liefern)" else " (wir liefern NICHT)") }
                sb.append("\n  Positionen von der Unit: ${ForkGps.fixCount}, letzte: ${fixLine(ForkGps.lastFix, ForkGps.lastFixAtMs)}\n")
                sb.append("  An Handy gesendet: ${ForkGps.sentCount}, zuletzt ${ForkGps.ageText(ForkGps.lastSentAtMs)}\n")
                diag.text = sb.toString()
                handler.postDelayed(this, 1000)
            }
        }

        val scroll = ScrollView(activity).apply { addView(root) }
        MaterialAlertDialogBuilder(activity, R.style.DarkAlertDialog)
            .setTitle("GPS-Diagnose & Testoptionen")
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener {
                handler.removeCallbacks(refresh)
                runCatching { lm.removeUpdates(testListener) }
                if (Build.VERSION.SDK_INT >= 24) {
                    (gnssCallback as? GnssStatus.Callback)?.let { runCatching { lm.unregisterGnssStatusCallback(it) } }
                }
            }
            .show()
        refresh.run()
    }
}
