package app.zdes.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

object DeviceLocation {
    internal fun usable(point: Location) = fresh(point) && point.hasAccuracy() &&
        point.accuracy > 0f && point.accuracy <= 100f &&
        point.latitude in -90.0..90.0 && point.longitude in -180.0..180.0

    // Never hold up a photo for a long GPS fix. The same frame can be found without it.
    suspend fun forCapture(context: Context): Location? {
        return try {
            withTimeoutOrNull(1200L) {
                withContext(Dispatchers.IO) {
                    last(context)?.takeIf(::usable) ?: last(context, refresh = true)?.takeIf(::usable)
                }
            }
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    // При отозванном разрешении поиск по известным доскам работает без координат.
    @SuppressLint("MissingPermission")
    suspend fun last(context: Context, refresh: Boolean = false): Location? {
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_COARSE_LOCATION)
            != PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED) return null
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        val providers = runCatching { manager.getProviders(true) }.getOrNull()?.filter {
            it == LocationManager.GPS_PROVIDER || it == LocationManager.NETWORK_PROVIDER ||
                it == "fused"
        } ?: return null
        val cached = providers.mapNotNull { provider ->
            runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
        }.filter { usable(it) }.minByOrNull { it.accuracy }
        if (!refresh || (cached != null && cached.hasAccuracy() && cached.accuracy <= 30f)) return cached
        if (Build.VERSION.SDK_INT < 30) return cached
        val provider = listOf("fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .firstOrNull { it in providers } ?: return cached
        val location = withTimeoutOrNull(4000L) {
            suspendCancellableCoroutine<Location?> { continuation ->
                val signal = CancellationSignal()
                continuation.invokeOnCancellation { signal.cancel() }
                try {
                    manager.getCurrentLocation(provider, signal, ContextCompat.getMainExecutor(context)) {
                        continuation.resume(it)
                    }
                } catch (_: SecurityException) {
                    continuation.resume(null)
                } catch (_: IllegalArgumentException) {
                    continuation.resume(null)
                }
            }
        }
        return location?.takeIf { usable(it) } ?: cached
    }

    private fun fresh(location: Location) = location.elapsedRealtimeNanos > 0 &&
        SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos in 0L..30_000_000_000L
}
