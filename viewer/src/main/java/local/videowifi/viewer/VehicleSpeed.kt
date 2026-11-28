package local.videowifi.viewer

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.math.roundToInt

internal class VehicleSpeed(context: Context, private val report: (Int?) -> Unit) {
    private val manager = context.getSystemService(LocationManager::class.java)
    private val executor = context.mainExecutor
    private val handler = Handler(Looper.getMainLooper())
    private val listener = LocationListener(::onLocation)
    private val clear = Runnable { report(null) }
    private val referenceFixes = mutableMapOf<String, Location>()
    private var precise: Boolean? = null
    private var lastReadingMs = 0L
    private var measuredUntilMs = 0L

    val locationEnabled get() = manager?.isLocationEnabled == true

    @SuppressLint("MissingPermission") // ViewerActivity checks both location permissions before starting.
    fun start(precise: Boolean) {
        val locations = manager ?: return
        if (this.precise == precise) return
        stop()
        this.precise = precise
        for (provider in PROVIDERS) {
            if ((!precise && provider == LocationManager.GPS_PROVIDER) || !locations.hasProvider(provider)) continue
            val interval = if (provider == LocationManager.NETWORK_PROVIDER) 2_000L else 1_000L
            try {
                locations.requestLocationUpdates(provider, interval, 0f, executor, listener)
            } catch (_: SecurityException) {
                // Location access can change during registration.
            } catch (_: IllegalArgumentException) {
                // A provider can disappear during registration.
            }
        }
    }

    fun stop() {
        if (precise == null) return
        precise = null
        manager?.removeUpdates(listener)
        handler.removeCallbacks(clear)
        referenceFixes.clear()
        lastReadingMs = 0L
        measuredUntilMs = 0L
        report(null)
    }

    private fun onLocation(fix: Location) {
        if (precise == null) return
        val timeMs = fix.elapsedRealtimeMillis
        val nowMs = SystemClock.elapsedRealtime()
        val ageMs = nowMs - timeMs
        if (timeMs <= lastReadingMs || ageMs !in 0 until STALE_AFTER_MS) return

        val measured = fix.speed.takeIf {
            fix.hasSpeed() && it.isFinite() && it >= 0f &&
                (!fix.hasSpeedAccuracy() || fix.speedAccuracyMetersPerSecond in 0f..3f)
        }
        val speed = measured ?: if (nowMs >= measuredUntilMs) estimate(fix) else null
        if (speed == null) return
        if (measured != null) measuredUntilMs = timeMs + STALE_AFTER_MS

        lastReadingMs = timeMs
        report((speed * 3.6f).roundToInt())
        handler.removeCallbacks(clear)
        handler.postDelayed(clear, STALE_AFTER_MS - ageMs)
    }

    private fun estimate(fix: Location): Float? {
        if (!fix.hasAccuracy() || fix.accuracy !in 0f..25f) return null
        val provider = fix.provider ?: return null
        val previous = referenceFixes[provider]
        if (previous == null || fix.elapsedRealtimeMillis - previous.elapsedRealtimeMillis > 10_000) {
            referenceFixes[provider] = fix
            return null
        }
        val elapsedMs = fix.elapsedRealtimeMillis - previous.elapsedRealtimeMillis
        if (elapsedMs < 2_000) return null
        val distance = previous.distanceTo(fix)
        // Position changes inside the two accuracy radii do not establish movement.
        if (distance <= previous.accuracy + fix.accuracy) return null
        referenceFixes[provider] = fix
        return (distance * 1_000f / elapsedMs).takeIf { it in 0f..100f }
    }

    private companion object {
        const val STALE_AFTER_MS = 4_000L
        val PROVIDERS = listOf(LocationManager.GPS_PROVIDER, LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER)
    }
}
