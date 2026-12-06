package org.rideintercom.link

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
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
import org.json.JSONObject
import org.rideintercom.DirectDevice
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private val rideServiceUuid = UUID.fromString("807b2824-c164-4bbf-975b-aff6d50ccb4c")
private const val TAG_BYTES = 16

@SuppressLint("MissingPermission")
internal class RideBluetooth(context: Context) {
    private val adapter: BluetoothAdapter? = if (
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    ) context.getSystemService(BluetoothManager::class.java)?.adapter else null

    private fun active(): BluetoothAdapter? = adapter?.takeIf { it.isEnabled }

    fun bondedDevices(): List<DirectDevice> = active()?.bondedDevices.orEmpty().map {
        DirectDevice(it.name ?: "已配對裝置", it.address)
    }.sortedBy { it.name }

    fun listen(): BluetoothServerSocket = checkNotNull(active()) { "藍牙未啟用或缺少附近裝置權限" }
        .listenUsingRfcommWithServiceRecord("Ride Intercom", rideServiceUuid)

    fun socket(address: String): BluetoothSocket {
        val device = active()?.bondedDevices?.firstOrNull { it.address == address }
        return checkNotNull(device) { "請先在 Android 藍牙設定配對主機手機" }
            .createRfcommSocketToServiceRecord(rideServiceUuid)
    }
}

@SuppressLint("MissingPermission")
internal class BluetoothVoiceLink(
    private val socket: BluetoothSocket,
    private val invitation: Invitation,
    private val dialing: Boolean,
    private val riderId: String,
) : AutoCloseable {
    private val packets = Channel<ByteArray>(2, BufferOverflow.DROP_OLDEST)

    fun send(packet: ByteArray) { packets.trySend(packet) }

    suspend fun run(
        onReady: suspend (String) -> Boolean,
        onPacket: (ByteArray) -> Unit,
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
        val hello = JSONObject().put("kind", "ride-rfcomm/1").put("rider", riderId)
            .put("role", if (dialing) "guest" else "host")
        output.writeUTF(proof.seal(local, remote, hello).json().toString())
        output.flush()
        val response = SignalFrame.parse(JSONObject(input.readUTF()))
        check(response?.sender == remote && response.recipient == local) { "房間邀請碼驗證失敗" }
        val identity = checkNotNull(proof.open(response, local)) { "房間邀請碼驗證失敗" }
        val remoteRider = identity.optString("rider")
        check(identity.optString("kind") == "ride-rfcomm/1" && idPattern.matches(remoteRider) &&
            remoteRider != riderId && identity.optString("role") == (if (dialing) "host" else "guest"))
        val outgoing = RideLinkCipher(invitation.bluetoothKey(local, remote))
        val incoming = RideLinkCipher(invitation.bluetoothKey(remote, local))
        if (dialing) {
            val acknowledgment = ByteArray(1 + TAG_BYTES).also(input::readFully)
            check(incoming.process(Cipher.DECRYPT_MODE, acknowledgment).single() == 1.toByte()) { "主機拒絕加入" }
            check(onReady(remoteRider))
        } else {
            val admitted = onReady(remoteRider)
            output.write(outgoing.process(Cipher.ENCRYPT_MODE, byteArrayOf(if (admitted) 1 else 0)))
            output.flush()
            check(admitted) { "房間已滿" }
        }
        val writer = launch(Dispatchers.IO) {
            try {
                for (packet in packets) {
                    output.write(outgoing.process(Cipher.ENCRYPT_MODE, packet))
                    output.flush()
                }
            } finally {
                close()
            }
        }
        try {
            val ciphertext = ByteArray(RIDE_PACKET_BYTES + TAG_BYTES)
            while (true) {
                input.readFully(ciphertext)
                onPacket(incoming.process(Cipher.DECRYPT_MODE, ciphertext))
            }
        } finally {
            close()
            writer.cancel()
        }
    }

    fun launch(scope: CoroutineScope, ready: suspend (String) -> Boolean, packet: (ByteArray) -> Unit, closed: () -> Unit) =
        scope.launch(Dispatchers.IO) {
            try {
                run(ready, packet)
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
