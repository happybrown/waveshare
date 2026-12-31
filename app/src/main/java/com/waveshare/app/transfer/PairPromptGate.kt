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
