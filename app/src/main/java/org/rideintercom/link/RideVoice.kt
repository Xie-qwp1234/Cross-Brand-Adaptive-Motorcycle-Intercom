package org.rideintercom.link

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import java.nio.ByteBuffer

internal const val RIDE_RATE = 16_000
internal const val RIDE_SAMPLES = RIDE_RATE / 50
private const val RIDE_OPUS_BYTES = 64
private const val HEADER_BYTES = Int.SIZE_BYTES + 1
internal const val RIDE_PACKET_BYTES = HEADER_BYTES + RIDE_OPUS_BYTES

/** One independent 16 kHz, mono Opus stream for each destination. */
internal class RideEncoder {
    private val encoder = OpusEncoder(RIDE_RATE, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
        bitrate = 20_000
        useVBR = false
        complexity = 3
    }

    fun encode(sequence: Int, samples: ShortArray): ByteArray {
        require(samples.size == RIDE_SAMPLES)
        val packet = ByteArray(RIDE_PACKET_BYTES)
        val size = encoder.encode(samples, 0, RIDE_SAMPLES, packet, HEADER_BYTES, RIDE_OPUS_BYTES)
        check(size in 1..RIDE_OPUS_BYTES)
        ByteBuffer.wrap(packet).putInt(sequence).put(size.toByte())
        return packet
    }
}

internal object RideVoice {
    fun mix(sources: Collection<ShortArray>): ShortArray {
        if (sources.size == 1) return sources.first()
        val mixed = sum(sources)
        val peak = mixed.maxOf { kotlin.math.abs(it) }
        val limit = Short.MAX_VALUE.toInt()
        return ShortArray(RIDE_SAMPLES) { index ->
            val sample = mixed[index]
            (if (peak > limit) sample.toLong() * limit / peak else sample.toLong()).toShort()
        }
    }

    fun mixMinus(mic: ShortArray, others: Map<String, ShortArray>, destination: String): ShortArray =
        mixMinus(mic, sum(others.values), others[destination])

    fun sum(sources: Collection<ShortArray>): IntArray =
        IntArray(RIDE_SAMPLES) { index -> sources.sumOf { it[index].toInt() } }

    fun mixMinus(mic: ShortArray, total: IntArray, excluded: ShortArray?): ShortArray =
        ShortArray(RIDE_SAMPLES) { index ->
            (mic[index] + total[index] - (excluded?.get(index)?.toInt() ?: 0))
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
}

internal class RideReceiveBuffer {
    private val frames = ArrayDeque<ShortArray>()
    private val decoder = OpusDecoder(RIDE_RATE, 1)
    private var newest: Int? = null
    var received: Long = 0
        private set
    var skipped: Long = 0
        private set

    fun put(packet: ByteArray) {
        if (packet.size != RIDE_PACKET_BYTES) return
        val header = ByteBuffer.wrap(packet)
        val sequence = header.int
        val length = header.get().toInt()
        if (length !in 1..RIDE_OPUS_BYTES) return
        val gap = newest?.let { sequence - it } ?: 1
        if (gap <= 0) return
        if (gap > 3) decoder.resetState()
        val decoded = ShortArray(RIDE_SAMPLES)
        val samples = runCatching { decoder.decode(packet, HEADER_BYTES, length, decoded, 0, RIDE_SAMPLES, false) }
            .getOrNull()
        if (samples != RIDE_SAMPLES) return
        skipped += (gap - 1).toLong()
        newest = sequence
        received++
        if (frames.size == 3) frames.removeFirst()
        frames.addLast(decoded)
    }

    fun poll(): ShortArray? = frames.removeFirstOrNull()

    fun clearQueued() { frames.clear() }
}

internal enum class RidePath { BLUETOOTH, INTERNET }
