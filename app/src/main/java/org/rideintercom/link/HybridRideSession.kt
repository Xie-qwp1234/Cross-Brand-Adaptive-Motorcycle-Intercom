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
import org.rideintercom.audio.RidePlayout

/** Each phone mixes the room minus the destination branch onto each adjacent link. */
@SuppressLint("MissingPermission")
internal class HybridRideSession(
    private val context: Context,
    private val scope: CoroutineScope,
    private val invitation: Invitation,
    private val host: Boolean,
    private val network: CallConfig?,
    private val onFailure: (String) -> Unit,
) : RideSession {
    private class Member(val rider: String, val path: RidePath, val send: (ByteArray) -> Unit) {
        val buffer = RideReceiveBuffer()
        val encoder = RideEncoder()
        var sequence = 0
        val connectedAt = SystemClock.elapsedRealtime()
        var lastFrame: Long? = null
        var requested = listOf(rider)
    }

    private class PendingLink(val link: BluetoothVoiceLink, val dialing: Boolean) {
        var deadline: Job? = null
    }

    private val riderId = newId()
    private val bluetooth = RideBluetooth(context)
    private val accepted = Channel<BluetoothSocket>(3, onUndeliveredElement = { runCatching { it.close() } })
    @Volatile private var listener: BluetoothServerSocket? = null
    private val listenerLock = Any()
    @Volatile private var closed = false

    private val capture = Channel<ShortArray>(2, BufferOverflow.DROP_OLDEST)
    private val playout = RidePlayout()
    private val audio = RideAudio(scope, { capture.trySend(it) }, playout) { error ->
        scope.launch { if (!closed) onFailure(error) }
    }
    private val silence = ShortArray(RIDE_SAMPLES)
    private val members = linkedMapOf<String, Member>()
    private val bluetoothLinks = mutableMapOf<String, PendingLink>()
    private var upstream: String? = null
    private var path = if (host) listOf(riderId) else emptyList()
    private var parentGrant = emptySet<String>()
    private var branchGrants = emptyMap<String, List<String>>()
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
    override var muted = false

    override fun start() {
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
                val active = activePaths()
                members.filter { (id, member) ->
                    member.path == RidePath.BLUETOOTH &&
                        now - (member.lastFrame ?: member.connectedAt) > (if (id in active) 5_000 else 8_000)
                }.keys.toList().forEach(::dropBluetooth)
                updateMesh(force = true)
                publish()
            }
        }
        listen()
        if (host) {
            if (network != null) startInternet()
        } else {
            val available = bluetooth.bondedDevices()
            SessionStatus.update { it.copy(directDevices = available, rideInternetAvailable = network != null) }
            bluetoothStatus = if (available.isEmpty()) "請先在 Android 設定配對主機或中繼手機"
                else "選擇已配對的主機或中繼手機"
            if (available.isEmpty() && network != null) startInternet()
        }
        publish()
    }

    private fun listen() {
        acceptJob = scope.launch {
            for (socket in accepted) {
                if (closed || !canRelay() ||
                    bluetoothLinks.values.count { !it.dialing } >= MAX_RIDE_BLUETOOTH_GUESTS) {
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
                    if (!closed && host) { bluetoothStatus = "藍牙 Mesh 主機已開放"; publish() }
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
                        if (host && network == null) onFailure(bluetoothStatus.orEmpty()) else publish()
                    }
                }
            }
        }
    }

    override fun selectBluetooth(address: String) {
        if (closed || host || address !in bluetooth.bondedDevices().map { it.address }) return
        retry?.cancel()
        guestAddress = address
        bluetoothFailures = 0
        resetMesh()
        connectBluetooth(address)
    }

    override fun selectInternet() {
        if (closed || host || network == null) return
        retry?.cancel()
        guestAddress = null
        resetMesh()
        bluetoothStatus = null
        startInternet()
        publish()
    }

    private fun connectBluetooth(address: String) {
        bluetoothStatus = "正在透過藍牙連接主機或中繼"
        val socket = runCatching { bluetooth.socket(address) }.getOrElse {
            retryBluetooth()
            return
        }
        addBluetooth(socket, dialing = true)
        publish()
    }

    private fun addBluetooth(socket: BluetoothSocket, dialing: Boolean) {
        val id = newId()
        val initialPath = if (dialing) emptyList() else path
        val link = BluetoothVoiceLink(socket, invitation, dialing, riderId, initialPath)
        val entry = PendingLink(link, dialing)
        bluetoothLinks[id] = entry
        entry.deadline = scope.launch {
            delay(8_000)
            if (id !in members) dropBluetooth(id)
        }
        link.launch(scope, ready = { rider, newPath ->
            withContext(Dispatchers.Main) {
                if (closed || bluetoothLinks[id] !== entry ||
                    (dialing && upstream != null) ||
                    (!dialing && (!canRelay() || initialPath != path ||
                        children().values.any { it.rider == rider }))) return@withContext false
                entry.deadline?.cancel()
                if (dialing) {
                    upstream = id
                    path = newPath
                    bluetoothStatus = "等待藍牙 Mesh 房間授權"
                }
                members[id] = Member(rider, RidePath.BLUETOOTH, link::send)
                updateMesh(force = true)
                publish()
                true
            }
        }, packet = { packet ->
            scope.launch { receive(id, packet) }
        }, roster = { riders ->
            scope.launch { receiveRoster(id, riders) }
        }, closed = {
            scope.launch { dropBluetooth(id) }
        })
    }

    private fun dropBluetoothQuietly(id: String): Boolean {
        val entry = bluetoothLinks.remove(id) ?: return false
        entry.deadline?.cancel()
        entry.link.close()
        members.remove(id)
        playout.remove(id)
        if (members.isEmpty()) audio.clearRemoteAudio()
        return true
    }

    private fun dropBluetooth(id: String) {
        val dialing = bluetoothLinks[id]?.dialing == true
        if (!dropBluetoothQuietly(id) || closed) return
        if (dialing) {
            resetMesh()
            retryBluetooth()
        }
        updateMesh(force = true)
        publish()
    }

    private fun resetMesh() {
        bluetoothLinks.keys.toList().forEach(::dropBluetoothQuietly)
        upstream = null
        path = if (host) listOf(riderId) else emptyList()
        parentGrant = emptySet()
        branchGrants = emptyMap()
    }

    private fun canRelay(): Boolean =
        path.isNotEmpty() && path.size <= MAX_BLUETOOTH_HOPS && (host || riderId in parentGrant)

    private fun children(): Map<String, Member> =
        members.filter { (id, member) -> id != upstream && member.path == RidePath.BLUETOOTH }

    private fun receiveRoster(id: String, riders: List<String>) {
        val member = members[id]?.takeIf { it.path == RidePath.BLUETOOTH } ?: return
        if (id == upstream) {
            val grant = if (riderId in riders) riders.toSet() else emptySet()
            if (grant == parentGrant) return
            if (riderId in parentGrant && riderId !in grant) {
                dropBluetooth(id)
                return
            }
            parentGrant = grant
            if (riderId in grant) {
                bluetoothFailures = 0
                bluetoothStatus = "藍牙 Mesh 已連線 · ${path.size - 1} 跳"
            }
        } else {
            if (riders.firstOrNull() != member.rider || riders.any { it in path } ||
                riders == member.requested) return
            member.requested = riders
        }
        updateMesh(force = true)
        publish()
    }

    private fun updateMesh(force: Boolean = false) {
        val children = children()
        val requests = children.mapValues { it.value.requested }
        val grants = if (host) allocateMeshSeats(requests, internetRiders(), branchGrants)
            else splitMeshSeats(requests, parentGrant - riderId)
        for ((id, child) in children) {
            val granted = grants[id].orEmpty()
            if (granted != branchGrants[id].orEmpty()) child.buffer.clearQueued()
            if (force || granted != branchGrants[id].orEmpty()) bluetoothLinks[id]?.link?.roster(granted)
        }
        branchGrants = grants
        upstream?.let { id ->
            val request = (listOf(riderId) + requests.values.flatten()).distinct().take(MAX_RIDE_PARTICIPANTS)
            bluetoothLinks[id]?.link?.roster(request)
        }
    }

    private fun internetRiders(): Set<String> =
        members.values.filter { it.path == RidePath.INTERNET }.map { it.rider }.toSet()

    private fun meshRiders(): Set<String> = branchGrants.values.flatten().toSet()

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
            if (guestAddress != address || closed) return@launch
            val alternatives = runCatching { bluetooth.bondedPhoneAddresses() }.getOrDefault(emptyList())
            val candidates = (listOf(address) + alternatives).distinct()
            connectBluetooth(candidates[bluetoothFailures % candidates.size])
        }
        publish()
    }

    private fun admitInternet(rider: String): Boolean {
        val internet = internetRiders()
        if (rider in internet) return false
        if (!host) return internet.isEmpty()
        val occupied = meshRiders() + internet
        return rider in occupied || occupied.size < MAX_RIDE_PARTICIPANTS - 1
    }

    private fun activePaths(): Map<String, Member> {
        val parent = upstream
        val meshConnected = parent != null && riderId in parentGrant
        val near = if (host) meshRiders() else emptySet()
        return members.filter { (id, member) ->
            when {
                member.path == RidePath.INTERNET -> if (host) member.rider !in near else !meshConnected
                id == parent -> meshConnected
                else -> (host || meshConnected) && member.rider in branchGrants[id].orEmpty()
            }
        }
    }

    private fun startInternet() {
        val config = network ?: return
        if (rtc != null) return
        val data = object : RideDataRoom {
            override val host = this@HybridRideSession.host
            override val riderId = this@HybridRideSession.riderId

            override fun ready(id: String, riderId: String): Boolean {
                if (closed || !admitInternet(riderId)) return false
                members[id] = Member(riderId, RidePath.INTERNET) { rtc?.sendRidePacket(id, it) }
                updateMesh(force = true)
                publish()
                return true
            }

            override fun packet(id: String, bytes: ByteArray) = receive(id, bytes)
            override fun removed(id: String) {
                members.remove(id)
                playout.remove(id)
                if (members.isEmpty()) audio.clearRemoteAudio()
                updateMesh(force = true)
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
        val active = activePaths()
        playout.retain(active.keys)
        if (id in active) playout.offer(id, packet, SystemClock.elapsedRealtime())
    }

    private fun frame(mic: ShortArray) {
        if (members.isEmpty()) return
        val local = if (muted) silence else mic
        val active = activePaths()
        val fromPeers = members.mapNotNull { (id, member) ->
            val incoming = member.buffer.poll()
            if (incoming != null && id in active) id to incoming else null
        }.toMap()
        val total = RideVoice.sum(fromPeers.values)
        for ((id, member) in active) {
            val output = RideVoice.mixMinus(local, total, fromPeers[id])
            member.send(member.encoder.encode(member.sequence++, output))
        }
    }

    private fun publish() {
        if (closed) return
        val active = activePaths()
        val peers = active.map { (id, member) ->
            val received = member.buffer.received
            val total = received + member.buffer.skipped
            PeerQuality(member.rider, "CONNECTED", lossPercent = if (total > 0)
                100.0 * member.buffer.skipped / total else null, receivedPackets = received,
                path = when {
                    member.path == RidePath.INTERNET -> "網際網路"
                    id == upstream -> "藍牙 Mesh · 上游"
                    else -> "藍牙 Mesh · ${branchGrants[id].orEmpty().size} 人分支"
                })
        }
        val paths = active.values.map { it.path }.toSet()
        val count = if (host) (meshRiders() + internetRiders()).size else peers.size
        SessionStatus.update {
            it.copy(peers = peers, localPeerCount = count, localDetails =
                listOfNotNull(bluetoothStatus, wifiStatus).joinToString("\n").ifBlank { null },
                message = when {
                    count > 0 && host -> "騎行房間 · ${count + 1} 人"
                    peers.isNotEmpty() -> "已連上騎行房間"
                    host -> "等待騎士加入"
                    else -> "等待連上房間"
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
