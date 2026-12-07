package org.rideintercom.link

import android.annotation.SuppressLint
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.rideintercom.PeerQuality
import org.rideintercom.SessionStatus
import org.rideintercom.audio.RideAudio

/** The host mixes only the current frame from each other rider for each destination. */
@SuppressLint("MissingPermission")
internal class HybridRideSession(
    private val context: Context,
    private val scope: CoroutineScope,
    private val invitation: Invitation,
    private val host: Boolean,
    private val network: CallConfig?,
    private val onFailure: (String) -> Unit,
) : AutoCloseable {
    private class Member(val rider: String, val path: RidePath, val send: (ByteArray) -> Unit) {
        val buffer = RideReceiveBuffer()
        val encoder = RideEncoder()
        var sequence = 0
        val connectedAt = SystemClock.elapsedRealtime()
        var lastFrame: Long? = null
    }

    private class PendingLink(val link: BluetoothVoiceLink) {
        var deadline: Job? = null
    }

    private val riderId = newId()
    private val bluetooth = RideBluetooth(context)
    private val accepted = Channel<BluetoothSocket>(3, onUndeliveredElement = { runCatching { it.close() } })
    @Volatile private var listener: BluetoothServerSocket? = null
    private val listenerLock = Any()
    @Volatile private var closed = false

    private val capture = Channel<ShortArray>(2, BufferOverflow.DROP_OLDEST)
    private val audio = RideAudio(scope, { capture.trySend(it) }) { error ->
        scope.launch { if (!closed) onFailure(error) }
    }
    private val silence = ShortArray(RIDE_SAMPLES)
    private val members = linkedMapOf<String, Member>()
    private val bluetoothLinks = mutableMapOf<String, PendingLink>()
    private var rtc: WebRtcCall? = null
    private var wifiStatus: String? = null
    private var bluetoothStatus: String? = null
    private var guestAddress: String? = null
    private var bluetoothFailures = 0
    private var retry: Job? = null
    private var beat: Job? = null
    private var pump: Job? = null
    private var acceptJob: Job? = null
    private var radioJob: Job? = null
    var muted = false

    fun start() {
        audio.start()
        pump = scope.launch {
            try {
                for (mic in capture) frame(mic)
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: Exception) {
                if (!closed) onFailure("無法處理騎行房間的 Opus 音訊")
            }
        }
        beat = scope.launch {
            while (isActive) {
                delay(1_000)
                val now = SystemClock.elapsedRealtime()
                members.filterValues { it.path == RidePath.BLUETOOTH &&
                    now - (it.lastFrame ?: it.connectedAt) > 5_000 }
                    .keys.toList().forEach(::dropBluetooth)
                publish()
            }
        }
        if (host) {
            listen()
            if (network != null) startInternet()
        } else {
            val available = bluetooth.bondedDevices()
            SessionStatus.update { it.copy(directDevices = available, rideInternetAvailable = network != null) }
            bluetoothStatus = if (available.isEmpty()) "請先在 Android 設定配對主機手機"
                else "選擇已配對的主機手機"
            if (available.isEmpty() && network != null) startInternet()
        }
        publish()
    }

    private fun listen() {
        acceptJob = scope.launch {
            for (socket in accepted) {
                if (closed || bluetoothLinks.size >= MAX_RIDE_BLUETOOTH_GUESTS) {
                    runCatching { socket.close() }
                } else addBluetooth(socket, dialing = false)
            }
        }
        radioJob = scope.launch(Dispatchers.IO) {
            try {
                val server = bluetooth.listen()
                synchronized(listenerLock) {
                    if (closed) {
                        server.close()
                        return@launch
                    }
                    listener = server
                }
                scope.launch {
                    if (!closed) { bluetoothStatus = "藍牙主機已開放"; publish() }
                }
                while (isActive) {
                    val socket = server.accept()
                    if (accepted.trySend(socket).isFailure) socket.close()
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                scope.launch {
                    if (!closed) {
                        bluetoothStatus = error.message ?: "藍牙主機無法開啟"
                        if (network == null) onFailure(bluetoothStatus.orEmpty()) else publish()
                    }
                }
            }
        }
    }

    fun selectBluetooth(address: String) {
        if (closed || host || address !in bluetooth.bondedDevices().map { it.address }) return
        retry?.cancel()
        guestAddress = address
        bluetoothFailures = 0
        bluetoothLinks.keys.toList().forEach(::dropBluetoothQuietly)
        connectBluetooth(address)
    }

    fun selectInternet() {
        if (closed || host || network == null) return
        retry?.cancel()
        guestAddress = null
        bluetoothLinks.keys.toList().forEach(::dropBluetoothQuietly)
        bluetoothStatus = null
        startInternet()
        publish()
    }

    private fun connectBluetooth(address: String) {
        bluetoothStatus = "正在透過藍牙連接主機"
        val socket = runCatching { bluetooth.socket(address) }.getOrElse {
            retryBluetooth()
            return
        }
        addBluetooth(socket, dialing = true)
        publish()
    }

    private fun addBluetooth(socket: BluetoothSocket, dialing: Boolean) {
        val id = newId()
        val link = BluetoothVoiceLink(socket, invitation, dialing, riderId)
        val entry = PendingLink(link)
        bluetoothLinks[id] = entry
        entry.deadline = scope.launch {
            delay(8_000)
            if (id !in members) dropBluetooth(id)
        }
        link.launch(scope, ready = { rider ->
            withContext(Dispatchers.Main) {
                if (closed || bluetoothLinks[id] !== entry || !admit(rider, RidePath.BLUETOOTH)) {
                    return@withContext false
                }
                entry.deadline?.cancel()
                if (!host) {
                    bluetoothFailures = 0
                    bluetoothStatus = "藍牙直連主機"
                }
                members[id] = Member(rider, RidePath.BLUETOOTH, link::send)
                publish()
                true
            }
        }, packet = { packet ->
            scope.launch { receive(id, packet) }
        }, closed = {
            scope.launch { dropBluetooth(id) }
        })
    }

    private fun dropBluetoothQuietly(id: String): Boolean {
        val entry = bluetoothLinks.remove(id) ?: return false
        entry.deadline?.cancel()
        entry.link.close()
        members.remove(id)
        return true
    }

    private fun dropBluetooth(id: String) {
        if (!dropBluetoothQuietly(id) || closed) return
        if (!host) retryBluetooth()
        publish()
    }

    private fun retryBluetooth() {
        val address = guestAddress ?: return
        bluetoothFailures = (bluetoothFailures + 1).coerceAtMost(8)
        val wait = if (network != null) {
            bluetoothStatus = "藍牙路徑中斷，透過網路連線並定期重試藍牙"
            startInternet()
            12_000L
        } else {
            bluetoothStatus = "藍牙未連線，正在重試"
            750L shl (bluetoothFailures - 1).coerceAtMost(4)
        }
        retry?.cancel()
        retry = scope.launch {
            delay(wait)
            if (guestAddress == address && !closed) connectBluetooth(address)
        }
        publish()
    }

    private fun admit(rider: String, path: RidePath): Boolean {
        val sameRider = members.values.filter { it.rider == rider }
        if (sameRider.any { it.path == path }) return false
        if (!host) return members.values.none { it.path == path }
        return sameRider.isNotEmpty() || members.values.map { it.rider }.distinct().size < MAX_RIDE_PARTICIPANTS - 1
    }

    private fun activePaths(): Map<String, Member> {
        val routes = members.map { (id, member) -> RideRoute(id, member.rider, member.path, member.lastFrame) }
        return preferredRideRoutes(routes, host, SystemClock.elapsedRealtime()).associateWith { members.getValue(it) }
    }

    private fun startInternet() {
        val config = network ?: return
        if (rtc != null) return
        val data = object : RideDataRoom {
            override val host = this@HybridRideSession.host
            override val riderId = this@HybridRideSession.riderId

            override fun ready(id: String, riderId: String): Boolean {
                if (closed || !admit(riderId, RidePath.INTERNET)) return false
                members[id] = Member(riderId, RidePath.INTERNET) { rtc?.sendRidePacket(id, it) }
                publish()
                return true
            }

            override fun packet(id: String, bytes: ByteArray) = receive(id, bytes)
            override fun removed(id: String) {
                members.remove(id)
                publish()
            }

            override fun status(message: String) {
                wifiStatus = message
                publish()
            }
        }
        val call = WebRtcCall(context, scope, config, { error ->
            closeInternet()
            wifiStatus = error
            publish()
        }, data)
        rtc = call
        try {
            call.start()
        } catch (_: Exception) {
            closeInternet()
            wifiStatus = "網路語音無法啟動"
            publish()
        }
    }

    private fun closeInternet() {
        val call = rtc
        rtc = null
        call?.close()
        wifiStatus = null
    }

    private fun receive(id: String, packet: ByteArray) {
        val member = members[id] ?: return
        val before = member.buffer.received
        member.buffer.put(packet)
        if (member.buffer.received != before) member.lastFrame = SystemClock.elapsedRealtime()
    }

    private fun frame(mic: ShortArray) {
        if (members.isEmpty()) return
        val local = if (muted) silence else mic
        val active = activePaths()
        val fromPeers = members.mapNotNull { (id, member) ->
            val incoming = member.buffer.poll()
            if (incoming != null && id in active) id to incoming else null
        }.toMap()
        audio.play(RideVoice.mix(fromPeers.values))
        val total = if (host) RideVoice.sum(fromPeers.values) else null
        for ((id, member) in active) {
            val output = if (total != null) RideVoice.mixMinus(local, total, fromPeers[id]) else local
            member.send(member.encoder.encode(member.sequence++, output))
        }
    }

    private fun publish() {
        if (closed) return
        val active = activePaths()
        val peers = active.map { (_, member) ->
            val received = member.buffer.received
            val total = received + member.buffer.skipped
            PeerQuality(member.rider, "CONNECTED", lossPercent = if (total > 0)
                100.0 * member.buffer.skipped / total else null, receivedPackets = received,
                path = if (member.path == RidePath.BLUETOOTH) "藍牙直連" else "網際網路")
        }
        val paths = active.values.map { it.path }.toSet()
        SessionStatus.update {
            it.copy(peers = peers, localPeerCount = peers.size, localDetails =
                listOfNotNull(bluetoothStatus, wifiStatus).joinToString("\n").ifBlank { null },
                message = when {
                    peers.isNotEmpty() && host -> "騎行房間 · ${peers.size + 1} 人"
                    peers.isNotEmpty() -> "已連上騎行房間"
                    host -> "等待騎士加入"
                    else -> "等待連上房間主機"
                }, signalingPath = when {
                    paths.size > 1 -> "HYBRID"
                    RidePath.BLUETOOTH in paths -> "BLUETOOTH"
                    RidePath.INTERNET in paths -> "INTERNET"
                    else -> null
                })
        }
    }

    override fun close() {
        closed = true
        retry?.cancel()
        beat?.cancel()
        pump?.cancel()
        acceptJob?.cancel()
        radioJob?.cancel()
        accepted.cancel()
        synchronized(listenerLock) {
            runCatching { listener?.close() }
            listener = null
        }
        bluetoothLinks.keys.toList().forEach(::dropBluetoothQuietly)
        closeInternet()
        audio.close()
        capture.close()
    }
}
