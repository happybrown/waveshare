package com.waveshare.app.transfer

/**
 * Admission control for incoming pair prompts, so a LAN peer cannot flood the user with
 * accept dialogs or starve a legitimate sender:
 *
 *  - at most [maxConcurrent] prompts wait at once (the service shows them one by one),
 *  - one prompt per sender address at a time,
 *  - after a prompt from an address is rejected or times out, that address cools down for
 *    [cooldownMs] before it may prompt again (an accepted prompt has no cooldown).
 *
 * Pure logic with the clock passed in, so it is unit-testable without Android.
 */
class PairPromptGate(
    private val maxConcurrent: Int = 4,
    private val cooldownMs: Long = 30_000L
) {
    private val active = mutableSetOf<String>()
    private val cooldownUntilMs = mutableMapOf<String, Long>()

    /**
     * Admits a prompt from [address] at [nowMs]. On true the caller owns the slot and must
     * call [exit] exactly once when the prompt is decided; on false the request should be
     * auto-rejected without showing anything.
     */
    @Synchronized
    fun tryEnter(address: String, nowMs: Long): Boolean {
        val key = address.ifEmpty { UNKNOWN_ADDRESS }
        if (active.size >= maxConcurrent) return false
        if (key in active) return false
        val until = cooldownUntilMs[key]
        if (until != null && nowMs < until) return false
        active.add(key)
        return true
    }

    /** Releases the slot taken by [tryEnter]; a rejection starts the address's cooldown. */
    @Synchronized
    fun exit(address: String, accepted: Boolean, nowMs: Long) {
        val key = address.ifEmpty { UNKNOWN_ADDRESS }
        active.remove(key)
        if (accepted) {
            cooldownUntilMs.remove(key)
        } else {
            cooldownUntilMs[key] = nowMs + cooldownMs
        }
        // Keep the map from growing with one entry per address ever seen on the LAN.
        if (cooldownUntilMs.size > MAX_TRACKED_ADDRESSES) {
            cooldownUntilMs.entries.removeAll { it.value <= nowMs }
        }
    }

    @Synchronized
    fun activeCount(): Int = active.size

    private companion object {
        const val UNKNOWN_ADDRESS = "<unknown>"
        const val MAX_TRACKED_ADDRESSES = 256
    }
}

/**
 * How long a queued pair prompt may wait.
 *
 * The decision timer runs from when the prompt reaches the head of the queue (is actually
 * shown), not from when it arrived: a prompt queued behind another must not expire moments
 * after appearing. The total wait is still capped, because the sender only waits
 * [TransferProtocol.PAIR_WAIT_TIMEOUT_MS] for the PAIR_ACCEPT/REJECT reply -- letting a queued prompt
 * sit longer would mean answering a sender that has already given up. So the head gets
 * [HEAD_TIMEOUT_MS] from promotion, shortened only by whatever of [TOTAL_WAIT_MS] the
 * queue wait already consumed.
 */
object PairPromptTiming {
    const val HEAD_TIMEOUT_MS = 60_000L

    /** Margin for the reply to reach the sender before its wait ends. */
    private const val RESPONSE_MARGIN_MS = 5_000L

    /** Derived from the sender's wait, so the two caps cannot drift apart. */
    const val TOTAL_WAIT_MS = TransferProtocol.PAIR_WAIT_TIMEOUT_MS - RESPONSE_MARGIN_MS

    /** Time left to wait for promotion to head before giving up (auto-reject). */
    fun queueWaitMs(arrivedAtMs: Long, nowMs: Long): Long =
        (TOTAL_WAIT_MS - (nowMs - arrivedAtMs)).coerceAtLeast(0L)

    /** Decision window once shown: full head timeout, bounded by the total-wait cap. */
    fun headWaitMs(arrivedAtMs: Long, becameHeadAtMs: Long): Long =
        minOf(HEAD_TIMEOUT_MS, TOTAL_WAIT_MS - (becameHeadAtMs - arrivedAtMs)).coerceAtLeast(0L)
}
