package app.zdes.data

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

object DeviceLocation {
    // При отозванном разрешении поиск по известным доскам работает без координат.
    @SuppressLint("MissingPermission")
    suspend fun last(context: Context, refresh: Boolean = false): Location? {
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        val providers = manager.getProviders(true).filter {
            it == LocationManager.GPS_PROVIDER || it == LocationManager.NETWORK_PROVIDER ||
                it == "fused"
        }
        val cached = providers.mapNotNull { provider ->
            runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
        }.filter { fresh(it) }.minByOrNull { if (it.hasAccuracy()) it.accuracy else Float.MAX_VALUE }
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
        return location?.takeIf { fresh(it) } ?: cached
    }

    private fun fresh(location: Location) =
        SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos in 0L..30_000_000_000L
}
