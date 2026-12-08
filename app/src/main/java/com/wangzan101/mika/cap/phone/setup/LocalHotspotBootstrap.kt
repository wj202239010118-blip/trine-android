package com.wangzan101.mika.cap.phone.setup

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 无外部 Wi-Fi 时临时开一个本地热点，让 Android 的无线调试条件成立。
 *
 * 热点只在一次恢复尝试期间存在；拿到 [WifiManager.LocalOnlyHotspotReservation] 后执行 [withHotspot]，
 * 无论成没成都会关闭。它不扫描周边网络，也不把热点当作长期网络。
 */
class LocalHotspotBootstrap(private val context: Context) {
    fun requiredPermission(): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.NEARBY_WIFI_DEVICES else null

    fun permitted(): Boolean {
        val permission = requiredPermission() ?: return true
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    suspend fun <T> withHotspot(timeoutMs: Long = START_TIMEOUT_MS, block: suspend () -> T): T? {
        if (!permitted()) return null
        val wifi = context.getSystemService(WifiManager::class.java) ?: return null
        val started = CompletableDeferred<WifiManager.LocalOnlyHotspotReservation?>()
        val callback = object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                if (!started.complete(reservation)) reservation.close()
            }

            override fun onStopped() {
                started.complete(null)
            }

            override fun onFailed(reason: Int) {
                started.complete(null)
            }
        }
        @Suppress("DEPRECATION")
        runCatching { wifi.startLocalOnlyHotspot(callback, Handler(Looper.getMainLooper())) }.getOrElse { return null }
        val reservation = withTimeoutOrNull(timeoutMs) { started.await() } ?: run {
            started.cancel()
            return null
        }
        return try {
            block()
        } finally {
            runCatching { reservation.close() }
        }
    }

    private companion object {
        const val START_TIMEOUT_MS = 15_000L
    }
}
