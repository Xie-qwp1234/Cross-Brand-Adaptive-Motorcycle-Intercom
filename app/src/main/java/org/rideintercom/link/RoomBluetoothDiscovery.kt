package org.rideintercom.link

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat

/** Classic inquiry returns addresses usable by RFCOMM. Candidates expire with the room. */
@SuppressLint("MissingPermission")
internal class RoomBluetoothDiscovery(private val context: Context) : AutoCloseable {
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val found = linkedMapOf<String, Long>()
    private var registered = false
    private var endsAt = 0L
    private var scanAgainAt = SystemClock.elapsedRealtime() + 2_000
    val scanning: Boolean get() = endsAt != 0L
    val canScan: Boolean get() =
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
    val visible: Boolean get() =
        runCatching { adapter?.scanMode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE }.getOrDefault(false)

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!scanning) return
            when (intent.action) {
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> endsAt = 0L
                BluetoothDevice.ACTION_FOUND -> {
                    val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        ?: return
                    val info = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_CLASS, BluetoothClass::class.java)
                    if (!mayBeBluetoothPeer(info?.majorDeviceClass)) return
                    if (found.size >= 32 && device.address !in found) return
                    found[device.address] = SystemClock.elapsedRealtime()
                }
            }
        }
    }

    fun candidates(now: Long): Set<String> {
        found.entries.removeAll { (_, seen) -> now - seen > 45_000 }
        return found.keys
    }

    fun tick(now: Long, idle: Boolean) {
        if (scanning && (!idle || visible || now >= endsAt)) stop()
        if (scanning || !idle || visible || !canScan || now < scanAgainAt) return
        scanAgainAt = now + 20_000
        runCatching {
            if (!registered) {
                ContextCompat.registerReceiver(context, receiver, IntentFilter().apply {
                    addAction(BluetoothDevice.ACTION_FOUND)
                    addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
                }, ContextCompat.RECEIVER_EXPORTED)
                registered = true
            }
            if (adapter?.isDiscovering == false && adapter.startDiscovery()) endsAt = now + 14_000
        }
    }

    fun stop() {
        if (!scanning) return
        endsAt = 0L
        runCatching { adapter?.cancelDiscovery() }
    }

    override fun close() {
        stop()
        if (registered) context.unregisterReceiver(receiver)
        registered = false
        found.clear()
    }
}
