package org.rideintercom.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import org.rideintercom.SessionStatus
import java.util.concurrent.Executor

internal fun AudioDeviceInfo.description(): String {
    val kind = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth HFP/SCO"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE Audio"
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET -> "有線耳機"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "手機聽筒"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "手機喇叭"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "手機麥克風"
        else -> "音訊裝置"
    }
    return "$kind · $productName"
}

internal val voiceAttributes: AudioAttributes
    get() = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

internal class CommunicationAudio(
    context: Context,
    private val onFocusLost: () -> Unit,
) : AutoCloseable {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val mainExecutor: Executor = context.mainExecutor
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(voiceAttributes)
        .setOnAudioFocusChangeListener { change ->
            if (change == AudioManager.AUDIOFOCUS_LOSS ||
                change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ||
                change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
            ) onFocusLost()
        }
        .build()
    private var focused = false
    private var previousMode: Int? = null
    private var selectedId: Int? = null
    private var listenerInstalled = false
    private val routeListener = AudioManager.OnCommunicationDeviceChangedListener { publishRoute() }
    private val devices = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = select()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = select()
    }

    fun start() {
        check(manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            "無法取得通話音訊焦點"
        }
        focused = true
        previousMode = manager.mode
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        manager.addOnCommunicationDeviceChangedListener(mainExecutor, routeListener)
        listenerInstalled = true
        manager.registerAudioDeviceCallback(devices, null)
        select()
    }

    private fun select() {
        if (previousMode == null) return
        val available = manager.availableCommunicationDevices
        val preference = listOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        )
        val current = manager.communicationDevice
        val chosen = preference.asSequence().flatMap { type -> available.asSequence().filter { it.type == type } }
            .firstOrNull { candidate ->
                if (selectedId == candidate.id && current?.id == candidate.id) true
                else manager.setCommunicationDevice(candidate)
            }
        if (chosen != null) selectedId = chosen.id
        else if (selectedId != null) {
            manager.clearCommunicationDevice()
            selectedId = null
        }
        publishRoute()
    }

    private fun publishRoute() {
        val device = manager.communicationDevice
        SessionStatus.update { it.copy(route = device?.description() ?: "系統預設") }
    }

    override fun close() {
        manager.unregisterAudioDeviceCallback(devices)
        if (listenerInstalled) {
            manager.removeOnCommunicationDeviceChangedListener(routeListener)
            listenerInstalled = false
        }
        if (selectedId != null) manager.clearCommunicationDevice()
        selectedId = null
        previousMode?.let { if (manager.mode == AudioManager.MODE_IN_COMMUNICATION) manager.mode = it }
        previousMode = null
        if (focused) manager.abandonAudioFocusRequest(focus)
        focused = false
    }
}
