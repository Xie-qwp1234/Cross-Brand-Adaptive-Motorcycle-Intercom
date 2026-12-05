package org.rideintercom.link

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.rideintercom.DirectDevice
import org.rideintercom.SessionStatus
import java.net.Inet4Address
import java.net.NetworkInterface

internal data class DeviceCapabilities(
    val bluetooth: Boolean,
    val leAudio: Boolean,
    val wifiDirect: Boolean,
    val wifiAware: Boolean,
    val awareAvailable: Boolean,
) {
    companion object {
        fun detect(context: Context): DeviceCapabilities {
            val pm = context.packageManager
            val audio = context.getSystemService(android.media.AudioManager::class.java)
            return DeviceCapabilities(
                pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH),
                audio.availableCommunicationDevices.any { it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET },
                pm.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT),
                pm.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE),
                context.getSystemService(WifiAwareManager::class.java)?.isAvailable == true,
            )
        }
    }
}

internal class LocalWifi(private val context: Context, private val onBearerLost: () -> Unit) : AutoCloseable {
    private val wifi = context.getSystemService(WifiManager::class.java)
    private val p2p = context.getSystemService(WifiP2pManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var hotspotResult: CompletableDeferred<Unit>? = null
    private var directResult: CompletableDeferred<String>? = null
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null
    private var owningGroup = false
    private var groupWasFormed = false
    private var closed = false

    @SuppressLint("MissingPermission")
    suspend fun hotspot(): Endpoint {
        val result = CompletableDeferred<Unit>()
        hotspotResult = result
        wifi.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(value: WifiManager.LocalOnlyHotspotReservation) {
                if (closed || result.isCancelled) {
                    value.close()
                    return
                }
                reservation = value
                val configuration = value.softApConfiguration
                SessionStatus.update { it.copy(localDetails = "Wi-Fi：${configuration.ssid}\n" +
                    "密碼：${configuration.passphrase.orEmpty()}\n" +
                    "加入者請使用 Wi-Fi 詳細資訊的閘道 IP。\n" +
                    "主機候選 IP：${privateAddresses()}") }
                result.complete(Unit)
            }

            override fun onFailed(reason: Int) {
                result.completeExceptionally(IllegalStateException("手機熱點無法啟動（$reason）"))
            }

            override fun onStopped() {
                if (!closed) {
                    SessionStatus.update { it.copy(localDetails = "手機熱點已停止") }
                    onBearerLost()
                }
            }
        }, handler)
        try {
            withTimeout(15_000) { result.await() }
        } finally {
            if (reservation == null) result.cancel()
        }
        return Endpoint(TransportKind.HOTSPOT, "ws://127.0.0.1:$RELAY_PORT")
    }

    @SuppressLint("MissingPermission")
    suspend fun direct(host: Boolean): Endpoint {
        check(context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) {
            "此手機未宣告 Wi-Fi Direct 支援"
        }
        val manager = checkNotNull(p2p) { "Wi-Fi Direct 服務不可用" }
        val result = CompletableDeferred<String>()
        directResult = result
        val current = manager.initialize(context, Looper.getMainLooper()) {
            if (!closed) result.completeExceptionally(IllegalStateException("Wi-Fi Direct 控制連線中斷"))
        }
        channel = current
        val directReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> if (!host && !result.isCompleted) {
                        manager.requestPeers(current) { peers ->
                            SessionStatus.update { it.copy(directDevices = peers.deviceList.map {
                                DirectDevice(it.deviceName.ifBlank { "附近裝置" }, it.deviceAddress)
                            }) }
                        }
                    }
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION ->
                        manager.requestConnectionInfo(current) { info ->
                            val address = info.groupOwnerAddress?.hostAddress
                            if (!info.groupFormed && groupWasFormed && !closed) {
                                groupWasFormed = false
                                onBearerLost()
                            }
                            if (info.groupFormed && address != null && info.isGroupOwner == host) {
                                groupWasFormed = true
                                SessionStatus.update { it.copy(directDevices = emptyList(),
                                    localDetails = "Wi-Fi Direct 群組主機：$address") }
                                result.complete(address)
                            }
                        }
                }
            }
        }
        receiver = directReceiver
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
        }
        androidx.core.content.ContextCompat.registerReceiver(
            context, directReceiver, filter, androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        val action = object : WifiP2pManager.ActionListener {
            override fun onSuccess() { if (host) owningGroup = true }
            override fun onFailure(reason: Int) {
                result.completeExceptionally(IllegalStateException("Wi-Fi Direct 無法啟動（$reason）"))
            }
        }
        if (host) manager.createGroup(current, action) else manager.discoverPeers(current, action)
        val address = withTimeout(if (host) 25_000 else 90_000) { result.await() }
        return Endpoint(TransportKind.WIFI_DIRECT, "ws://${if (host) "127.0.0.1" else address}:$RELAY_PORT")
    }

    @SuppressLint("MissingPermission")
    fun selectDirectPeer(address: String) {
        val current = channel ?: return
        if (SessionStatus.state.value.directDevices.none { it.address == address }) return
        p2p?.connect(current, WifiP2pConfig().apply {
            deviceAddress = address
            groupOwnerIntent = 0
        }, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                owningGroup = true
                SessionStatus.update { it.copy(message = "正在協商 Wi-Fi Direct 群組") }
            }
            override fun onFailure(reason: Int) {
                SessionStatus.update { it.copy(message = "Wi-Fi Direct 配對失敗（$reason），可重試") }
            }
        })
    }

    override fun close() {
        closed = true
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
        channel?.let { current ->
            runCatching {
                p2p?.stopPeerDiscovery(current, null)
                if (owningGroup) {
                    p2p?.cancelConnect(current, null)
                    p2p?.removeGroup(current, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() { current.close() }
                        override fun onFailure(reason: Int) { current.close() }
                    })
                    handler.postDelayed({ runCatching { current.close() } }, 3_000)
                } else current.close()
            }.onFailure { runCatching { current.close() } }
        }
        channel = null
        reservation?.close()
        reservation = null
        hotspotResult?.cancel()
        directResult?.cancel()
    }

    private fun privateAddresses(): String = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { network ->
            network.inetAddresses.toList().filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress }
                .mapNotNull { inet ->
                    val address = inet.hostAddress ?: return@mapNotNull null
                    runCatching { Endpoint(TransportKind.LOCAL_LAN, "ws://$address") }
                        .getOrNull()?.let { "${network.name} $address" }
                }
        }.distinct().joinToString(" / ").ifBlank { "Android 未回報" }
    }.getOrDefault("Android 未回報")
}
