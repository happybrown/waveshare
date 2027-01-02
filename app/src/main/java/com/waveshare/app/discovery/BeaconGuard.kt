package com.waveshare.app.discovery

/**
 * Admission control for unauthenticated UDP discovery beacons.
 *
 * Beacons carry no proof of identity, so the defenses are about bounding the
 * damage: one source IP may claim only a few device ids (a flooder cannot
 * fill the peer map with 64 fake ids from one address and push real devices
 * out), an id already bound to one IP cannot be hijacked by a beacon from
 * another IP while it is fresh, packets from one IP are rate-limited, and
 * publishing the peer list is debounced instead of sorting on every packet.
 */
class BeaconGuard(
    private val maxIdsPerIp: Int = 4,
    private val minPacketIntervalMs: Long = 250L,
    private val publishDebounceMs: Long = 500L,
    private val bindingFreshMs: Long = 6_000L
) {
    private val idsByIp = HashMap<String, MutableSet<String>>()
    private val ipById = HashMap<String, Pair<String, Long>>()
    private val lastPacketAtMs = HashMap<String, Long>()
    private var lastPublishAtMs = 0L

    /**
     * True when a beacon for [id] from [ip] may update the peer map.
     * Records the packet/id binding when admitted.
     */
    @Synchronized
    fun tryAdmit(id: String, ip: String, nowMs: Long): Boolean {
        val last = lastPacketAtMs[ip]
        if (last != null && nowMs - last < minPacketIntervalMs) return false
        val bound = ipById[id]
        if (bound != null && bound.first != ip && nowMs - bound.second < bindingFreshMs) {
            return false
        }
        val ids = idsByIp.getOrPut(ip) { mutableSetOf() }
        if (id !in ids && ids.size >= maxIdsPerIp) return false
        // Rebinding after the old binding went stale: drop the id from the old IP.
        if (bound != null && bound.first != ip) idsByIp[bound.first]?.remove(id)
        ids.add(id)
        ipById[id] = ip to nowMs
        lastPacketAtMs[ip] = nowMs
        if (lastPacketAtMs.size > 256) {
            lastPacketAtMs.entries.removeIf { nowMs - it.value >= bindingFreshMs }
        }
        return true
    }

    /** True at most once per debounce window; callers publish the peer list then. */
    @Synchronized
    fun shouldPublish(nowMs: Long): Boolean {
        if (nowMs - lastPublishAtMs < publishDebounceMs) return false
        lastPublishAtMs = nowMs
        return true
    }
}
