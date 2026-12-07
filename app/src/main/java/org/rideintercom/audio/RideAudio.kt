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
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.rideintercom.SessionStatus
import org.rideintercom.link.FRAME_MS
import org.rideintercom.link.RIDE_RATE
import org.rideintercom.link.RIDE_SAMPLES

/** Separate capture and playout workers share only lifecycle state. */
internal class RideAudio(
    private val scope: CoroutineScope,
    private val onCapture: (ShortArray) -> Unit,
    private val playout: RidePlayout,
    private val onFailure: (String) -> Unit,
) : AutoCloseable {
    private val silence = ShortArray(RIDE_SAMPLES)
    private val lock = Any()
    private val flushOutput = AtomicBoolean()
    private var input: AudioRecord? = null
    private var output: AudioTrack? = null
    private var recorderJob: Job? = null
    private var playerJob: Job? = null

    fun start() {
        // Start the reference output as its own clock, independent of AudioRecord.
        playerJob = scope.launch(Dispatchers.IO) { runPlayout() }
        recorderJob = scope.launch(Dispatchers.IO) { runCapture() }
    }

    private fun format(mask: Int) = AudioFormat.Builder().setSampleRate(RIDE_RATE)
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(mask).build()

    @SuppressLint("MissingPermission")
    private fun CoroutineScope.runCapture() {
        val effects = mutableListOf<AudioEffect>()
        var record: AudioRecord? = null
        try {
            val min = AudioRecord.getMinBufferSize(RIDE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT)
            check(min > 0) { "裝置無法使用騎行房間的音訊輸入格式" }
            val recorder = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(format(AudioFormat.CHANNEL_IN_MONO))
                .setBufferSizeInBytes(maxOf(min, RIDE_SAMPLES * 4)).build()
            record = recorder
            check(recorder.state == AudioRecord.STATE_INITIALIZED) { "無法初始化通話麥克風" }
            val processing = listOf(
                "AEC" to { AcousticEchoCanceler.create(recorder.audioSessionId) },
                "NS" to { NoiseSuppressor.create(recorder.audioSessionId) },
                "AGC" to { AutomaticGainControl.create(recorder.audioSessionId) },
            ).joinToString(" · ") { (name, create) ->
                val effect = runCatching { create() }.getOrNull()
                effect?.let(effects::add)
                val active = runCatching {
                    effect?.setEnabled(true)
                    effect?.enabled == true
                }.getOrDefault(false)
                "$name ${if (active) "開啟" else "不可用"}"
            }
            synchronized(lock) {
                if (!isActive) return
                input = recorder
                recorder.startRecording()
            }
            val frame = ShortArray(RIDE_SAMPLES)
            var iterations = 0
            while (isActive) {
                var filled = 0
                while (filled < frame.size && isActive) {
                    val size = recorder.read(frame, filled, frame.size - filled)
                    if (!isActive) break
                    check(size > 0) { "讀取麥克風失敗（$size）" }
                    filled += size
                }
                if (!isActive) break
                onCapture(frame.copyOf())
                if (++iterations % 25 == 0) SessionStatus.update {
                    it.copy(microphone = recorder.routedDevice?.description() ?: "待 Android 回報", effects = processing)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (isActive) onFailure(error.message ?: "通話收音已中斷")
        } finally {
            synchronized(lock) {
                input = null
                runCatching { record?.stop() }
                effects.forEach { runCatching { it.release() } }
                record?.release()
            }
        }
    }

    private suspend fun CoroutineScope.runPlayout() {
        var track: AudioTrack? = null
        try {
            val min = AudioTrack.getMinBufferSize(RIDE_RATE, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT)
            check(min > 0) { "裝置無法使用騎行房間的音訊輸出格式" }
            val player = AudioTrack.Builder().setAudioAttributes(voiceAttributes)
                .setAudioFormat(format(AudioFormat.CHANNEL_OUT_MONO))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(min, RIDE_SAMPLES * 4)).build()
            track = player
            check(player.state == AudioTrack.STATE_INITIALIZED) { "無法初始化通話播放" }
            synchronized(lock) {
                if (!isActive) return
                output = player
                player.play()
            }
            var next = SystemClock.elapsedRealtime()
            var iterations = 0
            while (isActive) {
                val now = SystemClock.elapsedRealtime()
                if (now < next) delay(next - now)
                if (!isActive) break
                val started = SystemClock.elapsedRealtime()
                if (flushOutput.getAndSet(false)) {
                    player.pause()
                    player.flush()
                    player.play()
                }
                val playback = playout.render(started) ?: silence
                var written = 0
                while (written < playback.size && isActive) {
                    val size = player.write(playback, written, playback.size - written, AudioTrack.WRITE_BLOCKING)
                    if (!isActive) break
                    check(size > 0) { "播放通話音訊失敗（$size）" }
                    written += size
                }
                next = if (started - next >= FRAME_MS) started + FRAME_MS else next + FRAME_MS
                if (++iterations % 25 == 0 && isActive) SessionStatus.update {
                    it.copy(speaker = player.routedDevice?.description() ?: "待 Android 回報")
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (isActive) onFailure(error.message ?: "通話播放已中斷")
        } finally {
            synchronized(lock) {
                output = null
                runCatching { track?.stop() }
                track?.release()
            }
        }
    }

    fun clearRemoteAudio() {
        playout.clear()
        flushOutput.set(true)
    }

    override fun close() {
        recorderJob?.cancel()
        playerJob?.cancel()
        playout.clear()
        synchronized(lock) {
            runCatching { input?.stop() }
            runCatching { output?.pause() }
        }
    }
}
