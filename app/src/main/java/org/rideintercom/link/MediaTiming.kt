package org.rideintercom.link

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel

internal const val FRAME_MS = 20L
internal const val PLAYOUT_MAX_AGE_MS = 120L
internal const val INGRESS_MAX_AGE_MS = 60L
internal const val RADIO_MAX_AGE_MS = 50L
internal const val RADIO_STALL_MS = 1_200L
internal const val PEER_MEDIA_BUDGET_MS = 140

/** 32-bit serial arithmetic. The exact half range has no defined ordering. */
internal fun serialNewer(sequence: Int, previous: Int?): Boolean = previous == null || sequence - previous > 0

/** Allows at most 63 frames of reordering and rejects repeats, ancient and half-range-ambiguous serials. */
internal class SerialWindow {
    private var latest: Int? = null
    private var seen = 0L

    fun accept(sequence: Int): Boolean {
        val previous = latest
        if (previous == null) {
            latest = sequence
            seen = 1L
            return true
        }
        val delta = sequence - previous
        if (delta > 0) {
            seen = if (delta >= Long.SIZE_BITS) 1L else (seen shl delta) or 1L
            latest = sequence
            return true
        }
        if (delta <= -Long.SIZE_BITS) return false
        val bit = 1L shl -delta
        if (seen and bit != 0L) return false
        seen = seen or bit
        return true
    }
}

internal data class QueuedMedia<T>(val value: T, val at: Long)

/** Both producers timestamp at arrival; a single consumer owns router and topology state. */
internal class MediaInbox<T>(capacity: Int, private val maxAgeMs: Long, private val clock: () -> Long) {
    val overflow = AtomicLong()
    val late = AtomicLong()
    private val queue = Channel<QueuedMedia<T>>(capacity, BufferOverflow.DROP_OLDEST) { overflow.incrementAndGet() }

    fun offer(value: T) { queue.trySend(QueuedMedia(value, clock())) }

    suspend fun receive(): QueuedMedia<T>? {
        for (entry in queue) {
            if (clock() - entry.at <= maxAgeMs) return entry
            late.incrementAndGet()
        }
        return null
    }

    fun cancel() { queue.cancel() }
}

/** Only terminal call failure uses this backoff. WebSocket/ICE retry stays in WebRtcCall. */
internal class InternetRetry {
    private var failures = 0
    private var next = 0L

    fun tick(now: Long, enabled: Boolean, active: Boolean, start: () -> Unit) {
        if (enabled && !active && now >= next) start()
    }
    fun failed(now: Long) {
        next = now + (1_000L shl failures.coerceAtMost(4))
        failures = (failures + 1).coerceAtMost(4)
    }

    fun connected() {
        failures = 0
        next = 0L
    }
}
