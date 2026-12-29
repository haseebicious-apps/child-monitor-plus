/*
 * This file is part of Child Monitor (v2.0 fork).
 * Modified 2026: Rebuilt for multi-parent simultaneous streaming, 4-digit PIN
 * authentication with trusted-device tokens, brute-force rate limiting,
 * UDP + mDNS discovery, WakeLock/WifiLock/MulticastLock, and clean audio lifecycle.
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

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class MonitorService : Service() {

    data class MonitorState(
        val isRunning: Boolean,
        val deviceName: String,
        val port: Int,
        val addresses: List<NetworkUtils.LocalAddress>,
        val activeListeners: List<Protocol.ListenerInfo>,
        val pinEnabled: Boolean,
        val trustedParents: List<TrustedParent>,
        val cameraAllowed: Boolean = false,
        val cameraActive: Boolean = false,
        val cameraFacing: String = Protocol.CAMERA_BACK,
        val lightBrightness: Int = 0,
        val lightTemporary: Boolean = true,
        val lightColor: String = Protocol.LIGHT_COLOR_RED,
        val flashHardwareAvailable: Boolean = false,
        val flashAllowed: Boolean = false,
        val flashLevel: Int = 0,
        val flashMaxLevel: Int = 1,
        val flashHardwareMaxLevel: Int = 1,
        val flashTemporary: Boolean = true,
        val errorMessage: String? = null
    )

    private val binder: IBinder = MonitorBinder()
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var prefs: DevicePrefs
    private lateinit var notificationManager: NotificationManager
    private lateinit var nsdManager: NsdManager
    private lateinit var connectivityManager: ConnectivityManager

    private var wakeLock: PowerManager.WakeLock? = null
    private var screenWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    // Remote child screen night-light state (Red by default for sleep safety)
    @Volatile
    private var childLightBrightness: Int = 0
    @Volatile
    private var childLightTemporary: Boolean = true
    @Volatile
    private var childLightColor: String = Protocol.LIGHT_COLOR_RED
    private val lightAutoOffRunnable = Runnable {
        applyChildLight(brightness = 0, temporary = true, durationSec = 30, color = Protocol.LIGHT_COLOR_RED)
    }

    // Opt-in remote rear flashlight state (OFF by default; requires safety test on child device)
    @Volatile
    private var childFlashTemporary: Boolean = true
    private val flashAutoOffRunnable = Runnable {
        applyChildFlash(level = 0, temporary = true, durationSec = 30)
    }
    private val flashTestOffRunnable = Runnable {
        cameraStreamer.turnOffRearFlash()
        broadcastFlashState()
        emitState()
    }

    // Talk-to-Baby speaker state (plays parent's voice on child speaker & suppresses mic echo)
    private val speakerLock = Any()
    @Volatile
    private var activeChildSpeakerId: String? = null
    @Volatile
    private var activeChildSpeakerName: String = ""
    @Volatile
    private var childSpeakMuteUntilMs: Long = 0L
    private var childSpeakerTrack: AudioTrack? = null
    private var childSpeakDecodeBuf = ShortArray(2048)

    private val serviceRunning = AtomicBoolean(false)
    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var boundPort: Int = Protocol.DEFAULT_STREAM_PORT
    @Volatile
    private var lastError: String? = null

    private var acceptThread: Thread? = null
    private var udpResponder: UdpBeaconResponder? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var mdnsRetryCount = 0

    private val activeClients = ConcurrentHashMap<String, ClientSession>()
    private val videoWatchers = ConcurrentHashMap<String, Boolean>()
    private lateinit var cameraStreamer: ChildCameraStreamer
    private val audioLock = Any()
    private val audioRunning = AtomicBoolean(false)
    private var audioThread: Thread? = null
    @Volatile
    private var useOpusAudio: Boolean = false
    @Volatile
    private var hardwareHevcAvailable: Boolean = false

    // Simple brute-force rate limiter for 4-digit PIN: key -> (failedCount, lockoutUntilMs)
    private val failedAttempts = ConcurrentHashMap<String, Pair<Int, Long>>()

    var onStateChanged: ((MonitorState) -> Unit)? = null
        set(value) {
            field = value
            if (value != null) {
                emitState()
            }
        }

    override fun onCreate() {
        super.onCreate()
        prefs = DevicePrefs(this)
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nsdManager = getSystemService(Context.NSD_SERVICE) as NsdManager
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        // Probe built-in AOSP Opus 48 kHz encoder + hardware HEVC encoder once at startup
        val probeOpus = OpusAudioEncoder.createOrNull()
        if (probeOpus != null) {
            useOpusAudio = true
            probeOpus.release()
        } else {
            useOpusAudio = false
        }
        hardwareHevcAvailable = CodecUtils.hasHardwareHevcEncoder()
        Log.i(TAG, "Child capabilities: opus48k=$useOpusAudio, hwHevcEncoder=$hardwareHevcAvailable")

        cameraStreamer = ChildCameraStreamer(
            context = this,
            onPacket = { isConfig, isKeyFrame, isFront, isHevc, rot, width, height, ptsUs, data ->
                if (videoWatchers.isEmpty()) return@ChildCameraStreamer
                val payload = Protocol.encodeH264Packet(
                    isConfig = isConfig,
                    isKeyFrame = isKeyFrame,
                    isFront = isFront,
                    isHevc = isHevc,
                    rotationDegrees = rot,
                    width = width,
                    height = height,
                    presentationTimeUs = ptsUs,
                    data = data
                )
                val frame = Protocol.Frame(Protocol.FRAME_VIDEO_H264, payload)
                for (watcherId in videoWatchers.keys) {
                    activeClients[watcherId]?.enqueueH264Video(frame, isConfig, isKeyFrame)
                }
            },
            onStateChanged = { camStatus ->
                if (!camStatus.active) {
                    videoWatchers.clear()
                }
                broadcastVideoState(camStatus)
                broadcastFlashState()
                updateNotification()
                emitState()
            }
        )
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Log.i(TAG, "Stop action received from notification")
            stopSelf()
            return START_NOT_STICKY
        }

        startOrUpdateForeground()

        if (serviceRunning.compareAndSet(false, true)) {
            acquireLocks()
            registerNetworkCallback()
            startServerLoop()
        }
        emitState()
        return START_STICKY
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun isCameraAllowed(): Boolean {
        return prefs.remoteCameraEnabled && hasCameraPermission() && cameraStreamer.hasCameraHardware()
    }

    private fun isFlashAllowed(): Boolean {
        return prefs.remoteFlashEnabled && cameraStreamer.hasRearFlashHardware()
    }

    fun startOrUpdateForeground() {
        val notification = buildNotification()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (isCameraAllowed()) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
        } catch (e: Exception) {
            Log.w(TAG, "startForeground update warning: ${e.message}")
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        Log.i(TAG, "MonitorService stopping")
        serviceRunning.set(false)
        mainHandler.removeCallbacksAndMessages(null)

        unregisterNetworkCallback()
        stopUdpResponder()
        unregisterMdnsService()

        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null

        for (client in activeClients.values.toList()) {
            client.close()
        }
        activeClients.clear()
        videoWatchers.clear()
        cameraStreamer.turnOffRearFlash()
        cameraStreamer.stop()
        stopChildSpeaker(broadcastStop = false)
        releaseScreenWakeLock()
        stopAudioCapture()
        releaseLocks()

        notificationManager.cancel(NOTIFICATION_ID)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    fun getCurrentState(): MonitorState {
        return MonitorState(
            isRunning = serviceRunning.get(),
            deviceName = prefs.deviceName,
            port = boundPort,
            addresses = NetworkUtils.getLocalAddresses(),
            activeListeners = getListenerInfoList(),
            pinEnabled = prefs.isPinEnabled(),
            trustedParents = prefs.getTrustedParents(),
            cameraAllowed = isCameraAllowed(),
            cameraActive = cameraStreamer.isActive(),
            cameraFacing = cameraStreamer.currentFacing,
            lightBrightness = childLightBrightness,
            lightTemporary = childLightTemporary,
            lightColor = childLightColor,
            flashHardwareAvailable = cameraStreamer.hasRearFlashHardware(),
            flashAllowed = isFlashAllowed(),
            flashLevel = cameraStreamer.getCurrentFlashLevel(),
            flashMaxLevel = cameraStreamer.getCurrentFlashMaxLevel(),
            flashHardwareMaxLevel = cameraStreamer.getHardwareFlashMaxLevel(),
            flashTemporary = childFlashTemporary,
            errorMessage = lastError
        )
    }

    fun turnOffChildLight() {
        applyChildLight(brightness = 0, temporary = true, durationSec = 30, color = Protocol.LIGHT_COLOR_RED)
    }

    fun turnOffChildFlash() {
        applyChildFlash(level = 0, temporary = true, durationSec = 30)
    }

    /**
     * Brief 3-second test flash at the lowest supported brightness level so the parent can
     * verify their red filter film in place on the child phone before enabling remote flash.
     */
    fun testRearFlashBrief() {
        if (!cameraStreamer.hasRearFlashHardware()) return
        mainHandler.removeCallbacks(flashTestOffRunnable)
        mainHandler.removeCallbacks(flashAutoOffRunnable)
        cameraStreamer.setRearFlashLevel(1)
        emitState()
        mainHandler.postDelayed(flashTestOffRunnable, 3_000L)
    }

    fun cancelTestRearFlash() {
        mainHandler.removeCallbacks(flashTestOffRunnable)
        if (!isFlashAllowed()) {
            cameraStreamer.turnOffRearFlash()
            emitState()
        }
    }

    /**
     * Called by MonitorActivity whenever PIN, device name, remote camera setting, or trusted list changes.
     */
    fun onSettingsChanged(revokedClientId: String? = null, revokeAll: Boolean = false) {
        if (revokeAll) {
            for (client in activeClients.values.toList()) {
                client.close()
            }
        } else if (!revokedClientId.isNullOrBlank()) {
            activeClients[revokedClientId]?.close()
        }
        if (!isCameraAllowed()) {
            videoWatchers.clear()
            cameraStreamer.stop()
        }
        if (!isFlashAllowed()) {
            mainHandler.removeCallbacks(flashAutoOffRunnable)
            cameraStreamer.turnOffRearFlash()
        }
        if (serviceRunning.get()) {
            startOrUpdateForeground()
            broadcastVideoState(cameraStreamer.getCurrentStatus())
            broadcastFlashState()
            udpResponder?.broadcastNow()
            reregisterMdnsService()
        }
        updateNotification()
        emitState()
    }

    private fun emitState() {
        val state = getCurrentState()
        mainHandler.post {
            onStateChanged?.invoke(state)
        }
    }

    private fun getListenerInfoList(): List<Protocol.ListenerInfo> {
        return activeClients.values
            .map { Protocol.ListenerInfo(it.clientId, it.deviceName) }
            .sortedBy { it.name.lowercase() }
    }

    // --- Power / Wi-Fi / Multicast Locks ---

    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ChildMonitor:MonitorWakeLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire WakeLock", e)
        }

        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(wifiMode, "ChildMonitor:MonitorWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = wm.createMulticastLock("ChildMonitor:MonitorMulticastLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire WifiLock/MulticastLock", e)
        }
    }

    private fun releaseLocks() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { multicastLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
        multicastLock = null
    }

    // --- Network Change Monitoring ---

    private fun registerNetworkCallback() {
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.i(TAG, "Network available, refreshing discovery")
                    mainHandler.postDelayed({
                        if (serviceRunning.get()) {
                            udpResponder?.broadcastNow()
                            reregisterMdnsService()
                            emitState()
                        }
                    }, 800)
                }

                override fun onLost(network: Network) {
                    Log.i(TAG, "Network lost")
                    emitState()
                }
            }
            networkCallback = cb
            connectivityManager.registerNetworkCallback(request, cb)
        } catch (e: Exception) {
            Log.w(TAG, "Could not register NetworkCallback", e)
        }
    }

    private fun unregisterNetworkCallback() {
        networkCallback?.let {
            try {
                connectivityManager.unregisterNetworkCallback(it)
            } catch (_: Exception) {
            }
        }
        networkCallback = null
    }

    // --- TCP Server & Discovery ---

    private fun startServerLoop() {
        acceptThread = Thread({
            while (serviceRunning.get()) {
                val sock = openServerSocket()
                if (sock == null) {
                    lastError = "Unable to bind listening port"
                    emitState()
                    try {
                        Thread.sleep(2000)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }

                serverSocket = sock
                boundPort = sock.localPort
                lastError = null
                Log.i(TAG, "Child Monitor server listening on port $boundPort")

                startUdpResponder()
                registerMdnsService(boundPort)
                updateNotification()
                emitState()

                try {
                    while (serviceRunning.get() && !sock.isClosed) {
                        val clientSocket = sock.accept()
                        if (!serviceRunning.get()) {
                            try { clientSocket.close() } catch (_: Exception) {}
                            break
                        }
                        if (activeClients.size >= MAX_CLIENTS) {
                            Log.w(TAG, "Max clients ($MAX_CLIENTS) reached; rejecting connection")
                            try { clientSocket.close() } catch (_: Exception) {}
                            continue
                        }
                        Thread({
                            handleIncomingSocket(clientSocket)
                        }, "ClientHandshake").apply {
                            isDaemon = true
                            start()
                        }
                    }
                } catch (e: SocketException) {
                    if (serviceRunning.get()) {
                        Log.w(TAG, "ServerSocket closed unexpectedly", e)
                    }
                } catch (e: Exception) {
                    if (serviceRunning.get()) {
                        Log.e(TAG, "Server accept loop error", e)
                    }
                } finally {
                    try { sock.close() } catch (_: Exception) {}
                    serverSocket = null
                }

                if (serviceRunning.get()) {
                    try {
                        Thread.sleep(1000)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }, "MonitorAcceptThread").apply {
            isDaemon = true
            start()
        }
    }

    private fun openServerSocket(): ServerSocket? {
        for (port in Protocol.DEFAULT_STREAM_PORT..(Protocol.DEFAULT_STREAM_PORT + 10)) {
            try {
                return ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
            } catch (e: BindException) {
                Log.w(TAG, "Port $port busy, trying next")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to open ServerSocket on port $port", e)
                return null
            }
        }
        return null
    }

    private fun startUdpResponder() {
        stopUdpResponder()
        val responder = UdpBeaconResponder(this) {
            UdpBeaconResponder.BeaconInfo(
                childId = prefs.deviceId,
                name = prefs.deviceName,
                port = boundPort,
                pinRequired = prefs.isPinEnabled(),
                listenersCount = activeClients.size
            )
        }
        udpResponder = responder
        responder.start()
    }

    private fun stopUdpResponder() {
        udpResponder?.stop()
        udpResponder = null
    }

    private fun reregisterMdnsService() {
        unregisterMdnsService()
        mainHandler.postDelayed({
            if (serviceRunning.get()) {
                registerMdnsService(boundPort)
            }
        }, 300)
    }

    private fun registerMdnsService(port: Int) {
        unregisterMdnsService()
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "ChildMonitor on ${prefs.deviceName}"
            serviceType = Protocol.MDNS_SERVICE_TYPE
            this.port = port
            setAttribute("v", "2")
            setAttribute("id", prefs.deviceId)
            setAttribute("name", prefs.deviceName)
            setAttribute("pin", if (prefs.isPinEnabled()) "1" else "0")
            setAttribute("n", activeClients.size.toString())
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(nsdServiceInfo: NsdServiceInfo) {
                mdnsRetryCount = 0
                Log.i(TAG, "mDNS registered as ${nsdServiceInfo.serviceName} on port $port")
                emitState()
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "mDNS registration failed: $errorCode")
                registrationListener = null
                if (serviceRunning.get() && mdnsRetryCount < 5) {
                    mdnsRetryCount++
                    val delay = 2000L * mdnsRetryCount
                    mainHandler.postDelayed({
                        if (serviceRunning.get()) {
                            registerMdnsService(boundPort)
                        }
                    }, delay)
                }
            }

            override fun onServiceUnregistered(arg0: NsdServiceInfo) {
                Log.i(TAG, "mDNS service unregistered")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS unregistration failed: $errorCode")
            }
        }
        registrationListener = listener
        try {
            nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register mDNS service", e)
            registrationListener = null
        }
    }

    private fun unregisterMdnsService() {
        registrationListener?.let { listener ->
            registrationListener = null
            try {
                nsdManager.unregisterService(listener)
            } catch (e: Exception) {
                Log.d(TAG, "unregisterService ignored: ${e.message}")
            }
        }
    }

    // --- Client Handshake & Session Management ---

    private fun handleIncomingSocket(socket: Socket) {
        val remoteIp = socket.inetAddress?.hostAddress ?: "unknown"
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS

            val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            val output = BufferedOutputStream(socket.getOutputStream())

            // 1. Send magic header + SERVER_HELLO
            Protocol.writeMagicHeader(output)
            val nonce = Protocol.generateRandomHex(32)
            val pin = prefs.childPin
            val hello = Protocol.ServerHello(
                childId = prefs.deviceId,
                childName = prefs.deviceName,
                pinRequired = pin != null,
                nonce = nonce,
                sampleRate = if (useOpusAudio) OpusConstants.SAMPLE_RATE else AudioCodecDefines.FREQUENCY,
                audioCodec = if (useOpusAudio) Protocol.AUDIO_CODEC_OPUS else Protocol.AUDIO_CODEC_ULAW,
                cameraAvailable = isCameraAllowed(),
                cameraActive = cameraStreamer.isActive(),
                cameraFacing = cameraStreamer.currentFacing,
                hevcSupported = hardwareHevcAvailable,
                lightBrightness = childLightBrightness,
                lightTemporary = childLightTemporary,
                lightColor = childLightColor,
                flashAllowed = isFlashAllowed(),
                flashLevel = cameraStreamer.getCurrentFlashLevel(),
                flashMaxLevel = cameraStreamer.getCurrentFlashMaxLevel(),
                flashTemporary = childFlashTemporary
            )
            Protocol.writeFrame(output, Protocol.FRAME_SERVER_HELLO, hello.toJsonBytes())

            // 2. Read CLIENT_AUTH
            val frame = Protocol.readFrame(input)
            if (frame == null || frame.type != Protocol.FRAME_CLIENT_AUTH) {
                Log.w(TAG, "Expected CLIENT_AUTH from $remoteIp, closing")
                socket.close()
                return
            }

            val auth = Protocol.ClientAuth.fromJsonBytes(frame.payload)
            val clientId = auth.clientId.ifBlank { "anon-$remoteIp-${System.nanoTime()}" }
            val deviceName = auth.deviceName.ifBlank { "Parent Device" }

            // 3. Verify PIN / Trusted Token
            val rateKey = "$remoteIp:$clientId"
            var issuedToken: String? = null

            if (pin != null) {
                val trusted = prefs.verifyTrustedParent(clientId, auth.authToken, deviceName)
                if (trusted != null) {
                    failedAttempts.remove(rateKey)
                    Log.i(TAG, "Trusted parent '$deviceName' ($clientId) authenticated via token")
                } else if (!auth.pinProof.isNullOrBlank()) {
                    val lockoutRemaining = checkRateLimitSeconds(rateKey)
                    if (lockoutRemaining > 0) {
                        val res = Protocol.AuthResult(
                            status = Protocol.STATUS_RATE_LIMITED,
                            retryAfterSec = lockoutRemaining
                        )
                        Protocol.writeFrame(output, Protocol.FRAME_AUTH_RESULT, res.toJsonBytes())
                        socket.close()
                        return
                    }
                    val expectedProof = Protocol.computePinProof(pin, nonce)
                    if (Protocol.constantTimeEquals(auth.pinProof, expectedProof)) {
                        failedAttempts.remove(rateKey)
                        issuedToken = Protocol.generateRandomHex(32)
                        prefs.addOrUpdateTrustedParent(clientId, deviceName, issuedToken)
                        Log.i(TAG, "Parent '$deviceName' ($clientId) paired via PIN and added to trusted devices")
                    } else {
                        val lockedFor = recordFailedPin(rateKey)
                        val res = if (lockedFor > 0) {
                            Protocol.AuthResult(Protocol.STATUS_RATE_LIMITED, retryAfterSec = lockedFor)
                        } else {
                            Protocol.AuthResult(Protocol.STATUS_INVALID_PIN)
                        }
                        Protocol.writeFrame(output, Protocol.FRAME_AUTH_RESULT, res.toJsonBytes())
                        socket.close()
                        return
                    }
                } else {
                    val res = Protocol.AuthResult(Protocol.STATUS_PIN_REQUIRED)
                    Protocol.writeFrame(output, Protocol.FRAME_AUTH_RESULT, res.toJsonBytes())
                    socket.close()
                    return
                }
            }

            // 4. Send AUTH_RESULT OK
            val okResult = Protocol.AuthResult(
                status = Protocol.STATUS_OK,
                authToken = issuedToken
            )
            Protocol.writeFrame(output, Protocol.FRAME_AUTH_RESULT, okResult.toJsonBytes())

            // 5. Promote to active streaming session
            socket.soTimeout = CLIENT_READ_TIMEOUT_MS
            val session = ClientSession(clientId, deviceName, auth.hevcSupported, socket, input, output)
            val previous = activeClients.put(clientId, session)
            previous?.close(skipCleanupBroadcast = true)

            onClientListChanged()
            ensureAudioCaptureRunning()
            session.startAndRun()
        } catch (e: Exception) {
            Log.w(TAG, "Handshake/session error for $remoteIp: ${e.message}")
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun checkRateLimitSeconds(key: String): Int {
        val entry = failedAttempts[key] ?: return 0
        val now = System.currentTimeMillis()
        if (entry.second > now) {
            return ((entry.second - now + 999) / 1000).toInt().coerceAtLeast(1)
        }
        return 0
    }

    private fun recordFailedPin(key: String): Int {
        val now = System.currentTimeMillis()
        val prev = failedAttempts[key]
        val prevCount = if (prev != null && prev.second <= now) prev.first else 0
        val nextCount = prevCount + 1
        return if (nextCount >= MAX_PIN_ATTEMPTS) {
            failedAttempts[key] = 0 to (now + PIN_LOCKOUT_MS)
            (PIN_LOCKOUT_MS / 1000).toInt()
        } else {
            failedAttempts[key] = nextCount to 0L
            0
        }
    }

    private fun onClientListChanged() {
        val listeners = getListenerInfoList()
        val updateFrame = Protocol.Frame(
            Protocol.FRAME_LISTENERS_UPDATE,
            Protocol.encodeListenersUpdate(listeners)
        )
        for (client in activeClients.values) {
            client.enqueueControl(updateFrame)
        }
        if (activeClients.isEmpty()) {
            stopAudioCapture()
        }
        udpResponder?.broadcastNow()
        updateNotification()
        emitState()
    }

    // --- Shared Audio Capture & Fan-out ---

    private fun ensureAudioCaptureRunning() {
        synchronized(audioLock) {
            if (audioRunning.get() || activeClients.isEmpty() || !serviceRunning.get()) return
            audioRunning.set(true)
            audioThread = Thread({
                runAudioCaptureLoop()
            }, "MonitorAudioCapture").apply {
                priority = Thread.MAX_PRIORITY
                isDaemon = true
                start()
            }
        }
    }

    private fun stopAudioCapture() {
        synchronized(audioLock) {
            audioRunning.set(false)
            audioThread?.interrupt()
            audioThread = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun runAudioCaptureLoop() {
        val opusEncoder = if (useOpusAudio) OpusAudioEncoder.createOrNull() else null
        val isOpus = opusEncoder != null
        val frequency = if (isOpus) OpusConstants.SAMPLE_RATE else AudioCodecDefines.FREQUENCY
        val channelConfig = AudioCodecDefines.CHANNEL_CONFIGURATION_IN
        val encoding = AudioCodecDefines.ENCODING
        val minBuf = AudioRecord.getMinBufferSize(frequency, channelConfig, encoding)
        if (minBuf <= 0) {
            Log.e(TAG, "Invalid AudioRecord minBufferSize: $minBuf")
            opusEncoder?.release()
            audioRunning.set(false)
            return
        }

        // Opus: 20 ms chunks (960 samples @ 48 kHz); G.711 fallback: 40 ms chunks (320 samples @ 8 kHz)
        val chunkSamples = if (isOpus) OpusConstants.FRAME_SAMPLES else 320
        val recordBufBytes = (minBuf * 2).coerceAtLeast(chunkSamples * 4)

        val audioRecord = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                frequency,
                channelConfig,
                encoding,
                recordBufBytes
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create AudioRecord", e)
            opusEncoder?.release()
            audioRunning.set(false)
            return
        }

        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed to initialize")
            try { audioRecord.release() } catch (_: Exception) {}
            opusEncoder?.release()
            audioRunning.set(false)
            return
        }

        val pcmBuffer = ShortArray(chunkSamples)
        val ulawBuffer = if (isOpus) ByteArray(0) else ByteArray(chunkSamples)

        try {
            audioRecord.startRecording()
            Log.i(
                TAG,
                "Audio capture started (${if (isOpus) "Opus 48kHz" else "G.711 8kHz"}, ${activeClients.size} listener(s))"
            )
            while (audioRunning.get() && serviceRunning.get() && activeClients.isNotEmpty()) {
                val read = audioRecord.read(pcmBuffer, 0, chunkSamples)
                if (read > 0) {
                    // Suppress child mic echo while a parent is speaking out of the child device's speaker
                    val isTalkbackMuted = activeChildSpeakerId != null ||
                        SystemClock.elapsedRealtime() < childSpeakMuteUntilMs
                    if (isTalkbackMuted) {
                        pcmBuffer.fill(0, 0, read)
                    }
                    if (opusEncoder != null) {
                        opusEncoder.encode(pcmBuffer, read) { opusPacket ->
                            val frame = Protocol.Frame(Protocol.FRAME_AUDIO, opusPacket)
                            for (client in activeClients.values) {
                                client.enqueueAudio(frame)
                            }
                        }
                    } else {
                        val encoded = AudioCodecDefines.CODEC.encode(pcmBuffer, read, ulawBuffer, 0)
                        if (encoded > 0) {
                            val payload = ulawBuffer.copyOf(encoded)
                            val frame = Protocol.Frame(Protocol.FRAME_AUDIO, payload)
                            for (client in activeClients.values) {
                                client.enqueueAudio(frame)
                            }
                        }
                    }
                } else if (read < 0) {
                    Log.e(TAG, "AudioRecord.read returned error: $read")
                    break
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Audio capture loop error", e)
        } finally {
            try { opusEncoder?.release() } catch (_: Exception) {}
            try { audioRecord.stop() } catch (_: Exception) {}
            try { audioRecord.release() } catch (_: Exception) {}
            audioRunning.set(false)
            Log.i(TAG, "Audio capture stopped and released")
        }
    }

    // --- Inner ClientSession ---

    private inner class ClientSession(
        val clientId: String,
        val deviceName: String,
        val supportsHevc: Boolean,
        private val socket: Socket,
        private val input: DataInputStream,
        private val output: BufferedOutputStream
    ) {
        private val closed = AtomicBoolean(false)
        private val queue = ArrayBlockingQueue<Protocol.Frame>(AUDIO_QUEUE_CAPACITY)
        private val videoQueue = ArrayBlockingQueue<Protocol.Frame>(36)
        private val videoLock = Any()
        private var writerThread: Thread? = null

        fun enqueueAudio(frame: Protocol.Frame) {
            if (closed.get()) return
            if (!queue.offer(frame)) {
                // Slow client: drop oldest queued frame to keep latency low without blocking other parents
                queue.poll()
                queue.offer(frame)
            }
        }

        fun enqueueControl(frame: Protocol.Frame) {
            if (closed.get()) return
            while (!queue.offer(frame)) {
                if (queue.poll() == null) break
            }
        }

        fun enqueueH264Video(frame: Protocol.Frame, isConfig: Boolean, isKeyFrame: Boolean) {
            if (closed.get()) return
            var dropped = false
            synchronized(videoLock) {
                if (isConfig) {
                    while (!videoQueue.offer(frame)) {
                        if (videoQueue.poll() == null) break
                    }
                } else if (isKeyFrame) {
                    if (videoQueue.size >= 12) {
                        // Drop stale non-config frames so fresh IDR keyframe renders immediately
                        val configs = ArrayList<Protocol.Frame>()
                        var item = videoQueue.poll()
                        while (item != null) {
                            if (Protocol.isH264ConfigFrame(item.payload)) {
                                configs.add(item)
                            } else {
                                dropped = true
                            }
                            item = videoQueue.poll()
                        }
                        for (c in configs) videoQueue.offer(c)
                    }
                    if (!videoQueue.offer(frame)) {
                        videoQueue.poll()
                        videoQueue.offer(frame)
                        dropped = true
                    }
                } else {
                    if (!videoQueue.offer(frame)) {
                        dropped = true
                    }
                }
            }
            if (dropped) {
                cameraStreamer.reportNetworkHealth(sendDurationMs = 350L, droppedFrame = true)
            }
            if (queue.isEmpty()) {
                queue.offer(VIDEO_WAKE_SENTINEL)
            }
        }

        private fun writeVideoFrameTimed(vFrame: Protocol.Frame) {
            val t0 = SystemClock.elapsedRealtime()
            Protocol.writeFrame(output, vFrame.type, vFrame.payload)
            val elapsed = SystemClock.elapsedRealtime() - t0
            cameraStreamer.reportNetworkHealth(sendDurationMs = elapsed, droppedFrame = false)
        }

        fun startAndRun() {
            val wt = Thread({
                try {
                    while (!closed.get() && serviceRunning.get()) {
                        val frame = queue.poll(PING_INTERVAL_MS, TimeUnit.MILLISECONDS)
                        if (frame != null) {
                            if (frame !== VIDEO_WAKE_SENTINEL) {
                                Protocol.writeFrame(output, frame.type, frame.payload)
                            }
                            // Drain up to 2 H.264 frames whenever no higher-priority audio/control frames wait
                            var drained = 0
                            while (queue.isEmpty() && drained < 2) {
                                val vFrame = videoQueue.poll() ?: break
                                writeVideoFrameTimed(vFrame)
                                drained++
                            }
                        } else {
                            val vFrame = videoQueue.poll()
                            if (vFrame != null) {
                                writeVideoFrameTimed(vFrame)
                            } else {
                                Protocol.writeFrame(output, Protocol.FRAME_PING, Protocol.EMPTY_PAYLOAD)
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (!closed.get()) {
                        Log.i(TAG, "Client '$deviceName' write failed: ${e.message}")
                    }
                    close()
                }
            }, "ClientWriter-$deviceName")
            wt.isDaemon = true
            writerThread = wt
            wt.start()

            // Current thread becomes reader thread to process PING/PONG, intercom relay, video/light/speak control
            try {
                while (!closed.get() && serviceRunning.get()) {
                    val incoming = Protocol.readFrame(input) ?: break
                    when (incoming.type) {
                        Protocol.FRAME_PING -> {
                            enqueueControl(Protocol.Frame(Protocol.FRAME_PONG, Protocol.EMPTY_PAYLOAD))
                        }

                        Protocol.FRAME_INTERCOM_AUDIO -> {
                            relayIntercomAudio(clientId, incoming.payload)
                        }

                        Protocol.FRAME_INTERCOM_STATE -> {
                            relayIntercomState(clientId, deviceName, incoming.payload)
                        }

                        Protocol.FRAME_CALL_SIGNAL -> {
                            relayCallSignal(clientId, deviceName, incoming.payload)
                        }

                        Protocol.FRAME_VIDEO_CONTROL -> {
                            handleVideoControl(clientId, incoming.payload)
                        }

                        Protocol.FRAME_CHILD_LIGHT_CONTROL -> {
                            handleChildLightControl(incoming.payload)
                        }

                        Protocol.FRAME_CHILD_FLASH_CONTROL -> {
                            handleChildFlashControl(incoming.payload)
                        }

                        Protocol.FRAME_CHILD_SPEAK_STATE -> {
                            handleChildSpeakState(clientId, deviceName, incoming.payload)
                        }

                        Protocol.FRAME_CHILD_SPEAK_AUDIO -> {
                            handleChildSpeakAudio(clientId, incoming.payload)
                        }
                    }
                }
            } catch (_: SocketTimeoutException) {
                Log.i(TAG, "Client '$deviceName' timed out (no keepalive)")
            } catch (e: IOException) {
                if (!closed.get()) {
                    Log.i(TAG, "Client '$deviceName' disconnected: ${e.message}")
                }
            } finally {
                close()
            }
        }

        fun close(skipCleanupBroadcast: Boolean = false) {
            if (!closed.compareAndSet(false, true)) return
            writerThread?.interrupt()
            try { socket.close() } catch (_: Exception) {}
            if (activeChildSpeakerId == clientId) {
                stopChildSpeaker(broadcastStop = true)
            }
            videoWatchers.remove(clientId)
            if (videoWatchers.isEmpty()) {
                cameraStreamer.stop()
            }
            val removed = activeClients.remove(clientId, this)
            if (removed && !skipCleanupBroadcast) {
                Log.i(TAG, "Client '$deviceName' removed (${activeClients.size} remaining)")
                onClientListChanged()
            }
        }
    }

    // --- Remote Camera Control ---

    private fun shouldUseHevcForWatchers(): Boolean {
        if (!hardwareHevcAvailable || videoWatchers.isEmpty()) return false
        return videoWatchers.keys.all { activeClients[it]?.supportsHevc == true }
    }

    private fun handleVideoControl(clientId: String, payload: ByteArray) {
        try {
            val ctrl = Protocol.decodeVideoControl(payload)
            if (ctrl.enabled) {
                if (!isCameraAllowed()) {
                    val status = cameraStreamer.getCurrentStatus(getString(R.string.cameraNotEnabledOnChild))
                    val errState = toVideoStateMsg(status, available = false)
                    activeClients[clientId]?.enqueueControl(
                        Protocol.Frame(Protocol.FRAME_VIDEO_STATE, Protocol.encodeVideoState(errState))
                    )
                    return
                }
                val wasAlreadyRunning = cameraStreamer.isActive()
                videoWatchers[clientId] = true
                val preferHevc = shouldUseHevcForWatchers()
                cameraStreamer.startOrUpdate(ctrl.facing, ctrl.quality, ctrl.exposure, preferHevc)
                if (wasAlreadyRunning) {
                    cameraStreamer.getLatestConfigPayload()?.let { cfg ->
                        activeClients[clientId]?.enqueueH264Video(
                            Protocol.Frame(Protocol.FRAME_VIDEO_H264, cfg),
                            isConfig = true,
                            isKeyFrame = false
                        )
                    }
                    cameraStreamer.requestSyncFrame()
                }
                broadcastVideoState(cameraStreamer.getCurrentStatus())
                emitState()
            } else {
                videoWatchers.remove(clientId)
                if (videoWatchers.isEmpty()) {
                    cameraStreamer.stop()
                }
                broadcastVideoState(cameraStreamer.getCurrentStatus())
                emitState()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to handle video control", e)
        }
    }

    private fun toVideoStateMsg(
        cam: ChildCameraStreamer.CameraStatus,
        available: Boolean = isCameraAllowed()
    ): Protocol.VideoStateMsg {
        return Protocol.VideoStateMsg(
            available = available,
            active = cam.active && available,
            facing = cam.facing,
            quality = cam.requestedQuality,
            activeResolution = cam.activeResolution,
            videoCodec = cam.videoCodec,
            availableQualities = cam.availableQualities,
            exposureMin = cam.exposureMin,
            exposureMax = cam.exposureMax,
            exposureCurrent = cam.exposureCurrent,
            error = cam.error
        )
    }

    private fun broadcastVideoState(cam: ChildCameraStreamer.CameraStatus) {
        val stateMsg = toVideoStateMsg(cam)
        val frame = Protocol.Frame(Protocol.FRAME_VIDEO_STATE, Protocol.encodeVideoState(stateMsg))
        for (client in activeClients.values) {
            client.enqueueControl(frame)
        }
    }

    // --- Remote Child Screen Brightness / Night-Light ---

    private fun handleChildLightControl(payload: ByteArray) {
        try {
            val msg = Protocol.decodeChildLightControl(payload)
            applyChildLight(msg.brightness, msg.temporary, msg.durationSec, msg.color)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to handle child light control", e)
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun applyChildLight(brightness: Int, temporary: Boolean, durationSec: Int, color: String) {
        mainHandler.removeCallbacks(lightAutoOffRunnable)
        val clamped = brightness.coerceIn(0, 100)
        childLightBrightness = clamped
        childLightTemporary = temporary
        childLightColor = if (clamped == 0) {
            Protocol.LIGHT_COLOR_RED
        } else if (color == Protocol.LIGHT_COLOR_WHITE) {
            Protocol.LIGHT_COLOR_WHITE
        } else {
            Protocol.LIGHT_COLOR_RED
        }

        if (clamped > 0) {
            acquireScreenWakeLock(if (temporary) (durationSec * 1000L + 2000L) else 0L)
            if (temporary) {
                mainHandler.postDelayed(lightAutoOffRunnable, durationSec * 1000L)
            }
            // Bring MonitorActivity to the foreground if screen was off so the soft night-light illuminates the room
            try {
                val wakeIntent = Intent(this, MonitorActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                    )
                }
                startActivity(wakeIntent)
            } catch (e: Exception) {
                Log.d(TAG, "MonitorActivity wakeup skipped: ${e.message}")
            }
        } else {
            releaseScreenWakeLock()
        }

        val stateFrame = Protocol.Frame(
            Protocol.FRAME_CHILD_LIGHT_STATE,
            Protocol.encodeChildLightState(childLightBrightness, childLightTemporary, childLightColor)
        )
        for (client in activeClients.values) {
            client.enqueueControl(stateFrame)
        }
        emitState()
    }

    // --- Opt-In Remote Child Rear Flashlight ---

    private fun handleChildFlashControl(payload: ByteArray) {
        try {
            val msg = Protocol.decodeChildFlashControl(payload)
            if (!isFlashAllowed()) {
                broadcastFlashState()
                return
            }
            applyChildFlash(msg.level, msg.temporary, msg.durationSec)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to handle child flash control", e)
        }
    }

    private fun applyChildFlash(level: Int, temporary: Boolean, durationSec: Int) {
        mainHandler.removeCallbacks(flashAutoOffRunnable)
        mainHandler.removeCallbacks(flashTestOffRunnable)
        childFlashTemporary = temporary

        val applied = if (level > 0 && isFlashAllowed()) {
            cameraStreamer.setRearFlashLevel(level)
        } else {
            cameraStreamer.turnOffRearFlash()
            0
        }

        if (applied > 0 && temporary) {
            mainHandler.postDelayed(flashAutoOffRunnable, durationSec * 1000L)
        }

        broadcastFlashState()
        emitState()
    }

    private fun broadcastFlashState() {
        val stateFrame = Protocol.Frame(
            Protocol.FRAME_CHILD_FLASH_STATE,
            Protocol.encodeChildFlashState(
                allowed = isFlashAllowed(),
                level = cameraStreamer.getCurrentFlashLevel(),
                maxLevel = cameraStreamer.getCurrentFlashMaxLevel(),
                temporary = childFlashTemporary
            )
        )
        for (client in activeClients.values) {
            client.enqueueControl(stateFrame)
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireScreenWakeLock(timeoutMs: Long) {
        releaseScreenWakeLock()
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val lock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "ChildMonitor:NightLightWakeLock"
            ).apply {
                setReferenceCounted(false)
                if (timeoutMs > 0L) acquire(timeoutMs) else acquire()
            }
            screenWakeLock = lock
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire night-light screen WakeLock: ${e.message}")
        }
    }

    private fun releaseScreenWakeLock() {
        try {
            screenWakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        screenWakeLock = null
    }

    // --- Talk-to-Baby Speaker Playback (with anti-feedback mute + relay to other listening parents) ---

    private fun handleChildSpeakState(senderId: String, senderName: String, payload: ByteArray) {
        try {
            val active = Protocol.decodeChildSpeakState(payload)
            if (active) {
                startChildSpeaker(senderId, senderName)
            } else if (activeChildSpeakerId == senderId) {
                stopChildSpeaker(broadcastStop = true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse child speak state", e)
        }
    }

    private fun startChildSpeaker(senderId: String, senderName: String) {
        synchronized(speakerLock) {
            if (activeChildSpeakerId != null && activeChildSpeakerId != senderId) {
                return // Another parent is already speaking to the baby room
            }
            activeChildSpeakerId = senderId
            activeChildSpeakerName = senderName
            if (childSpeakerTrack == null) {
                val sampleRate = AudioCodecDefines.FREQUENCY
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioCodecDefines.CHANNEL_CONFIGURATION_OUT,
                    AudioCodecDefines.ENCODING
                ).coerceAtLeast(1024)
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val format = AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioCodecDefines.CHANNEL_CONFIGURATION_OUT)
                    .setEncoding(AudioCodecDefines.ENCODING)
                    .build()
                childSpeakerTrack = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes((minBuf * 2).coerceAtLeast(2048))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build().apply {
                        play()
                    }
            }
        }
        // Notify other listening parents so they hear & see who is soothing the baby
        val stateFrame = Protocol.Frame(
            Protocol.FRAME_INTERCOM_STATE,
            Protocol.encodeRelayedIntercomState(
                senderId,
                senderName,
                active = true,
                mode = Protocol.INTERCOM_MODE_CHILD_SPEAK
            )
        )
        for ((id, client) in activeClients) {
            if (id != senderId) client.enqueueControl(stateFrame)
        }
    }

    private fun handleChildSpeakAudio(senderId: String, ulawBytes: ByteArray) {
        if (ulawBytes.isEmpty()) return
        synchronized(speakerLock) {
            if (activeChildSpeakerId != senderId) return
            val track = childSpeakerTrack ?: return
            if (childSpeakDecodeBuf.size < ulawBytes.size) {
                childSpeakDecodeBuf = ShortArray(ulawBytes.size)
            }
            val decoded = AudioCodecDefines.CODEC.decode(childSpeakDecodeBuf, ulawBytes, ulawBytes.size, 0)
            if (decoded > 0) {
                track.write(childSpeakDecodeBuf, 0, decoded)
            }
        }
        // Route the soothing voice to other listening parents too so they hear it cleanly instead of muted silence
        val relayed = Protocol.Frame(
            Protocol.FRAME_INTERCOM_AUDIO,
            Protocol.encodeIntercomAudio(senderId, ulawBytes)
        )
        for ((id, client) in activeClients) {
            if (id != senderId) client.enqueueAudio(relayed)
        }
    }

    private fun stopChildSpeaker(broadcastStop: Boolean) {
        val prevId: String?
        val prevName: String
        synchronized(speakerLock) {
            prevId = activeChildSpeakerId
            prevName = activeChildSpeakerName
            activeChildSpeakerId = null
            activeChildSpeakerName = ""
            childSpeakMuteUntilMs = SystemClock.elapsedRealtime() + 240L
            try { childSpeakerTrack?.stop() } catch (_: Exception) {}
            try { childSpeakerTrack?.release() } catch (_: Exception) {}
            childSpeakerTrack = null
        }
        if (broadcastStop && prevId != null) {
            val stateFrame = Protocol.Frame(
                Protocol.FRAME_INTERCOM_STATE,
                Protocol.encodeRelayedIntercomState(
                    prevId,
                    prevName,
                    active = false,
                    mode = Protocol.INTERCOM_MODE_CHILD_SPEAK
                )
            )
            for ((id, client) in activeClients) {
                if (id != prevId) client.enqueueControl(stateFrame)
            }
        }
    }

    // --- Parent-to-Parent Relay (NEVER plays audio on the child device!) ---

    private fun relayIntercomAudio(senderId: String, payload: ByteArray) {
        val decoded = Protocol.decodeIntercomAudio(payload) ?: return
        val (targetId, audioBytes) = decoded
        if (audioBytes.isEmpty()) return
        val relayed = Protocol.Frame(
            Protocol.FRAME_INTERCOM_AUDIO,
            Protocol.encodeIntercomAudio(senderId, audioBytes)
        )
        if (targetId == Protocol.TARGET_ALL_PARENTS) {
            for ((id, client) in activeClients) {
                if (id != senderId) client.enqueueAudio(relayed)
            }
        } else if (targetId != senderId) {
            activeClients[targetId]?.enqueueAudio(relayed)
        }
    }

    private fun relayIntercomState(senderId: String, senderName: String, payload: ByteArray) {
        try {
            val msg = Protocol.decodeClientIntercomState(payload)
            val relayed = Protocol.Frame(
                Protocol.FRAME_INTERCOM_STATE,
                Protocol.encodeRelayedIntercomState(senderId, senderName, msg.active, msg.mode)
            )
            if (msg.peerId == Protocol.TARGET_ALL_PARENTS) {
                for ((id, client) in activeClients) {
                    if (id != senderId) client.enqueueControl(relayed)
                }
            } else if (msg.peerId != senderId) {
                activeClients[msg.peerId]?.enqueueControl(relayed)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to relay intercom state", e)
        }
    }

    private fun relayCallSignal(senderId: String, senderName: String, payload: ByteArray) {
        try {
            val sig = Protocol.decodeClientCallSignal(payload)
            if (sig.peerId.isBlank() || sig.peerId == senderId) return
            val relayed = Protocol.Frame(
                Protocol.FRAME_CALL_SIGNAL,
                Protocol.encodeRelayedCallSignal(senderId, senderName, sig.action)
            )
            activeClients[sig.peerId]?.enqueueControl(relayed)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to relay call signal", e)
        }
    }

    // --- Notifications ---

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.childDevice),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MonitorActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val contentIntent = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        val stopIntent = Intent(this, MonitorService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(this, 1, stopIntent, piFlags)

        val listeners = getListenerInfoList()
        val contentText = if (listeners.isEmpty()) {
            getString(R.string.childNotificationWaiting, boundPort)
        } else {
            getString(R.string.childNotificationStreaming, listeners.joinToString(", ") { it.name })
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.listening_notification)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentTitle(getString(R.string.childDevice))
            .setContentText(contentText)
            .setContentIntent(contentIntent)
            .addAction(0, getString(R.string.stop), stopPendingIntent)
            .build()
    }

    private fun updateNotification() {
        if (!serviceRunning.get()) return
        try {
            notificationManager.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Exception) {
        }
    }

    inner class MonitorBinder : Binder() {
        val service: MonitorService
            get() = this@MonitorService
    }

    companion object {
        const val TAG = "MonitorService"
        const val CHANNEL_ID = "MonitorServiceChannel"
        const val NOTIFICATION_ID = 1338
        const val ACTION_STOP = "de.rochefort.childmonitor.action.STOP_MONITOR"

        private const val MAX_CLIENTS = 8
        private const val AUDIO_QUEUE_CAPACITY = 64
        private const val HANDSHAKE_TIMEOUT_MS = 10_000
        private const val CLIENT_READ_TIMEOUT_MS = 12_000
        private const val PING_INTERVAL_MS = 3_000L
        private const val MAX_PIN_ATTEMPTS = 5
        private const val PIN_LOCKOUT_MS = 30_000L
        private val VIDEO_WAKE_SENTINEL = Protocol.Frame(0x7F, Protocol.EMPTY_PAYLOAD)
    }
}
