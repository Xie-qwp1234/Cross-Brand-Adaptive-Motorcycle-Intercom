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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.rideintercom.SessionMode
import org.rideintercom.SessionStatus
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal class AudioProbe(
    private val scope: CoroutineScope,
    private val onFailure: (String) -> Unit,
) : AutoCloseable {
    private val rate = 16_000
    private val playTone = AtomicBoolean(false)
    private val lock = Any()
    private var recorder: AudioRecord? = null
    private var job: Job? = null

    @SuppressLint("MissingPermission")
    fun start() {
        job = scope.launch(Dispatchers.IO) {
            val buffer = ShortArray(rate / 50)
            val effects = mutableListOf<AudioEffect>()
            var track: AudioTrack? = null
            var input: AudioRecord? = null
            try {
                val recordFormat = AudioFormat.Builder().setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
                val minRecord = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT)
                check(minRecord > 0) { "此裝置無法啟用測試錄音格式" }
                val record = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(recordFormat)
                    .setBufferSizeInBytes(maxOf(minRecord, buffer.size * 4)).build()
                input = record
                check(record.state == AudioRecord.STATE_INITIALIZED) { "無法初始化麥克風" }
                val applied = listOf(
                    "AEC" to { AcousticEchoCanceler.create(record.audioSessionId) },
                    "NS" to { NoiseSuppressor.create(record.audioSessionId) },
                    "AGC" to { AutomaticGainControl.create(record.audioSessionId) },
                ).map { (label, factory) ->
                    val effect = runCatching { factory() }.getOrNull()
                    if (effect != null) effects.add(effect)
                    val enabled = runCatching {
                        effect?.setEnabled(true)
                        effect?.enabled == true
                    }.getOrDefault(false)
                    "$label ${if (enabled) "開啟" else "不可用"}"
                }
                val output = AudioTrack.Builder().setAudioAttributes(voiceAttributes)
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(rate,
                        AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT), buffer.size * 4))
                    .setTransferMode(AudioTrack.MODE_STREAM).build()
                track = output
                check(output.state == AudioTrack.STATE_INITIALIZED) { "無法初始化耳機播放" }
                synchronized(lock) {
                    if (!isActive) return@launch
                    record.startRecording()
                    recorder = record
                }
                check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "麥克風未啟動" }
                output.play()
                val tone = ShortArray(buffer.size)
                var toneRemaining = 0
                var readSamples = 0L
                var peak = 0.0
                var lastUpdate = -rate.toLong()
                while (isActive) {
                    val count = record.read(buffer, 0, buffer.size)
                    if (!isActive) break
                    check(count > 0) { "麥克風讀取失敗（$count）" }
                    if (playTone.getAndSet(false)) toneRemaining = rate / 2
                    val offset = rate / 2 - toneRemaining
                    for (index in 0 until count) {
                        tone[index] = if (index < toneRemaining) {
                            (950 * sin(2 * PI * 660 * (offset + index) / rate)).toInt().toShort()
                        } else 0
                    }
                    toneRemaining = (toneRemaining - count).coerceAtLeast(0)
                    val written = output.write(tone, 0, count)
                    if (!isActive) break
                    check(written == count) { "音訊播放寫入未完成（$written / $count）" }
                    var energy = 0.0
                    for (index in 0 until count) {
                        val sample = buffer[index] / 32768.0
                        energy += sample * sample
                    }
                    peak = maxOf(peak, sqrt(energy / count))
                    readSamples += count
                    if (readSamples - lastUpdate >= rate / 4) {
                        val level = (peak * 100).roundToInt()
                        SessionStatus.update {
                            if (it.active && it.mode == SessionMode.PROBE)
                                it.copy(microphone = record.routedDevice?.description() ?: "等待路由",
                                    speaker = output.routedDevice?.description() ?: "等待路由",
                                    microphoneLevel = level, sampledSeconds = readSamples / rate,
                                    effects = applied.joinToString(" · ")) else it
                        }
                        peak = 0.0
                        lastUpdate = readSamples
                    }
                }
            } catch (e: Exception) {
                if (isActive) onFailure(e.message ?: "音訊驗證中斷")
            } finally {
                synchronized(lock) {
                    recorder = null
                    runCatching { input?.stop() }
                    effects.forEach { it.release() }
                    input?.release()
                }
                runCatching { track?.stop() }
                track?.release()
            }
        }
    }

    fun tone() { playTone.set(true) }

    override fun close() {
        job?.cancel()
        synchronized(lock) { runCatching { recorder?.stop() } }
    }
}
