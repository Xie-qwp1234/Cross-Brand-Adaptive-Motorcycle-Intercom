package org.rideintercom.link

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import org.json.JSONObject
import org.json.JSONArray
import org.rideintercom.DirectDevice
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private val rideServiceUuid = UUID.fromString("21e0c81b-a71d-4edf-96ba-ad91cb651666")
private val peerMeshUuid = UUID.fromString("66878543-a756-481c-a690-9932f21abea2")
private const val TAG_BYTES = 16

@SuppressLint("MissingPermission")
internal class RideBluetooth(context: Context, distributed: Boolean = false) {
    private val serviceUuid = if (distributed) peerMeshUuid else rideServiceUuid
    private val adapter: BluetoothAdapter? = if (
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    ) context.getSystemService(BluetoothManager::class.java)?.adapter else null

    private fun active(): BluetoothAdapter? = adapter?.takeIf { it.isEnabled }

    fun bondedDevices(): List<DirectDevice> = active()?.bondedDevices.orEmpty().map {
        DirectDevice(it.name ?: "已配對裝置", it.address)
    }.sortedBy { it.name }

    fun bondedPhoneAddresses(): List<String> = active()?.bondedDevices.orEmpty()
        .filter { it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.PHONE }
        .map { it.address }.sorted()

    fun listen(): BluetoothServerSocket = checkNotNull(active()) { "藍牙未啟用或缺少附近裝置權限" }
        .listenUsingRfcommWithServiceRecord("Ride Intercom", serviceUuid)

    fun socket(address: String): BluetoothSocket {
        val device = active()?.bondedDevices?.firstOrNull { it.address == address }
        return checkNotNull(device) { "請先在 Android 藍牙設定配對主機或中繼手機" }
            .createRfcommSocketToServiceRecord(serviceUuid)
    }
}

@SuppressLint("MissingPermission")
internal class BluetoothVoiceLink(
    private val socket: BluetoothSocket,
    private val invitation: Invitation,
    private val dialing: Boolean,
    private val riderId: String,
    private val parentPath: List<String>,
    private val distributed: Boolean = false,
) : AutoCloseable {
    private data class QueuedVoice(val packet: ByteArray, val createdAt: Long = System.nanoTime())

    val queueDrops = AtomicLong()
    val lateDrops = AtomicLong()
    val slowWrites = AtomicLong()
    private val packets = Channel<QueuedVoice>(if (distributed) 16 else 2, BufferOverflow.DROP_OLDEST) {
        queueDrops.incrementAndGet()
    }
    @Volatile private var writingSince = 0L
    private val packetBytes = if (distributed) PEER_MESH_PACKET_BYTES else RIDE_PACKET_BYTES

    private val controls = Channel<ByteArray>(Channel.CONFLATED)

    fun send(packet: ByteArray) {
        if (packet.size == packetBytes) packets.trySend(QueuedVoice(byteArrayOf(MESH_VOICE_TAG) + packet))
    }
    fun writeStalled(): Boolean {
        val started = writingSince
        return started != 0L && TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) >= 200L
    }

    fun roster(riders: List<String>) { controls.trySend(encodeMeshRoster(riders)) }

    suspend fun run(
        onReady: suspend (String, List<String>) -> Boolean,
        onPacket: (ByteArray) -> Unit,
        onRoster: (List<String>) -> Unit,
    ) = coroutineScope {
        if (dialing) socket.connect()
        val input = DataInputStream(socket.inputStream)
        val output = DataOutputStream(socket.outputStream)
        val local = newId()
        output.writeUTF(local)
        output.flush()
        val remote = input.readUTF()
        require(idPattern.matches(remote) && remote != local)
        val proof = invitation.cipher()
        val protocol = if (distributed) "ride-peer-rfcomm/2" else "ride-rfcomm-mesh/1"
        val hello = JSONObject().put("kind", protocol).put("rider", riderId)
            .put("role", if (dialing) "child" else "parent").put("path", JSONArray(parentPath))
        output.writeUTF(proof.seal(local, remote, hello).json().toString())
        output.flush()
        val response = SignalFrame.parse(JSONObject(input.readUTF()))
        check(response?.sender == remote && response.recipient == local) { "房間邀請碼驗證失敗" }
        val identity = checkNotNull(proof.open(response, local)) { "房間邀請碼驗證失敗" }
        val remoteRider = identity.optString("rider")
        check(identity.optString("kind") == protocol && idPattern.matches(remoteRider) &&
            remoteRider != riderId && identity.optString("role") == (if (dialing) "parent" else "child"))
        val announced = identity.getJSONArray("path")
        check(announced.length() <= MAX_BLUETOOTH_HOPS)
        val localPath = if (distributed) {
            check(announced.length() == 0)
            emptyList()
        } else if (dialing) {
            val path = List(announced.length()) { announced.getString(it) }
            check(path.lastOrNull() == remoteRider)
            checkNotNull(extendMeshPath(path, riderId))
        } else {
            check(announced.length() == 0 && remoteRider !in parentPath)
            parentPath
        }
        val outgoing = RideLinkCipher(invitation.bluetoothKey(local, remote))
        val incoming = RideLinkCipher(invitation.bluetoothKey(remote, local))
        if (dialing) {
            val acknowledgment = ByteArray(1 + TAG_BYTES).also(input::readFully)
            check(incoming.process(Cipher.DECRYPT_MODE, acknowledgment).single() == 1.toByte()) { "主機拒絕加入" }
            check(onReady(remoteRider, localPath))
        } else {
            val admitted = onReady(remoteRider, localPath)
            output.write(outgoing.process(Cipher.ENCRYPT_MODE, byteArrayOf(if (admitted) 1 else 0)))
            output.flush()
            check(admitted) { "房間已滿" }
        }
        val writer = launch(Dispatchers.IO) {
            try {
                while (true) {
                    val packet = select<QueuedVoice?> {
                        controls.onReceiveCatching { it.getOrNull()?.let(::QueuedVoice) }
                        packets.onReceiveCatching { it.getOrNull() }
                    } ?: break
                    val started = System.nanoTime()
                    val age = TimeUnit.NANOSECONDS.toMillis(started - packet.createdAt)
                    val media = packet.packet[0] == MESH_VOICE_TAG
                    val payload = when {
                        media && age > RADIO_MAX_AGE_MS -> null
                        media && distributed -> MeshPacket.read(packet.packet.copyOfRange(1, packet.packet.size))
                            ?.afterQueue(age)?.let { byteArrayOf(MESH_VOICE_TAG) + it.wire() }
                        else -> packet.packet
                    }
                    if (payload == null) {
                        lateDrops.incrementAndGet()
                        continue
                    }
                    val encrypted = outgoing.process(Cipher.ENCRYPT_MODE, payload)
                    writingSince = started
                    try {
                        output.writeShort(encrypted.size)
                        output.write(encrypted)
                        output.flush()
                    } finally {
                        writingSince = 0L
                    }
                    if (media && TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) > RADIO_MAX_AGE_MS) {
                        slowWrites.incrementAndGet()
                    }
                }
            } finally {
                close()
            }
        }
        try {
            while (true) {
                val size = input.readUnsignedShort()
                check(size in (TAG_BYTES + 1)..(TAG_BYTES + MESH_CONTROL_BYTES))
                val ciphertext = ByteArray(size).also(input::readFully)
                val frame = incoming.process(Cipher.DECRYPT_MODE, ciphertext)
                when (frame.first()) {
                    MESH_VOICE_TAG -> if (frame.size == packetBytes + 1) {
                        onPacket(frame.copyOfRange(1, frame.size))
                    }
                    MESH_ROSTER_TAG -> decodeMeshRoster(frame)?.let(onRoster)
                    else -> error("無法識別的藍牙 Mesh 封包")
                }
            }
        } finally {
            close()
            writer.cancel()
        }
    }

    fun launch(
        scope: CoroutineScope,
        ready: suspend (String, List<String>) -> Boolean,
        packet: (ByteArray) -> Unit,
        roster: (List<String>) -> Unit,
        closed: () -> Unit,
    ) =
        scope.launch(Dispatchers.IO) {
            try {
                run(ready, packet, roster)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The caller handles both authentication failure and radio loss as a lost path.
            } finally {
                close()
                closed()
            }
        }

    override fun close() {
        packets.close()
        controls.close()
        runCatching { socket.close() }
    }
}

/** A fresh, directional key is derived per handshake. RFCOMM delivers bytes in order. */
internal class RideLinkCipher(private val key: SecretKeySpec) {
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var counter = 0L

    fun process(mode: Int, data: ByteArray): ByteArray {
        val nonce = ByteBuffer.allocate(12).putInt(0).putLong(counter++).array()
        cipher.init(mode, key, GCMParameterSpec(128, nonce))
        return cipher.doFinal(data)
    }
}
