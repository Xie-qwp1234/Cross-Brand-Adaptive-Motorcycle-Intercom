package org.rideintercom.link

import android.annotation.SuppressLint
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.SystemClock
import kotlin.random.Random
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
import kotlinx.coroutines.yield
import org.rideintercom.PeerQuality
import org.rideintercom.SessionStatus
import org.rideintercom.audio.RideAudio
import org.rideintercom.audio.RidePlayout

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
    private val bluetooth = RideBluetooth(context, distributed = true, unpairedService = invitation.unpairedService)
    private val discovery = invitation.unpairedService?.let { RoomBluetoothDiscovery(context) }
    private val neighbors = linkedMapOf<String, MeshNeighbor>()
    private val radios = linkedMapOf<String, Radio>()
    private data class Incoming(val id: String, val bytes: ByteArray)
    private data class Captured(val sequence: Int, val at: Long, val samples: ShortArray)

    private val received = mutableMapOf<String, Long>()
    private val ingress = MediaInbox<Incoming>(48, INGRESS_MAX_AGE_MS, SystemClock::elapsedRealtime)
    private val playout = RidePlayout()
    private val internetRetry = InternetRetry()
    private var spentMedia = 0L
    private var retiredRadioDrops = 0L
    private var retiredRadioLate = 0L
    private var retiredSlowWrites = 0L
    private var radioStallResets = 0L
    private val retryAt = mutableMapOf<String, Long>()
    private val addressHints = linkedMapOf<String, String>()
    private val failedRetries = mutableMapOf<String, Int>()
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
    private val capture = Channel<Captured>(2, BufferOverflow.DROP_OLDEST)
    private val audio = RideAudio(scope, {
        capture.trySend(Captured(audioSequence++, SystemClock.elapsedRealtime(), it))
    }, playout) { message ->
        scope.launch { if (!closed) onFailure(message) }
    }
    @Volatile private var closed = false
    override var muted = false

    override fun start() {
        listen()
        if (network != null) selectInternet()
        audio.start()
        SessionStatus.update { it.copy(localPeerId = self) }
        jobs += scope.launch {
            var batch = 0
            while (isActive) {
                val item = ingress.receive() ?: break
                receive(item.value.id, item.value.bytes, item.at)
                if (++batch % 8 == 0) yield()
            }
        }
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
        jobs += scope.launch {
            while (isActive) {
                delay(100)
                val stalled = radios.filterValues { it.media.writeStalled() }.keys.toList()
                radioStallResets += stalled.size
                stalled.forEach(::dropRadio)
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
            while (isActive) {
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
                    // Bluetooth settings can change while a room is active.
                } finally {
                    synchronized(listenLock) { listener = null }
                }
                delay(3_000)
            }
        }
    }

    private fun bondedDevices() = runCatching { bluetooth.bondedDevices() }.getOrDefault(emptyList())

    override fun selectBluetooth(address: String) {
        if (closed || bondedDevices().none { it.address == address }) return
        val pending = radios.entries.firstOrNull { (id, radio) -> id !in neighbors && radio.dialing }
        if (pending?.value?.address == address) return
        pending?.let { dropRadio(it.key) }
        dial(address)
        publish(SystemClock.elapsedRealtime())
    }

    private fun dial(address: String) {
        if (radios.size >= MAX_RIDE_BLUETOOTH_GUESTS || radios.values.any { it.address == address }) return
        discovery?.stop()
        retryAt[address] = SystemClock.elapsedRealtime() + 8_000
        val socket = runCatching { bluetooth.socket(address) }.getOrElse { return }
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
                addressHints.remove(radio.address)
                addressHints[radio.address] = rider
                if (addressHints.size > 32) {
                    val oldest = addressHints.keys.first()
                    addressHints.remove(oldest)
                    failedRetries.remove(oldest)
                }
                failedRetries.remove(radio.address)
                radio.lastPacket = SystemClock.elapsedRealtime()
                neighbors[id] = MeshNeighbor(id, rider, RidePath.BLUETOOTH)
                radioNote = null
                publish(radio.lastPacket)
                true
            }
        }, packet = { bytes ->
            ingress.offer(Incoming(id, bytes))
        }, roster = {}, closed = { failure ->
            scope.launch {
                if (radios[id] !== radio) return@launch
                if (failure != null && !(failure == BluetoothLinkFailure.CONNECT && discovery != null)) {
                    radioNote = when (failure) {
                        BluetoothLinkFailure.CONNECT -> "無法連上已配對裝置。請確認兩台都開著騎行對講、且彼此在藍牙範圍內。"
                        BluetoothLinkFailure.ROOM_PROOF -> "無法驗證房間。請由一台重新複製邀請碼，另一台貼上同一份代碼加入。"
                        BluetoothLinkFailure.HANDSHAKE -> "藍牙連線未完成。請確認兩台已進入同一房間。"
                    }
                }
                dropRadio(id)
                publish(SystemClock.elapsedRealtime())
            }
        })
    }

    private fun dropRadio(id: String) {
        val radio = radios.remove(id) ?: return
        detach(id)
        retiredRadioDrops += radio.media.queueDrops.get()
        retiredRadioLate += radio.media.lateDrops.get()
        retiredSlowWrites += radio.media.slowWrites.get()
        val now = SystemClock.elapsedRealtime()
        val address = radio.address
        retryAt[address] = if (address in addressHints) {
            val failures = failedRetries[address] ?: 0
            failedRetries[address] = (failures + 1).coerceAtMost(4)
            now + bluetoothRetryDelay(failures, Random.nextLong(0, 1_001))
        } else now + Random.nextLong(3_000, 6_001)
        radio.media.close()
    }

    private fun detach(id: String) {
        neighbors.remove(id)
        if (neighbors.isEmpty()) audio.clearRemoteAudio()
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
                internetRetry.connected()
                publish(SystemClock.elapsedRealtime())
                return true
            }

            override fun packet(id: String, bytes: ByteArray) { ingress.offer(Incoming(id, bytes)) }

            override fun removed(id: String) {
                detach(id)
                publish(SystemClock.elapsedRealtime())
            }

            override fun status(message: String) {
                internetNote = message
                publish(SystemClock.elapsedRealtime())
            }
        }
        fun retry(message: String) {
            val failed = rtc
            rtc = null
            runCatching { failed?.close() }
            internetRetry.failed(SystemClock.elapsedRealtime())
            data.status("$message，將自動重試")
        }

        try {
            lateinit var call: WebRtcCall
            call = WebRtcCall(context, scope, config, { message ->
                if (!closed && rtc === call) retry(message)
            }, data)
            rtc = call
            call.start()
        } catch (_: Exception) {
            retry("無法啟用網路橋接")
        }
    }

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        val expired = radios.filter { (id, radio) ->
            now - radio.lastPacket > if (id in neighbors) 5_000 else 8_000
        }.keys.toList()
        if (expired.any { it !in neighbors }) {
            radioNote = "藍牙連線逾時。請確認兩台都在同一房間，並靠近後重試。"
        }
        expired.forEach(::dropRadio)
        router.expire(now)
        received.keys.retainAll(router.riders)
        playout.retain(router.riders)
        internetRetry.tick(now, enabled = network != null, active = rtc != null, start = ::selectInternet)
        val sequence = presenceSequence++
        dispatch(router.originate(MeshPacket.presence(self, sequence), neighbors.values, now))
        val name = SessionStatus.state.value.displayName
        dispatch(router.originate(MeshPacket.profile(self, sequence, name), neighbors.values, now))
        val busy = radios.values.map { it.address }.toSet()
        val paired = runCatching { bluetooth.bondedPeerAddresses() }.getOrDefault(emptyList())
        val discovered = discovery?.candidates(now).orEmpty()
        val candidates = (discovered + paired).toList()
        retryAt.keys.retainAll(addressHints.keys + candidates + busy)
        val canDial = radios.size < MAX_RIDE_BLUETOOTH_GUESTS && radios.keys.all { it in neighbors }
        fun reachable(address: String) = addressHints[address]?.let { router.radioReachable(it, now) } == true
        val known = if (canDial) nextBluetoothCandidate(emptyList(), busy, retryAt, now,
            known = addressHints.keys, reachable = ::reachable) else null
        if (known != null) {
            dial(known)
        } else {
            discovery?.tick(now, idle = radios.isEmpty())
            if (canDial && discovery?.scanning != true) {
                nextBluetoothCandidate(candidates, busy, retryAt, now, reachable = ::reachable)?.let(::dial)
            }
        }
        publish(now)
    }

    private fun receive(id: String, bytes: ByteArray, arrival: Long) {
        val neighbor = neighbors[id] ?: return
        val now = SystemClock.elapsedRealtime()
        val decoded = MeshPacket.read(bytes) ?: return
        radios[id]?.lastPacket = now
        val packet = decoded.afterQueue(now - arrival)
        if (packet == null) {
            spentMedia++
            return
        }
        val forwards = router.receive(packet, neighbor, neighbors.values, now) ?: return
        if (!packet.presence) {
            received[packet.origin] = (received[packet.origin] ?: 0) + 1
            playout.offer(packet.origin, packet.payload, arrival, now + packet.remainingMs)
        }
        dispatch(forwards, now)
    }

    private suspend fun processAudio(frame: Captured) {
        if (neighbors.isEmpty()) return
        val samples = if (muted) silence else frame.samples
        val encoded = withContext(Dispatchers.Default) { encoder.encode(frame.sequence, samples) }
        val now = SystemClock.elapsedRealtime()
        val voice = MeshPacket(self, PEER_MESH_HOPS, crossedInternet = false, presence = false, encoded)
            .afterQueue(now - frame.at)
        if (voice == null) {
            spentMedia++
            return
        }
        dispatch(router.originate(voice, neighbors.values, now), now)
    }

    private fun dispatch(forwards: List<MeshForward>, processingStarted: Long = SystemClock.elapsedRealtime()) {
        for ((neighbor, packet) in forwards) {
            val outgoing = packet.afterQueue(SystemClock.elapsedRealtime() - processingStarted)
            if (outgoing == null) {
                spentMedia++
                continue
            }
            if (neighbor.path == RidePath.BLUETOOTH) radios[neighbor.link]?.media?.send(outgoing.wire())
            else rtc?.sendRidePacket(neighbor.link, outgoing.wire())
        }
    }

    private fun mediaDiagnostics(): String {
        val render = playout.metrics()
        val radioDrops = retiredRadioDrops + radios.values.sumOf { it.media.queueDrops.get() }
        val radioLate = retiredRadioLate + radios.values.sumOf { it.media.lateDrops.get() }
        val slow = retiredSlowWrites + radios.values.sumOf { it.media.slowWrites.get() }
        return "收件溢位 ${ingress.overflow.get()} · 過期 ${ingress.late.get() + spentMedia} · " +
            "重複或過舊 ${router.duplicatesOrOld}\n" +
            "藍牙溢位 $radioDrops · 過期 $radioLate · 慢寫 $slow · 卡住重連 $radioStallResets\n" +
            "播放溢位或重複 ${render.dropped} · 過期或亂序逾時 ${render.late} · 補償 ${render.concealed}"
    }

    private fun publish(now: Long) {
        if (closed) return
        val riders = (neighbors.values.map { it.rider } + router.riders).distinct()
        val radio = neighbors.values.any { it.path == RidePath.BLUETOOTH }
        val online = neighbors.values.any { it.path == RidePath.INTERNET }
        val paired = bondedDevices()
        val unavailable = runCatching { bluetooth.unavailableReason() }.getOrNull()
        val bluetoothStatus = when {
            radio -> null
            unavailable != null -> unavailable
            radios.isNotEmpty() -> "正在建立藍牙連線，請讓兩台裝置保持在房間內。"
            radioNote != null -> radioNote
            addressHints.isNotEmpty() -> "藍牙已中斷，正在自動重連先前的騎士。"
            discovery?.visible == true -> "這台裝置暫時可被附近騎士發現。"
            discovery?.scanning == true -> "正在搜尋使用同一邀請碼的附近騎士。"
            discovery?.canScan == false -> "請允許附近裝置權限，讓 App 搜尋其他騎士。"
            discovery != null -> "等待附近騎士。請讓其中一台開啟「讓附近騎士找到我」。"
            paired.isEmpty() -> "尚未配對裝置。請到 Android 藍牙設定，讓兩台手機或平板互相配對。"
            !synchronized(listenLock) { listener != null } -> "藍牙接聽暫時不可用，正在重試。"
            else -> "確認兩台裝置已互相配對，然後在其中一台選擇對方。"
        }
        SessionStatus.update { state ->
            state.copy(
                message = if (riders.isEmpty()) "已進入房間 · 等待其他騎士" else "通話中 · ${riders.size + 1} 人",
                directDevices = paired, localPeerCount = riders.size,
                internetStatus = internetNote, bluetoothStatus = bluetoothStatus,
                localDetails = mediaDiagnostics(),
                signalingPath = when {
                    radio && online -> "HYBRID"
                    radio -> "BLUETOOTH"
                    online -> "INTERNET"
                    else -> null
                },
                peers = riders.map { rider ->
                    PeerQuality(rider, "CONNECTED", receivedPackets = received[rider], displayName = router.riderName(rider),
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
        discovery?.close()
        radios.keys.toList().forEach(::dropRadio)
        rtc?.close()
        audio.close()
        capture.close()
        ingress.cancel()
    }
}

internal fun nextBluetoothCandidate(
    addresses: List<String>,
    busy: Set<String>,
    retryAt: Map<String, Long>,
    now: Long,
    known: Set<String> = emptySet(),
    reachable: (String) -> Boolean,
): String? = (known + addresses).asSequence()
    .filter { it !in busy && (retryAt[it] ?: 0L) <= now }
    .sortedWith(compareBy({ reachable(it) }, { it !in known }, { retryAt[it] ?: 0L }))
    .firstOrNull()

internal fun bluetoothRetryDelay(failures: Int, jitterMs: Long): Long =
    (1_000L shl failures.coerceIn(0, 4)) + jitterMs
