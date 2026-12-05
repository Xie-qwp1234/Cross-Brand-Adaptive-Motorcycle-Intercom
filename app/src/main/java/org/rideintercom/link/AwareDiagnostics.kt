package org.rideintercom.link

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareSession
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

@SuppressLint("MissingPermission")
internal suspend fun checkAwareAttachment(context: Context): String {
    val manager = context.getSystemService(WifiAwareManager::class.java)
    if (manager?.isAvailable != true) return "Wi-Fi Aware 目前不可用"
    val result = CompletableDeferred<String>()
    return try {
        manager.attach(object : AttachCallback() {
            override fun onAttached(session: WifiAwareSession) {
                session.close()
                result.complete("Wi-Fi Aware 已成功附加")
            }

            override fun onAttachFailed() {
                result.complete("Wi-Fi Aware 附加失敗")
            }
        }, Handler(Looper.getMainLooper()))
        withTimeoutOrNull(7_000) { result.await() } ?: "Wi-Fi Aware 附加逾時"
    } catch (_: SecurityException) {
        "需要附近 Wi-Fi 裝置或位置權限"
    } catch (_: IllegalStateException) {
        "Wi-Fi Aware 服務未就緒"
    }
}

@Suppress("DEPRECATION")
internal fun visibleIpNetworks(context: Context): String {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val default = manager.activeNetwork
    val transports = manager.allNetworks.mapNotNull { network ->
        val caps = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
        val type = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI_AWARE) -> "Wi-Fi Aware"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "行動網路"
            else -> return@mapNotNull null
        }
        val validation = if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "已驗證網際網路"
            else "未驗證網際網路"
        "$type · $validation${if (network == default) " · 預設" else ""}"
    }
    return transports.joinToString("\n").ifBlank { "Android 目前未回報可見的 Wi-Fi 或行動網路" }
}
