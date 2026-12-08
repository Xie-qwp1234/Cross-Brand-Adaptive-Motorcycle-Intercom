package org.rideintercom

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.rideintercom.audio.AudioProbe
import org.rideintercom.audio.CommunicationAudio
import org.rideintercom.link.CallConfig
import org.rideintercom.link.Endpoint
import org.rideintercom.link.HybridRideSession
import org.rideintercom.link.PeerRideSession
import org.rideintercom.link.RideSession
import org.rideintercom.link.Invitation
import org.rideintercom.link.LocalRelay
import org.rideintercom.link.LocalWifi
import org.rideintercom.link.TransportKind
import org.rideintercom.link.WebRtcCall
import org.rideintercom.link.normalizeRiderName
import org.rideintercom.ui.MainActivity

class IntercomService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var audio: CommunicationAudio? = null
    private var probe: AudioProbe? = null
    private var call: WebRtcCall? = null
    private var ride: RideSession? = null
    private var wifi: LocalWifi? = null
    private var relay: LocalRelay? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var stopping = false
    private var endMessage: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> stopSession("通話已結束")
            TONE -> probe?.tone()
            MUTE -> if (!stopping) {
                if (call != null || ride != null) {
                    val muted = !SessionStatus.state.value.muted
                    call?.mute(muted)
                    ride?.muted = muted
                    SessionStatus.update { state -> state.copy(muted = muted) }
                }
            }
            UPDATE_NAME -> if (!stopping && SessionStatus.state.value.mode == SessionMode.PEER_MESH) {
                SessionStatus.update {
                    it.copy(displayName = normalizeRiderName(intent.getStringExtra(EXTRA_DISPLAY_NAME).orEmpty()))
                }
            }
            DIRECT_PEER -> if (!stopping) intent.getStringExtra("address")?.let { address ->
                if (ride != null) ride?.selectBluetooth(address) else wifi?.selectDirectPeer(address)
            }
            RIDE_INTERNET -> if (!stopping) ride?.selectInternet()
            START -> if (!SessionStatus.state.value.active && !stopping) begin(intent)
        }
        return START_NOT_STICKY
    }

    @SuppressLint("WakelockTimeout")
    private fun begin(intent: Intent) {
        try {
            val mode = SessionMode.valueOf(intent.getStringExtra("mode").orEmpty())
            check(checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                "請授予麥克風權限"
            }
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (mode.rideRoom && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            startForeground(NOTIFICATION_ID, notification(), type)
            SessionStatus.set(IntercomState(active = true, mode = mode, message = "正在準備",
                displayName = normalizeRiderName(intent.getStringExtra(EXTRA_DISPLAY_NAME).orEmpty())))
            val power = getSystemService(PowerManager::class.java)
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RideIntercom:voice").apply {
                setReferenceCounted(false)
                acquire()
            }
            audio = CommunicationAudio(this) { stopSession("系統收回音訊焦點，通話已停止") }
            audio?.start()
            if (mode == SessionMode.PROBE) {
                probe = AudioProbe(scope) { reason -> scope.launch { stopSession(reason) } }.also { it.start() }
                SessionStatus.update { it.copy(message = "音訊驗證進行中") }
            } else scope.launch {
                try {
                    startCall(intent, mode)
                } catch (e: TimeoutCancellationException) {
                    stopSession("通訊設定逾時")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    stopSession(e.message ?: "無法啟動通話")
                }
            }
        } catch (e: Exception) {
            stopSession(e.message ?: "無法啟動前景通話")
        }
    }

    private suspend fun startCall(intent: Intent, mode: SessionMode) {
        val code = intent.getStringExtra("code").orEmpty()
        val invite = Invitation.parse(code)
        SessionStatus.update { it.copy(invitation = invite.code()) }
        if (mode == SessionMode.PEER_MESH) {
            val network = BuildConfig.HOSTED_SIGNAL_URL.takeIf(String::isNotBlank)?.let {
                CallConfig(invite, listOf(Endpoint(TransportKind.INTERNET, it)), emptyList(), hosted = true)
            }
            ride = PeerRideSession(this, scope, invite, network, ::stopSession)
            ride?.start()
            return
        }
        val internet = intent.getStringExtra("internet").orEmpty().trim().takeIf { it.isNotEmpty() }
            ?.let { Endpoint(TransportKind.INTERNET, it) }
        val iceServers = CallConfig.iceServers(intent.getStringExtra("stun").orEmpty().trim(),
            intent.getStringExtra("turn").orEmpty().trim(), intent.getStringExtra("turnUser").orEmpty(),
            intent.getStringExtra("turnPassword").orEmpty())
        if (mode.rideRoom) {
            val network = internet?.let { CallConfig(invite, listOf(it), iceServers) }
            ride = HybridRideSession(this, scope, invite, mode == SessionMode.RIDE_HOST, network, ::stopSession)
            ride?.start()
            return
        }
        val local = try {
            prepareLocal(intent, mode)
        } catch (e: Exception) {
            if (e is CancellationException && e !is TimeoutCancellationException) throw e
            if (internet == null) throw e
            closeLocal()
            SessionStatus.update { it.copy(localDetails = "離線路徑不可用，改用網際網路", directDevices = emptyList()) }
            null
        }
        val config = CallConfig(invite, listOfNotNull(local, internet), iceServers)
        call = WebRtcCall(this, scope, config, ::stopSession)
        call?.start()
    }

    private suspend fun prepareLocal(intent: Intent, mode: SessionMode): Endpoint? {
        if (mode == SessionMode.INTERNET) return null
        if (mode == SessionMode.LOCAL_JOIN) {
            return Endpoint(TransportKind.LOCAL_LAN, intent.getStringExtra("local").orEmpty().trim())
        }
        val resource = LocalWifi(this) { call?.localBearerLost() }.also { wifi = it }
        SessionStatus.update { it.copy(message = if (mode == SessionMode.DIRECT_JOIN) "搜尋 Wi-Fi Direct 裝置中"
            else "正在準備手機離線網路") }
        val endpoint = when (mode) {
            SessionMode.HOTSPOT_HOST -> resource.hotspot()
            SessionMode.DIRECT_HOST -> resource.direct(host = true)
            SessionMode.DIRECT_JOIN -> resource.direct(host = false)
            else -> error("不支援的離線模式")
        }
        if (mode == SessionMode.HOTSPOT_HOST || mode == SessionMode.DIRECT_HOST) {
            val local = LocalRelay().also { relay = it }
            local.start()
            withTimeout(5_000) { local.ready.await() }
        }
        return endpoint
    }

    private fun stopSession(message: String) {
        if (stopping) return
        stopping = true
        endMessage = message
        SessionStatus.update { it.copy(message = message) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun closeLocal() {
        wifi?.close()
        wifi = null
        relay?.let { local ->
            Thread({ runCatching { local.stop(500) } }, "intercom-local-relay-stop").start()
        }
        relay = null
    }

    override fun onDestroy() {
        stopping = true
        runCatching { ride?.close() }
        scope.cancel()
        runCatching { probe?.close() }
        runCatching { call?.close() }
        runCatching { closeLocal() }
        runCatching { audio?.close() }
        wakeLock?.let { if (it.isHeld) it.release() }
        val reason = endMessage
        if (reason != null || SessionStatus.state.value.active) {
            SessionStatus.set(IntercomState(message = reason ?: "通話服務已停止"))
        }
        super.onDestroy()
    }

    private fun notification(): Notification {
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "進行中的通話",
            NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, IntercomService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_intercom)
            .setContentTitle("騎行對講").setContentText("麥克風通話服務執行中")
            .setOngoing(true).setContentIntent(open)
            .addAction(Notification.Action.Builder(R.drawable.ic_intercom, "結束", stop).build())
            .build()
    }

    companion object {
        const val START = "org.rideintercom.START"
        const val STOP = "org.rideintercom.STOP"
        const val TONE = "org.rideintercom.TONE"
        const val MUTE = "org.rideintercom.MUTE"
        const val UPDATE_NAME = "org.rideintercom.UPDATE_NAME"
        const val EXTRA_DISPLAY_NAME = "displayName"
        const val DIRECT_PEER = "org.rideintercom.DIRECT_PEER"
        const val RIDE_INTERNET = "org.rideintercom.RIDE_INTERNET"
        private const val CHANNEL = "intercom_call"
        private const val NOTIFICATION_ID = 41
    }
}
