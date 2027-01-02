package com.waveshare.app.discovery

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class PeerDevice(
    val deviceId: String,
    val displayName: String,
    val model: String,
    val ipAddress: String,
    val transferPort: Int,
    val lastSeenMs: Long,
    val trusted: Boolean = false
)

/**
 * UDP Broadcast beacon discovery (primary engine).
 * Works reliably on Galaxy Tab A6 (API 22~27) where NSD/mDNS is often flaky.
 */
class UdpDiscoveryEngine(
    context: Context,
    private val deviceNameProvider: () -> String,
    private val transferPort: Int = DEFAULT_TRANSFER_PORT,
    private val discoveryPort: Int = DEFAULT_DISCOVERY_PORT
) {
    private val appContext = context.applicationContext
    private val selfId = UUID.randomUUID().toString()
    private val peersMap = ConcurrentHashMap<String, PeerDevice>()
    private val beaconGuard = BeaconGuard()
    private val _peers = MutableStateFlow<List<PeerDevice>>(emptyList())
    val peers: StateFlow<List<PeerDevice>> = _peers.asStateFlow()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var beaconJob: Job? = null
    private var listenJob: Job? = null
    private var socket: DatagramSocket? = null

    /** Set when the beacon should go out right away (e.g. the display name just changed). */
    @Volatile
    private var announceRequested = false

    /**
     * Sends the next beacon immediately instead of waiting out the 1.5s interval, so a
     * changed [deviceNameProvider] value reaches nearby devices right away.
     */
    fun requestAnnounce() {
        announceRequested = true
    }

    @Synchronized
    fun start(scope: CoroutineScope): Boolean {
        if (beaconJob != null) return true
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        multicastLock = wifi?.createMulticastLock("waveshare_discovery")?.apply {
            setReferenceCounted(false)
            acquire()
        }

        // Created before either job starts, so the beacon never races a null socket
        // and stop() closes the exact instance the listener is blocked on.
        val s = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(discoveryPort))
                soTimeout = 1000
            }
        } catch (e: Exception) {
            multicastLock?.takeIf { it.isHeld }?.release()
            multicastLock = null
            return false
        }
        socket = s
        listenJob = scope.launch(Dispatchers.IO) {
            try {
                val buf = ByteArray(1024)
                while (isActive) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        s.receive(packet)
                        val json = JSONObject(String(packet.data, 0, packet.length, Charsets.UTF_8))
                        // Beacons are unauthenticated: bound and sanitize everything,
                        // and cap the map so id-flooding cannot grow it without limit.
                        val id = json.optString("id").take(64)
                        val port = json.optInt("port", DEFAULT_TRANSFER_PORT)
                        val sourceIp = packet.address.hostAddress ?: continue
                        val nowMs = System.currentTimeMillis()
                        if (id.isNotEmpty() && id != selfId && port in 1024..65535 &&
                            (peersMap.containsKey(id) || peersMap.size < MAX_PEERS) &&
                            beaconGuard.tryAdmit(id, sourceIp, nowMs)
                        ) {
                            val isNew = !peersMap.containsKey(id)
                            peersMap[id] = PeerDevice(
                                deviceId = id,
                                displayName = sanitizeLabel(json.optString("name", "Android")),
                                model = sanitizeLabel(json.optString("model", "")),
                                ipAddress = sourceIp,
                                transferPort = port,
                                lastSeenMs = nowMs
                            )
                            // Debounced: a beacon flood must not sort+publish per packet.
                            // A brand-new peer still appears within the debounce window.
                            if (isNew || beaconGuard.shouldPublish(nowMs)) publishPeers()
                        }
                    } catch (_: Exception) {
                        evictStalePeers()
                    }
                }
            } finally {
                s.close()
                if (socket === s) socket = null
            }
        }

        beaconJob = scope.launch(Dispatchers.IO) {
            val broadcastAddr = InetAddress.getByName("255.255.255.255")
            while (isActive) {
                try {
                    val payload = JSONObject().apply {
                        put("id", selfId)
                        put("name", deviceNameProvider())
                        put("model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                        put("port", transferPort)
                        put("ver", 2)
                    }.toString().toByteArray(Charsets.UTF_8)
                    val packet = DatagramPacket(payload, payload.size, broadcastAddr, discoveryPort)
                    socket?.send(packet)
                } catch (_: Exception) {
                    // Best-effort beacon; user can fall back to QR/IP pairing.
                }
                evictStalePeers()
                // Sleep in small slices so requestAnnounce() wakes the beacon quickly.
                var waited = 0L
                while (isActive && waited < BEACON_INTERVAL_MS && !announceRequested) {
                    delay(ANNOUNCE_POLL_MS)
                    waited += ANNOUNCE_POLL_MS
                }
                announceRequested = false
            }
        }
        return true
    }

    @Synchronized
    fun stop() {
        beaconJob?.cancel()
        listenJob?.cancel()
        beaconJob = null
        listenJob = null
        announceRequested = false
        socket?.close()
        socket = null
        multicastLock?.takeIf { it.isHeld }?.release()
        multicastLock = null
        peersMap.clear()
        _peers.value = emptyList()
    }

    private fun evictStalePeers() {
        val now = System.currentTimeMillis()
        val removed = peersMap.entries.removeIf { now - it.value.lastSeenMs > STALE_TIMEOUT_MS }
        if (removed) publishPeers()
    }

    private fun publishPeers() {
        _peers.value = peersMap.values.sortedBy { it.displayName.lowercase() }
    }

    private fun sanitizeLabel(raw: String): String =
        raw.replace(Regex("[\\x00-\\x1F\\x7F]"), " ").trim().take(48).ifEmpty { "Android" }

    companion object {
        private const val MAX_PEERS = 64
        const val DEFAULT_DISCOVERY_PORT = 48555
        const val DEFAULT_TRANSFER_PORT = 48556
        private const val BEACON_INTERVAL_MS = 1500L
        private const val ANNOUNCE_POLL_MS = 100L
        private const val STALE_TIMEOUT_MS = 6000L
    }
}
