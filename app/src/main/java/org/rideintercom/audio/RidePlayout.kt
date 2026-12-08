package org.rideintercom.audio

import io.github.jaredmdobson.concentus.OpusDecoder
import java.nio.ByteBuffer
import org.rideintercom.link.FRAME_MS
import org.rideintercom.link.PLAYOUT_MAX_AGE_MS
import org.rideintercom.link.RIDE_PACKET_BYTES
import org.rideintercom.link.RIDE_RATE
import org.rideintercom.link.RIDE_SAMPLES
import org.rideintercom.link.RideVoice
import org.rideintercom.link.serialNewer

private const val REORDER_START_MS = 2 * FRAME_MS
private const val BUFFER_FRAMES = 5
private const val MAX_CONCEAL_FRAMES = 2
private const val OPUS_OFFSET = Int.SIZE_BYTES + 1

internal data class PlayoutMetrics(val late: Long = 0, val dropped: Long = 0, val concealed: Long = 0)

/** Device-paced playout consumes encoded frames even when the microphone stops producing data. */
internal class RidePlayout {
    private data class Frame(val bytes: ByteArray, val at: Long, val expiresAt: Long)

    private class Stream {
        val decoder = OpusDecoder(RIDE_RATE, 1)
        val pending = mutableMapOf<Int, Frame>()
        var next: Int? = null
        var misses = 0
    }

    private val streams = mutableMapOf<String, Stream>()
    private var late = 0L
    private var dropped = 0L
    private var concealed = 0L

    @Synchronized
    fun offer(source: String, bytes: ByteArray, arrival: Long, expiresAt: Long = arrival + PLAYOUT_MAX_AGE_MS) {
        if (bytes.size != RIDE_PACKET_BYTES || opusLength(bytes) !in 1..(RIDE_PACKET_BYTES - OPUS_OFFSET)) return
        val sequence = ByteBuffer.wrap(bytes).int
        val stream = streams.getOrPut(source, ::Stream)
        val next = stream.next
        if (next != null && sequence != next && !serialNewer(sequence, next)) {
            late++
            return
        }
        if (sequence in stream.pending) {
            dropped++
            return
        }
        stream.pending[sequence] = Frame(bytes, arrival, minOf(expiresAt, arrival + PLAYOUT_MAX_AGE_MS))
        if (stream.pending.size > BUFFER_FRAMES) {
            val oldest = oldestSequence(stream.pending)
            stream.pending.remove(oldest)
            if (stream.next == oldest || stream.next?.let { serialNewer(oldest, it) } == true) {
                stream.next = oldestSequence(stream.pending)
                stream.misses = 0
                stream.decoder.resetState()
            }
            dropped++
        }
    }

    @Synchronized
    fun render(now: Long): ShortArray? {
        val voices = streams.values.mapNotNull { nextFrame(it, now) }
        return voices.takeIf { it.isNotEmpty() }?.let(RideVoice::mix)
    }

    @Synchronized
    fun retain(active: Set<String>) { streams.keys.retainAll(active) }

    @Synchronized
    fun remove(source: String) { streams.remove(source) }

    @Synchronized
    fun clear() { streams.clear() }

    @Synchronized
    fun metrics() = PlayoutMetrics(late, dropped, concealed)

    private fun nextFrame(stream: Stream, now: Long): ShortArray? {
        val expired = stream.pending.filterValues { now >= it.expiresAt }.keys
        late += expired.size
        stream.pending.keys.removeAll(expired)
        if (stream.next == null) {
            if (stream.pending.isEmpty() || now - stream.pending.values.minOf { it.at } < REORDER_START_MS) return null
            stream.next = oldestSequence(stream.pending)
            stream.decoder.resetState()
        }
        val sequence = checkNotNull(stream.next)
        val frame = stream.pending.remove(sequence)
        val samples = ShortArray(RIDE_SAMPLES)
        val decoded = if (frame != null) {
            stream.misses = 0
            decode(stream, frame.bytes, OPUS_OFFSET, opusLength(frame.bytes), samples)
        } else if (stream.misses < MAX_CONCEAL_FRAMES) {
            stream.misses++
            concealed++
            decode(stream, null, 0, 0, samples)
        } else {
            stream.next = null
            stream.misses = 0
            return null
        }
        stream.next = sequence + 1
        return samples.takeIf { decoded == RIDE_SAMPLES }
    }

    private fun decode(stream: Stream, bytes: ByteArray?, offset: Int, length: Int, output: ShortArray): Int =
        runCatching { stream.decoder.decode(bytes, offset, length, output, 0, RIDE_SAMPLES, false) }
            .getOrDefault(0)

    private fun oldestSequence(pending: Map<Int, Frame>): Int =
        pending.keys.reduce { oldest, candidate -> if (serialNewer(oldest, candidate)) candidate else oldest }

    private fun opusLength(bytes: ByteArray): Int = bytes[Int.SIZE_BYTES].toInt() and 255
}
