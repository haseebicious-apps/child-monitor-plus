/*
 * This file is part of Child Monitor (v2.0 fork).
 * Modified 2026: Added dual-layer LAN discovery combining active UDP broadcast/unicast
 * probes with fixed Android NsdManager mDNS (API 34+ ServiceInfoCallback + serialized
 * resolve queue for API 21-33) so child devices are discovered reliably on home Wi-Fi.
 *
 * Child Monitor is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Child Monitor is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Child Monitor. If not, see <http://www.gnu.org/licenses/>.
 */
package de.rochefort.childmonitor

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredChild(
    val childId: String,
    val name: String,
    val address: String,
    val port: Int,
    val pinRequired: Boolean,
    val listenersCount: Int,
    val lastSeenMs: Long,
    val source: String
) {
    val dedupeKey: String
        get() = if (childId.isNotBlank()) "id:$childId" else "addr:$address:$port"
}

/**
 * Runs on the Child device inside MonitorService.
 * Responds immediately to parent UDP DISCOVER probes and periodically broadcasts ANNOUNCE beacons.
 */
class UdpBeaconResponder(
    private val context: Context,
    private val infoProvider: () -> BeaconInfo
) {
    data class BeaconInfo(
        val childId: String,
        val name: String,
        val port: Int,
        val pinRequired: Boolean,
        val listenersCount: Int
    )

    private val running = AtomicBoolean(false)
    @Volatile
    private var socket: DatagramSocket? = null
    private var listenThread: Thread? = null
    private var announceThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return

        val sock = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(Protocol.DISCOVERY_UDP_PORT))
                soTimeout = 1000
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to bind UDP discovery port ${Protocol.DISCOVERY_UDP_PORT}", e)
            running.set(false)
            return
        }
        socket = sock

        listenThread = Thread({
            val buf = ByteArray(1024)
            while (running.get()) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    sock.receive(packet)
                    val msg = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val obj = JSONObject(msg)
                    if (obj.optString("magic") == Protocol.DISCOVERY_MAGIC &&
                        obj.optString("type") == "DISCOVER"
                    ) {
                        sendAnnounceTo(sock, packet.address, packet.port)
                    }
                } catch (_: SocketTimeoutException) {
                    // Normal wake-up to re-check running flag
                } catch (e: SocketException) {
                    if (running.get()) {
                        Log.w(TAG, "UDP responder socket closed", e)
                    }
                    break
                } catch (e: Exception) {
                    if (running.get()) {
                        Log.w(TAG, "UDP responder parse/receive error", e)
                    }
                }
            }
        }, "UdpBeaconListener").apply {
            isDaemon = true
            start()
        }

        announceThread = Thread({
            var cycle = 0
            while (running.get()) {
                broadcastNow()
                // Every 5th cycle (~15s), send a tiny unicast pulse to the router so older
                // Wi-Fi chips and mesh bridge/ARP tables never go stale while the screen is off.
                if (cycle % 5 == 0) {
                    sendGatewayKeepalive()
                }
                cycle++
                try {
                    Thread.sleep(ANNOUNCE_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "UdpBeaconAnnouncer").apply {
            isDaemon = true
            start()
        }
    }

    private fun sendGatewayKeepalive() {
        val sock = socket ?: return
        if (!running.get() || sock.isClosed) return
        try {
            val gw = NetworkUtils.getDefaultGateway(context) ?: return
            val pulse = byteArrayOf(0)
            // Send 1-byte UDP discard-port pulse directly to router to keep Wi-Fi/ARP warm
            sock.send(DatagramPacket(pulse, pulse.size, gw, 9))
        } catch (e: Exception) {
            Log.d(TAG, "Gateway keepalive pulse ignored: ${e.message}")
        }
    }

    fun broadcastNow() {
        val sock = socket ?: return
        if (!running.get() || sock.isClosed) return
        val payload = buildAnnounceBytes()
        for (bcast in NetworkUtils.getBroadcastAddresses()) {
            try {
                val packet = DatagramPacket(payload, payload.size, bcast, Protocol.DISCOVERY_UDP_PORT)
                sock.send(packet)
            } catch (e: Exception) {
                Log.d(TAG, "Broadcast send failed to $bcast: ${e.message}")
            }
        }
    }

    private fun sendAnnounceTo(sock: DatagramSocket, address: InetAddress, port: Int) {
        try {
            val payload = buildAnnounceBytes()
            val packet = DatagramPacket(payload, payload.size, address, port)
            sock.send(packet)
        } catch (e: Exception) {
            Log.d(TAG, "Unicast announce reply failed: ${e.message}")
        }
    }

    private fun buildAnnounceBytes(): ByteArray {
        val info = infoProvider()
        return JSONObject()
            .put("magic", Protocol.DISCOVERY_MAGIC)
            .put("type", "ANNOUNCE")
            .put("childId", info.childId)
            .put("name", info.name)
            .put("port", info.port)
            .put("pinRequired", info.pinRequired)
            .put("listeners", info.listenersCount)
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        listenThread?.interrupt()
        announceThread?.interrupt()
        listenThread = null
        announceThread = null
    }

    companion object {
        private const val TAG = "UdpBeaconResponder"
        private const val ANNOUNCE_INTERVAL_MS = 3000L
    }
}

/**
 * Runs on the Parent device inside DiscoverActivity.
 * Combines active UDP LAN discovery with fixed Android NsdManager mDNS discovery.
 */
class ChildDeviceScanner(
    context: Context,
    private val unicastHintProvider: () -> List<String> = { emptyList() },
    private val onDevicesChanged: (List<DiscoveredChild>) -> Unit
) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val callbackExecutor = Executors.newSingleThreadExecutor()

    private val running = AtomicBoolean(false)
    private val devices = ConcurrentHashMap<String, DiscoveredChild>()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    // For API 21-33 serialized mDNS resolution
    private val resolveQueueLock = Any()
    private val resolveQueue = ArrayDeque<Pair<NsdServiceInfo, Int>>()
    private var isResolving = false

    // For API 34+ ServiceInfoCallbacks
    private val activeInfoCallbacks = ConcurrentHashMap<String, Any>()

    // UDP sockets (one bound to 10001 for passive broadcasts if available, one ephemeral for active probes)
    @Volatile
    private var udpProbeSocket: DatagramSocket? = null
    @Volatile
    private var udpBroadcastSocket: DatagramSocket? = null
    private var udpProbeThread: Thread? = null
    private var udpListenThread: Thread? = null
    private var udpBroadcastListenThread: Thread? = null

    private val pruneRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            val now = System.currentTimeMillis()
            var removed = false
            val iter = devices.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.value.source == "udp" && now - entry.value.lastSeenMs > STALE_TIMEOUT_MS) {
                    iter.remove()
                    removed = true
                }
            }
            if (removed) {
                notifyDevices()
            }
            mainHandler.postDelayed(this, PRUNE_INTERVAL_MS)
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        devices.clear()
        acquireMulticastLock()
        startUdpScanner()
        startMdnsDiscovery()
        mainHandler.postDelayed(pruneRunnable, PRUNE_INTERVAL_MS)
    }

    fun refresh() {
        if (!running.get()) {
            start()
            return
        }
        // Send an immediate UDP probe burst and restart mDNS discovery cleanly
        Thread({
            sendUdpDiscoverBurst()
        }, "UdpRefreshProbe").start()
        stopMdnsDiscovery()
        mainHandler.postDelayed({
            if (running.get()) {
                startMdnsDiscovery()
            }
        }, 200)
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        mainHandler.removeCallbacks(pruneRunnable)
        stopMdnsDiscovery()
        stopUdpScanner()
        releaseMulticastLock()
    }

    fun shutdown() {
        stop()
        callbackExecutor.shutdownNow()
    }

    private fun acquireMulticastLock() {
        try {
            val lock = wifiManager.createMulticastLock("ChildMonitorScannerLock")
            lock.setReferenceCounted(false)
            lock.acquire()
            multicastLock = lock
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire MulticastLock", e)
        }
    }

    private fun releaseMulticastLock() {
        try {
            multicastLock?.let {
                if (it.isHeld) it.release()
            }
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    // --- UDP Scanner ---

    private fun startUdpScanner() {
        try {
            val probeSock = DatagramSocket().apply {
                broadcast = true
                soTimeout = 1000
            }
            udpProbeSocket = probeSock

            udpListenThread = Thread({
                receiveLoop(probeSock)
            }, "UdpProbeReceiver").apply {
                isDaemon = true
                start()
            }

            // Also listen on DISCOVERY_UDP_PORT for unsolicited beacons if port is free
            try {
                val bcastSock = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(Protocol.DISCOVERY_UDP_PORT))
                    soTimeout = 1000
                }
                udpBroadcastSocket = bcastSock
                udpBroadcastListenThread = Thread({
                    receiveLoop(bcastSock)
                }, "UdpBroadcastReceiver").apply {
                    isDaemon = true
                    start()
                }
            } catch (e: Exception) {
                Log.d(TAG, "Passive UDP port ${Protocol.DISCOVERY_UDP_PORT} busy (normal if same-device): ${e.message}")
            }

            udpProbeThread = Thread({
                while (running.get()) {
                    sendUdpDiscoverBurst()
                    try {
                        Thread.sleep(PROBE_INTERVAL_MS)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }, "UdpProbeSender").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start UDP scanner", e)
        }
    }

    private fun sendUdpDiscoverBurst() {
        val sock = udpProbeSocket ?: return
        if (!running.get() || sock.isClosed) return
        val payload = JSONObject()
            .put("magic", Protocol.DISCOVERY_MAGIC)
            .put("type", "DISCOVER")
            .toString()
            .toByteArray(Charsets.UTF_8)

        val targets = NetworkUtils.getBroadcastAddresses()
        for (target in targets) {
            try {
                val packet = DatagramPacket(payload, payload.size, target, Protocol.DISCOVERY_UDP_PORT)
                sock.send(packet)
            } catch (e: Exception) {
                Log.d(TAG, "UDP discover send failed to $target: ${e.message}")
            }
        }

        // Also send direct unicast probes to known recent/manual child IPs so discovery works
        // even on mesh routers that filter cross-node broadcast and multicast packets.
        for (host in unicastHintProvider()) {
            if (host.isBlank()) continue
            try {
                val addr = InetAddress.getByName(host)
                val packet = DatagramPacket(payload, payload.size, addr, Protocol.DISCOVERY_UDP_PORT)
                sock.send(packet)
            } catch (e: Exception) {
                Log.d(TAG, "UDP unicast hint probe failed to $host: ${e.message}")
            }
        }
    }

    private fun receiveLoop(sock: DatagramSocket) {
        val buf = ByteArray(1024)
        while (running.get() && !sock.isClosed) {
            try {
                val packet = DatagramPacket(buf, buf.size)
                sock.receive(packet)
                val hostAddr = packet.address?.hostAddress?.substringBefore('%') ?: continue
                val msg = String(packet.data, 0, packet.length, Charsets.UTF_8)
                val obj = JSONObject(msg)
                if (obj.optString("magic") != Protocol.DISCOVERY_MAGIC) continue
                if (obj.optString("type") != "ANNOUNCE") continue

                val childId = obj.optString("childId", "")
                val name = obj.optString("name", "Child Device").ifBlank { "Child Device" }
                val port = obj.optInt("port", Protocol.DEFAULT_STREAM_PORT)
                val pinRequired = obj.optBoolean("pinRequired", false)
                val listeners = obj.optInt("listeners", 0)
                if (port <= 0) continue

                upsertDevice(
                    DiscoveredChild(
                        childId = childId,
                        name = name,
                        address = hostAddr,
                        port = port,
                        pinRequired = pinRequired,
                        listenersCount = listeners,
                        lastSeenMs = System.currentTimeMillis(),
                        source = "udp"
                    )
                )
            } catch (_: SocketTimeoutException) {
                // Keep looping while running
            } catch (_: SocketException) {
                break
            } catch (e: Exception) {
                if (running.get()) {
                    Log.d(TAG, "UDP receive parse error: ${e.message}")
                }
            }
        }
    }

    private fun stopUdpScanner() {
        try { udpProbeSocket?.close() } catch (_: Exception) {}
        try { udpBroadcastSocket?.close() } catch (_: Exception) {}
        udpProbeSocket = null
        udpBroadcastSocket = null
        udpProbeThread?.interrupt()
        udpListenThread?.interrupt()
        udpBroadcastListenThread?.interrupt()
        udpProbeThread = null
        udpListenThread = null
        udpBroadcastListenThread = null
    }

    // --- Fixed mDNS Scanner ---

    private fun startMdnsDiscovery() {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.d(TAG, "mDNS discovery started for $regType")
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!running.get()) return
                Log.d(TAG, "mDNS service found: ${service.serviceName} (${service.serviceType})")
                if (!service.serviceType.startsWith("_childmonitor._tcp")) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    registerInfoCallbackApi34(service)
                } else {
                    enqueueResolveLegacy(service, attempt = 0)
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                Log.d(TAG, "mDNS service lost: ${service.serviceName}")
                // NEVER release multicastLock here!
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    unregisterInfoCallbackApi34(service.serviceName)
                }
                val cleanName = cleanServiceName(service.serviceName)
                val removed = devices.entries.removeAll { (_, v) ->
                    v.source == "mdns" && v.name == cleanName
                }
                if (removed) notifyDevices()
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.d(TAG, "mDNS discovery stopped: $serviceType")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "mDNS startDiscovery failed: $errorCode")
                try {
                    nsdManager.stopServiceDiscovery(this)
                } catch (_: Exception) {
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "mDNS stopDiscovery failed: $errorCode")
            }
        }

        discoveryListener = listener
        try {
            nsdManager.discoverServices(
                Protocol.MDNS_SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                listener
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to call discoverServices", e)
            discoveryListener = null
        }
    }

    private fun stopMdnsDiscovery() {
        discoveryListener?.let { listener ->
            discoveryListener = null
            try {
                nsdManager.stopServiceDiscovery(listener)
            } catch (e: Exception) {
                Log.d(TAG, "stopServiceDiscovery ignored: ${e.message}")
            }
        }
        synchronized(resolveQueueLock) {
            resolveQueue.clear()
            isResolving = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            for (key in activeInfoCallbacks.keys.toList()) {
                unregisterInfoCallbackApi34(key)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun registerInfoCallbackApi34(service: NsdServiceInfo) {
        val key = service.serviceName
        if (activeInfoCallbacks.containsKey(key)) return
        val cb = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                Log.w(TAG, "ServiceInfoCallback registration failed: $errorCode for $key")
                activeInfoCallbacks.remove(key)
            }

            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                if (!running.get()) return
                val bestAddr = NetworkUtils.pickBestAddress(serviceInfo.hostAddresses) ?: return
                handleResolvedMdns(serviceInfo, bestAddr)
            }

            override fun onServiceLost() {
                val cleanName = cleanServiceName(key)
                if (devices.entries.removeAll { (_, v) -> v.source == "mdns" && v.name == cleanName }) {
                    notifyDevices()
                }
            }

            override fun onServiceInfoCallbackUnregistered() {
                activeInfoCallbacks.remove(key)
            }
        }
        activeInfoCallbacks[key] = cb
        try {
            nsdManager.registerServiceInfoCallback(service, callbackExecutor, cb)
        } catch (e: Exception) {
            Log.w(TAG, "registerServiceInfoCallback failed for $key", e)
            activeInfoCallbacks.remove(key)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun unregisterInfoCallbackApi34(key: String) {
        val cb = activeInfoCallbacks.remove(key) as? NsdManager.ServiceInfoCallback ?: return
        try {
            nsdManager.unregisterServiceInfoCallback(cb)
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun enqueueResolveLegacy(service: NsdServiceInfo, attempt: Int) {
        synchronized(resolveQueueLock) {
            resolveQueue.addLast(service to attempt)
            if (isResolving) return
            isResolving = true
        }
        processNextResolveLegacy()
    }

    @Suppress("DEPRECATION")
    private fun processNextResolveLegacy() {
        val next = synchronized(resolveQueueLock) {
            if (!running.get() || resolveQueue.isEmpty()) {
                isResolving = false
                return
            }
            resolveQueue.removeFirst()
        }
        val (service, attempt) = next
        try {
            nsdManager.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "mDNS resolve failed ($errorCode) attempt=$attempt for ${serviceInfo.serviceName}")
                    if (running.get() && errorCode == NsdManager.FAILURE_ALREADY_ACTIVE && attempt < 3) {
                        mainHandler.postDelayed({
                            if (running.get()) {
                                enqueueResolveLegacy(serviceInfo, attempt + 1)
                            }
                        }, 300L * (attempt + 1))
                    }
                    processNextResolveLegacy()
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    if (running.get()) {
                        val host = serviceInfo.host
                        if (host != null) {
                            val best = NetworkUtils.pickBestAddress(listOf(host))
                            if (best != null) {
                                handleResolvedMdns(serviceInfo, best)
                            }
                        }
                    }
                    processNextResolveLegacy()
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "resolveService exception", e)
            processNextResolveLegacy()
        }
    }

    private fun handleResolvedMdns(serviceInfo: NsdServiceInfo, address: String) {
        val port = serviceInfo.port
        if (port <= 0) return
        val attrs = serviceInfo.attributes
        val childId = attrs["id"]?.let { String(it, Charsets.UTF_8) }.orEmpty()
        val attrName = attrs["name"]?.let { String(it, Charsets.UTF_8) }.orEmpty()
        val pinRequired = attrs["pin"]?.let { String(it, Charsets.UTF_8) == "1" } ?: false
        val listeners = attrs["n"]?.let { String(it, Charsets.UTF_8).toIntOrNull() } ?: 0
        val displayName = attrName.ifBlank { cleanServiceName(serviceInfo.serviceName) }

        upsertDevice(
            DiscoveredChild(
                childId = childId,
                name = displayName,
                address = address,
                port = port,
                pinRequired = pinRequired,
                listenersCount = listeners,
                lastSeenMs = System.currentTimeMillis(),
                source = "mdns"
            )
        )
    }

    private fun upsertDevice(incoming: DiscoveredChild) {
        val key = incoming.dedupeKey
        // Also remove any address-only placeholder if we now have the childId for the same IP:port
        if (incoming.childId.isNotBlank()) {
            devices.remove("addr:${incoming.address}:${incoming.port}")
        }
        val existing = devices[key]
        val merged = if (existing != null && existing.source == "udp" && incoming.source == "mdns") {
            // Keep richer live UDP metadata if UDP saw it recently
            if (System.currentTimeMillis() - existing.lastSeenMs < 6000L) {
                existing.copy(lastSeenMs = System.currentTimeMillis())
            } else {
                incoming
            }
        } else {
            incoming
        }
        devices[key] = merged
        notifyDevices()
    }

    private fun notifyDevices() {
        val snapshot = devices.values.sortedBy { it.name.lowercase() }
        mainHandler.post {
            if (running.get()) {
                onDevicesChanged(snapshot)
            }
        }
    }

    private fun cleanServiceName(raw: String): String {
        return raw.replace("\\\\032", " ")
            .replace("\\032", " ")
            .removePrefix("ChildMonitor on ")
            .trim()
            .ifEmpty { raw }
    }

    companion object {
        private const val TAG = "ChildDeviceScanner"
        private const val PROBE_INTERVAL_MS = 4000L
        private const val PRUNE_INTERVAL_MS = 3000L
        private const val STALE_TIMEOUT_MS = 14000L
    }
}
