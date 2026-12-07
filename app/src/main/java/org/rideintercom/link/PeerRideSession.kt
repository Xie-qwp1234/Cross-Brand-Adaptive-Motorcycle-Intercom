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

internal interface RideSession : AutoCloseable {
    var muted: Boolean
    fun start()
    fun selectBluetooth(address: String)
    fun selectInternet()
}

/** Fully symmetric Bluetooth neighbors with optional internet edges at any rider. */
@SuppressLint("MissingPermission")
internal class PeerRideSession(
    private val context: Context,
    private val scope: CoroutineScope,
    private val invitation: Invitation,
    private val network: CallConfig?,
    private val onFailure: (String) -> Unit,
) : RideSession {
    private class Radio(
        val address: String, val dialing: Boolean, val media: BluetoothVoiceLink,
    ) {
        var lastPacket = SystemClock.elapsedRealtime()
    }

    private val self = newId()
    private val router = PeerMeshRouter(self)
    private val bluetooth = RideBluetooth(context, distributed = true)
    private val neighbors = linkedMapOf<String, MeshNeighbor>()
    private val radios = linkedMapOf<String, Radio>()
    private val decoders = mutableMapOf<String, RideReceiveBuffer>()
    private val retryAt = mutableMapOf<String, Long>()
    private val addressHints = mutableMapOf<String, String>()
    private val listenedSockets = Channel<BluetoothSocket>(3, onUndeliveredElement = { runCatching { it.close() } })
    private val listenLock = Any()
    private var listener: BluetoothServerSocket? = null
    private val jobs = mutableListOf<Job>()
    private var rtc: WebRtcCall? = null
    private var radioNote: String? = null
    private var internetNote: String? = null
    private var audioSequence = 0
    private var presenceSequence = 0
    private val encoder = RideEncoder()
    private val silence = ShortArray(RIDE_SAMPLES)
    private val capture = Channel<ShortArray>(2, BufferOverflow.DROP_OLDEST)
    private val audio = RideAudio(scope, { capture.trySend(it) }) { message ->
        scope.launch { if (!closed) onFailure(message) }
    }
    @Volatile private var closed = false
    override var muted = false

    override fun start() {
        SessionStatus.update { it.copy(directDevices = bondedDevices()) }
        listen()
        if (network != null) selectInternet()
        audio.start()
        jobs += scope.launch {
            try {
                for (mic in capture) processAudio(mic)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!closed) onFailure("無法處理騎行 Mesh 的 Opus 音訊")
            }
        }
        jobs += scope.launch {
            while (isActive) {
                tick()
                delay(1_000)
            }
        }
    }

    private fun listen() {
        jobs += scope.launch {
            for (socket in listenedSockets) {
                if (closed || radios.size >= MAX_RIDE_BLUETOOTH_GUESTS) runCatching { socket.close() }
                else attach(socket, dialing = false)
            }
        }
        jobs += scope.launch(Dispatchers.IO) {
            try {
                bluetooth.listen().use { server ->
                    synchronized(listenLock) {
                        if (closed) return@launch
                        listener = server
                    }
                    while (isActive) {
                        val socket = server.accept()
                        if (listenedSockets.trySend(socket).isFailure) socket.close()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                scope.launch {
                    if (!closed) {
                        radioNote = "藍牙接聽不可用。請檢查藍牙與附近裝置權限。"
                        publish(SystemClock.elapsedRealtime())
                    }
                }
            }
        }
    }

    private fun bondedDevices() = runCatching { bluetooth.bondedDevices() }.getOrDefault(emptyList())

    override fun selectBluetooth(address: String) {
        if (closed || bondedDevices().none { it.address == address }) return
        dial(address)
    }

    private fun dial(address: String) {
        if (radios.size >= MAX_RIDE_BLUETOOTH_GUESTS || radios.values.any { it.address == address }) return
        retryAt[address] = SystemClock.elapsedRealtime() + 8_000
        val socket = runCatching { bluetooth.socket(address) }.getOrNull() ?: return
        attach(socket, dialing = true)
    }

    private fun attach(socket: BluetoothSocket, dialing: Boolean) {
        val id = newId()
        val address = runCatching { socket.remoteDevice.address }.getOrElse {
            runCatching { socket.close() }
            return
        }
        val radio = Radio(address, dialing,
            BluetoothVoiceLink(socket, invitation, dialing, self, emptyList(), distributed = true))
        radios[id] = radio
        radio.media.launch(scope, ready = { rider, _ ->
            withContext(Dispatchers.Main) {
                if (closed || radios[id] !== radio || !router.hasSeat(rider, neighbors.values)) return@withContext false
                val duplicate = neighbors.values.firstOrNull { it.path == RidePath.BLUETOOTH && it.rider == rider }
                if (duplicate != null) {
                    // Simultaneous dialing selects the same socket at both endpoints.
                    val preferred = self < rider
                    if (dialing != preferred || radios[duplicate.link]?.dialing == preferred) return@withContext false
                    dropRadio(duplicate.link)
                }
                addressHints[radio.address] = rider
                radio.lastPacket = SystemClock.elapsedRealtime()
                neighbors[id] = MeshNeighbor(id, rider, RidePath.BLUETOOTH)
                radioNote = null
                publish(radio.lastPacket)
                true
            }
        }, packet = { bytes ->
            scope.launch { receive(id, bytes) }
        }, roster = {}, closed = {
            scope.launch {
                dropRadio(id)
                publish(SystemClock.elapsedRealtime())
            }
        })
    }

    private fun dropRadio(id: String) {
        val radio = radios.remove(id) ?: return
        neighbors.remove(id)
        retryAt[radio.address] = SystemClock.elapsedRealtime() + 3_000
        radio.media.close()
    }

    override fun selectInternet() {
        val config = network ?: return
        if (closed || rtc != null) return
        val data = object : RideDataRoom {
            override val host = false
            override val distributed = true
            override val riderId = self
            override val packetBytes = PEER_MESH_PACKET_BYTES

            override fun ready(id: String, riderId: String): Boolean {
                if (closed || !router.hasSeat(riderId, neighbors.values) ||
                    neighbors.values.any { it.rider == riderId && it.path == RidePath.INTERNET }) return false
                neighbors[id] = MeshNeighbor(id, riderId, RidePath.INTERNET)
                publish(SystemClock.elapsedRealtime())
                return true
            }

            override fun packet(id: String, bytes: ByteArray) = receive(id, bytes)

            override fun removed(id: String) {
                neighbors.remove(id)
                publish(SystemClock.elapsedRealtime())
            }

            override fun status(message: String) {
                internetNote = message
                publish(SystemClock.elapsedRealtime())
            }
        }
        val call = WebRtcCall(context, scope, config, { message ->
            val current = rtc
            rtc = null
            current?.close()
            data.status(message)
        }, data)
        rtc = call
        try {
            call.start()
        } catch (_: Exception) {
            rtc = null
            runCatching { call.close() }
            data.status("無法啟用網路橋接")
        }
    }

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        val expired = radios.filter { (id, radio) ->
            now - radio.lastPacket > if (id in neighbors) 5_000 else 8_000
        }.keys.toList()
        expired.forEach(::dropRadio)
        router.expire(now)
        decoders.keys.retainAll(router.riders)
        dispatch(router.originate(MeshPacket.presence(self, presenceSequence++), neighbors.values, now))
        if (radios.size < MAX_RIDE_BLUETOOTH_GUESTS && radios.keys.all { it in neighbors }) {
            val busy = radios.values.map { it.address }.toSet()
            val candidates = runCatching { bluetooth.bondedPhoneAddresses() }.getOrDefault(emptyList())
                .filter { it !in busy && (retryAt[it] ?: 0L) <= now }
            val next = candidates.firstOrNull { address ->
                addressHints[address]?.let { router.radioReachable(it, now) } != true
            } ?: candidates.firstOrNull()
            if (next != null) dial(next)
        }
        publish(now)
    }

    private fun receive(id: String, bytes: ByteArray) {
        val neighbor = neighbors[id] ?: return
        val packet = MeshPacket.read(bytes) ?: return
        val now = SystemClock.elapsedRealtime()
        radios[id]?.lastPacket = now
        val forwards = router.receive(packet, neighbor, neighbors.values, now) ?: return
        if (!packet.presence) decoders.getOrPut(packet.origin, ::RideReceiveBuffer).put(packet.payload)
        dispatch(forwards)
    }

    private fun processAudio(mic: ShortArray) {
        // Drain remote jitter buffers on the capture cadence even if there are no
        // active neighbors. Otherwise stale decoded frames can be replayed when
        // a disconnected rider returns and the session resumes.
        val playback = RideVoice.mix(decoders.values.mapNotNull { it.poll() })
        audio.play(playback)
        if (neighbors.isEmpty()) return
        val voice = MeshPacket(self, PEER_MESH_HOPS, crossedInternet = false, presence = false,
            encoder.encode(audioSequence++, if (muted) silence else mic))
        dispatch(router.originate(voice, neighbors.values, SystemClock.elapsedRealtime()))
    }

    private fun dispatch(forwards: List<MeshForward>) {
        for ((neighbor, packet) in forwards) {
            if (neighbor.path == RidePath.BLUETOOTH) radios[neighbor.link]?.media?.send(packet.wire())
            else rtc?.sendRidePacket(neighbor.link, packet.wire())
        }
    }

    private fun publish(now: Long) {
        if (closed) return
        val riders = (neighbors.values.map { it.rider } + router.riders).distinct()
        val radio = neighbors.values.any { it.path == RidePath.BLUETOOTH }
        val online = neighbors.values.any { it.path == RidePath.INTERNET }
        SessionStatus.update { state ->
            state.copy(
                message = if (riders.isEmpty()) "等待附近或網路騎士加入" else "無主機騎行房間 · ${riders.size + 1} 人",
                directDevices = bondedDevices(), localPeerCount = riders.size,
                localDetails = listOfNotNull(radioNote, internetNote).joinToString("\n").ifBlank { null },
                signalingPath = when {
                    radio && online -> "HYBRID"
                    radio -> "BLUETOOTH"
                    online -> "INTERNET"
                    else -> null
                },
                peers = riders.map { rider ->
                    PeerQuality(rider, "CONNECTED", receivedPackets = decoders[rider]?.received,
                        path = if (router.radioReachable(rider, now) ||
                            neighbors.values.any { it.rider == rider && it.path == RidePath.BLUETOOTH }) "藍牙 Mesh"
                            else "網際網路")
                },
            )
        }
    }

    override fun close() {
        closed = true
        synchronized(listenLock) {
            runCatching { listener?.close() }
            listener = null
        }
        jobs.forEach { it.cancel() }
        listenedSockets.cancel()
        radios.keys.toList().forEach(::dropRadio)
        rtc?.close()
        audio.close()
        capture.close()
    }
}
