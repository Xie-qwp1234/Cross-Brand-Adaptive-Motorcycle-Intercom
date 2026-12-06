package org.rideintercom.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.rideintercom.SessionStatus
import org.rideintercom.link.RIDE_RATE
import org.rideintercom.link.RIDE_SAMPLES

/** One capture and one playout device for both bearers. The render queue is bounded. */
internal class RideAudio(
    private val scope: CoroutineScope,
    private val onCapture: (ShortArray) -> Unit,
    private val onFailure: (String) -> Unit,
) : AutoCloseable {
    private val render = Channel<ShortArray>(2, BufferOverflow.DROP_OLDEST)
    private val silence = ShortArray(RIDE_SAMPLES)
    private val lock = Any()
    private var input: AudioRecord? = null
    private var output: AudioTrack? = null
    private var job: Job? = null

    @SuppressLint("MissingPermission")
    fun start() {
        job = scope.launch(Dispatchers.IO) {
            val effects = mutableListOf<AudioEffect>()
            var record: AudioRecord? = null
            var track: AudioTrack? = null
            try {
                fun format(mask: Int) = AudioFormat.Builder().setSampleRate(RIDE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(mask).build()
                val encoding = AudioFormat.ENCODING_PCM_16BIT
                val inputMin = AudioRecord.getMinBufferSize(RIDE_RATE, AudioFormat.CHANNEL_IN_MONO, encoding)
                val outputMin = AudioTrack.getMinBufferSize(RIDE_RATE, AudioFormat.CHANNEL_OUT_MONO, encoding)
                check(inputMin > 0 && outputMin > 0) { "裝置無法使用騎行房間的音訊格式" }
                val recorder = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(format(AudioFormat.CHANNEL_IN_MONO))
                    .setBufferSizeInBytes(maxOf(inputMin, RIDE_SAMPLES * 4)).build()
                record = recorder
                check(recorder.state == AudioRecord.STATE_INITIALIZED) { "無法初始化通話麥克風" }
                val processing = listOf(
                    "AEC" to { AcousticEchoCanceler.create(recorder.audioSessionId) },
                    "NS" to { NoiseSuppressor.create(recorder.audioSessionId) },
                    "AGC" to { AutomaticGainControl.create(recorder.audioSessionId) },
                ).joinToString(" · ") { (name, create) ->
                    val effect = runCatching { create() }.getOrNull()
                    effect?.let { effects.add(it) }
                    val active = runCatching {
                        effect?.setEnabled(true)
                        effect?.enabled == true
                    }.getOrDefault(false)
                    "$name ${if (active) "開啟" else "不可用"}"
                }
                val player = AudioTrack.Builder().setAudioAttributes(voiceAttributes)
                    .setAudioFormat(format(AudioFormat.CHANNEL_OUT_MONO))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(outputMin, RIDE_SAMPLES * 4)).build()
                track = player
                check(player.state == AudioTrack.STATE_INITIALIZED) { "無法初始化通話播放" }
                synchronized(lock) {
                    if (!isActive) return@launch
                    input = recorder
                    output = player
                    recorder.startRecording()
                    player.play()
                }
                val frame = ShortArray(RIDE_SAMPLES)
                var iterations = 0
                while (isActive) {
                    var filled = 0
                    while (filled < frame.size && isActive) {
                        val size = recorder.read(frame, filled, frame.size - filled)
                        if (isActive) check(size > 0) { "讀取麥克風失敗（$size）" }
                        filled += size
                    }
                    if (!isActive) break
                    onCapture(frame.copyOf())
                    val playback = render.tryReceive().getOrNull() ?: silence
                    val written = player.write(playback, 0, playback.size)
                    if (isActive) check(written >= 0) { "播放通話音訊失敗（$written）" }
                    if (++iterations % 25 == 0 && isActive) {
                        SessionStatus.update { it.copy(microphone = recorder.routedDevice?.description() ?: "待 Android 回報",
                            speaker = player.routedDevice?.description() ?: "待 Android 回報", effects = processing) }
                    }
                }
            } catch (error: Exception) {
                if (isActive) onFailure(error.message ?: "通話音訊已中斷")
            } finally {
                synchronized(lock) {
                    input = null
                    output = null
                    runCatching { record?.stop() }
                    runCatching { track?.stop() }
                    effects.forEach { runCatching { it.release() } }
                    record?.release()
                    track?.release()
                }
            }
        }
    }

    fun play(frame: ShortArray) { render.trySend(frame) }

    override fun close() {
        job?.cancel()
        render.close()
        synchronized(lock) {
            runCatching { input?.stop() }
            runCatching { output?.pause() }
        }
    }
}
