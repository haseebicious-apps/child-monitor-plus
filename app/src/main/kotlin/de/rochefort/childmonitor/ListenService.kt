/*
 * This file is part of Child Monitor (v2.1 fork).
 * Modified 2026: Added framed protocol, 4-digit PIN auth + remembered device token,
 * multi-listener presence, automatic reconnect, AND parent-to-parent Walkie-Talkie (PTT)
 * + full-duplex Call audio mixed cleanly alongside the baby stream.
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
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ListenService : Service() {

    enum class Status {
        CONNECTING,
        AUTHENTICATING,
        PIN_REQUIRED,
        LISTENING,
        RECONNECTING,
        DISCONNECTED
    }

    enum class CallStatus {
        NONE,
        OUTGOING_RINGING,
        INCOMING_RINGING,
        ACTIVE
    }

    data class CallState(
        val status: CallStatus = CallStatus.NONE,
        val peerId: String = "",
        val peerName: String = "",
        val isMicMuted: Boolean = false
    )

    data class IncomingSpeaker(
        val id: String,
        val name: String,
        val mode: String = Protocol.INTERCOM_MODE_PTT
    )

    data class ListenState(
        val status: Status,
        val childId: String,
        val childName: String,
        val address: String,
        val port: Int,
        val allListeners: List<Protocol.ListenerInfo>,
        val otherListeners: List<Protocol.ListenerInfo>,
        val isMuted: Boolean,
        val reconnectAttempt: Int = 0,
        val pinError: String? = null,
        val retryAfterSec: Int = 0,
        val disconnectReason: String? = null,
        val pttTargetId: String? = null,
        val incomingSpeakers: Map<String, IncomingSpeaker> = emptyMap(),
        val callState: CallState = CallState(),
        val isAlarmActive: Boolean = false,
        val cameraAvailable: Boolean = false,
        val videoEnabled: Boolean = false,
        val cameraFacing: String = Protocol.CAMERA_BACK,
        val videoQuality: String = Protocol.QUALITY_AUTO,
        val activeVideoResolution: String = "",
        val videoCodec: String = Protocol.VIDEO_CODEC_AVC,
        val audioCodec: String = Protocol.AUDIO_CODEC_ULAW,
        val availableVideoQualities: List<Protocol.QualityOption> = emptyList(),
        val exposureMin: Int = 0,
        val exposureMax: Int = 0,
        val exposureCurrent: Int = 0,
        val childLightBrightness: Int = 0,
        val childLightTemporary: Boolean = true,
        val childLightColor: String = Protocol.LIGHT_COLOR_RED,
        val flashAllowed: Boolean = false,
        val flashLevel: Int = 0,
        val flashMaxLevel: Int = 1,
        val flashTemporary: Boolean = true,
        val isSpeakingToChild: Boolean = false,
        val isRecording: Boolean = false,
        val recordingHasVideo: Boolean = false,
        val recordingElapsedSec: Long = 0L,
        val recordingClipsSaved: Int = 0,
        val freeStorageBytes: Long = 0L,
        val autoBoostEnabled: Boolean = true,
        val autoBoostSensitivity: String = SoundSpikeDetector.Sensitivity.HIGH.id,
        val autoBoostTargetPercent: Int = 85,
        val autoBoostAutoRestore: Boolean = false,
        val isVolumeBoosted: Boolean = false,
        val boostedVolumePercent: Int = 0,
        val soundDetectedWhileMuted: Boolean = false
    )

    private val binder: IBinder = ListenBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    val volumeHistory = VolumeHistory(240)

    private lateinit var prefs: DevicePrefs
    private lateinit var notificationManager: NotificationManager
    private lateinit var connectivityManager: ConnectivityManager
    private lateinit var audioManager: AudioManager

    // Adaptive cry/sound spike detector & smart volume boost
    private val soundDetector = SoundSpikeDetector()
    @Volatile
    private var autoBoostEnabled: Boolean = true
    @Volatile
    private var autoBoostSensitivity: SoundSpikeDetector.Sensitivity = SoundSpikeDetector.Sensitivity.HIGH
    @Volatile
    private var autoBoostTargetPercent: Int = 85
    @Volatile
    private var autoBoostAutoRestore: Boolean = false
    @Volatile
    private var savedPreBoostVolume: Int? = null
    @Volatile
    private var lastObservedMediaVolume: Int = -1
    @Volatile
    private var lastLoudSoundMs: Long = 0L
    @Volatile
    private var manualSnoozeUntilMs: Long = 0L

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val sessionGen = AtomicInteger(0)
    private val muted = AtomicBoolean(false)
    @Volatile
    private var activeSocket: Socket? = null
    @Volatile
    private var activeOutboundQueue: ArrayBlockingQueue<Protocol.Frame>? = null
    @Volatile
    private var activeBabyTrack: AudioTrack? = null

    private var listenThread: Thread? = null
    private val reconnectWakeLockObj = Object()

    // Intercom microphone capture state
    private val micLock = Any()
    private val micRunning = AtomicBoolean(false)
    private var micThread: Thread? = null
    @Volatile
    private var micTargetId: String? = null

    // Disconnect safety alarm (loud repeating BEEP-BEEP-BEEP)
    private val alarmRunning = AtomicBoolean(false)
    @Volatile
    private var alarmSilencedForOutage = false
    private var alarmThread: Thread? = null

    // Remote camera video preference & hardware H.264 decoder + parent recorder
    private val wantVideo = AtomicBoolean(false)
    @Volatile
    private var desiredCameraFacing: String = Protocol.CAMERA_BACK
    @Volatile
    private var desiredVideoQuality: String = Protocol.QUALITY_AUTO
    @Volatile
    private var desiredExposure: Int? = null
    @Volatile
    private var lastAudioReceivedMs: Long = 0L
    @Volatile
    private var currentSampleRate: Int = AudioCodecDefines.FREQUENCY
    @Volatile
    private var latestH264Config: Protocol.H264Packet? = null

    private val h264Decoder = H264VideoDecoder { width, height, rot, isFront ->
        mainHandler.post {
            onVideoFrameRendered?.invoke(width, height, rot, isFront)
        }
    }
    private lateinit var sessionRecorder: SessionRecorder

    @Volatile
    private var currentState = ListenState(
        status = Status.DISCONNECTED,
        childId = "",
        childName = "",
        address = "",
        port = Protocol.DEFAULT_STREAM_PORT,
        allListeners = emptyList(),
        otherListeners = emptyList(),
        isMuted = false
    )

    private var lastUiUpdateMs = 0L

    var onStateChanged: ((ListenState) -> Unit)? = null
        set(value) {
            field = value
            if (value != null) {
                val snap = currentState
                mainHandler.post { value.invoke(snap) }
            }
        }

    var onVolumeUpdate: (() -> Unit)? = null
    var onEventMessage: ((String) -> Unit)? = null
    var onVideoFrameRendered: ((width: Int, height: Int, rotationDegrees: Int, isFront: Boolean) -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        prefs = DevicePrefs(this)
        desiredVideoQuality = prefs.preferredVideoQuality
        autoBoostEnabled = prefs.autoBoostEnabled
        autoBoostSensitivity = SoundSpikeDetector.Sensitivity.fromId(prefs.autoBoostSensitivity)
        autoBoostTargetPercent = prefs.autoBoostTargetPercent
        autoBoostAutoRestore = prefs.autoBoostAutoRestore
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        sessionRecorder = SessionRecorder(
            context = this,
            onStatusChanged = { rec ->
                updateState(
                    currentState.copy(
                        isRecording = rec.isRecording,
                        recordingHasVideo = rec.hasVideo,
                        recordingElapsedSec = rec.elapsedSec,
                        recordingClipsSaved = rec.clipsSaved,
                        freeStorageBytes = rec.freeStorageBytes
                    )
                )
            },
            onLowStorageStop = {
                emitEventMessage(getString(R.string.recordingStoppedLowSpace))
            }
        )
        createNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Log.i(TAG, "Stop action received from notification")
            stopSelf()
            return START_NOT_STICKY
        }

        val address = intent?.getStringExtra(EXTRA_ADDRESS)
        val port = intent?.getIntExtra(EXTRA_PORT, Protocol.DEFAULT_STREAM_PORT) ?: Protocol.DEFAULT_STREAM_PORT
        val name = intent?.getStringExtra(EXTRA_NAME) ?: address.orEmpty()
        val childId = intent?.getStringExtra(EXTRA_CHILD_ID).orEmpty()

        startOrUpdateForeground(includeMic = false)

        if (!address.isNullOrBlank()) {
            val s = currentState
            val sameTarget = s.address == address && s.port == port &&
                (s.status == Status.CONNECTING || s.status == Status.AUTHENTICATING || s.status == Status.LISTENING)
            if (!sameTarget) {
                startConnection(address, port, name, childId, pinAttempt = null)
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        Log.i(TAG, "ListenService stopping")
        stopCurrentSession()
        h264Decoder.release()
        unregisterNetworkCallback()
        releaseLocks()
        mainHandler.removeCallbacksAndMessages(null)
        notificationManager.cancel(CALL_ALERT_NOTIFICATION_ID)
        notificationManager.cancel(NOTIFICATION_ID)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    fun getCurrentState(): ListenState = currentState

    fun submitPin(pin: String) {
        val s = currentState
        if (s.address.isBlank()) return
        startConnection(s.address, s.port, s.childName, s.childId, pinAttempt = pin)
    }

    fun reconnectNow() {
        val s = currentState
        if (s.address.isBlank()) return
        startConnection(s.address, s.port, s.childName, s.childId, pinAttempt = null)
    }

    fun toggleMute(): Boolean {
        val nowMuted = !muted.get()
        muted.set(nowMuted)
        updateState(
            currentState.copy(
                isMuted = nowMuted,
                soundDetectedWhileMuted = if (!nowMuted) false else currentState.soundDetectedWhileMuted
            )
        )
        return nowMuted
    }

    // --- Smart Auto-Volume Boost Controls ---

    fun setAutoBoostEnabled(enabled: Boolean) {
        autoBoostEnabled = enabled
        prefs.autoBoostEnabled = enabled
        if (!enabled) {
            savedPreBoostVolume = null
            updateState(
                currentState.copy(
                    autoBoostEnabled = false,
                    isVolumeBoosted = false,
                    soundDetectedWhileMuted = false
                )
            )
        } else {
            soundDetector.reset()
            manualSnoozeUntilMs = 0L
            updateState(currentState.copy(autoBoostEnabled = true))
        }
    }

    fun setAutoBoostSensitivity(sensitivityId: String) {
        val sens = SoundSpikeDetector.Sensitivity.fromId(sensitivityId)
        autoBoostSensitivity = sens
        prefs.autoBoostSensitivity = sens.id
        updateState(currentState.copy(autoBoostSensitivity = sens.id))
    }

    fun setAutoBoostTargetPercent(percent: Int) {
        val clamped = percent.coerceIn(50, 100)
        autoBoostTargetPercent = clamped
        prefs.autoBoostTargetPercent = clamped
        updateState(currentState.copy(autoBoostTargetPercent = clamped))
    }

    fun setAutoBoostAutoRestore(enabled: Boolean) {
        autoBoostAutoRestore = enabled
        prefs.autoBoostAutoRestore = enabled
        updateState(currentState.copy(autoBoostAutoRestore = enabled))
    }

    fun restorePreBoostVolume() {
        val prevVol = savedPreBoostVolume
        savedPreBoostVolume = null
        if (prevVol != null) {
            try {
                audioManager.setStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    prevVol.coerceAtLeast(0),
                    AudioManager.FLAG_SHOW_UI
                )
                lastObservedMediaVolume = prevVol
            } catch (e: Exception) {
                Log.w(TAG, "Could not restore media volume: ${e.message}")
            }
        }
        manualSnoozeUntilMs = SystemClock.elapsedRealtime() + MANUAL_RESTORE_SNOOZE_MS
        updateState(
            currentState.copy(
                isVolumeBoosted = false,
                soundDetectedWhileMuted = false
            )
        )
    }

    fun dismissSoundBoostBanner() {
        savedPreBoostVolume = null
        updateState(
            currentState.copy(
                isVolumeBoosted = false,
                soundDetectedWhileMuted = false
            )
        )
    }

    private fun isHeadsetOutputActive(): Boolean {
        return try {
            val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            devices.any { d ->
                d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    d.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    d.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && d.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun processBabySoundForAutoBoost(pcm: ShortArray, sampleCount: Int, sampleRate: Int) {
        if (!autoBoostEnabled) return
        if (currentState.isSpeakingToChild) return

        val now = SystemClock.elapsedRealtime()
        val result = soundDetector.processChunk(pcm, sampleCount, sampleRate, autoBoostSensitivity)

        val maxVol = try {
            audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        } catch (_: Exception) {
            0
        }
        val curVol = try {
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        } catch (_: Exception) {
            -1
        }

        // Respect manual volume-down by the parent: never fight their thumb!
        if (curVol >= 0) {
            if (lastObservedMediaVolume >= 0 && curVol < lastObservedMediaVolume) {
                manualSnoozeUntilMs = now + MANUAL_LOWER_SNOOZE_MS
                savedPreBoostVolume = null
                if (currentState.isVolumeBoosted) {
                    updateState(currentState.copy(isVolumeBoosted = false))
                }
            }
            lastObservedMediaVolume = curVol
        }

        if (result.isCurrentlyLoud) {
            lastLoudSoundMs = now
        }

        if (result.triggered) {
            if (muted.get()) {
                if (!currentState.soundDetectedWhileMuted) {
                    updateState(currentState.copy(soundDetectedWhileMuted = true))
                }
            } else if (now >= manualSnoozeUntilMs && maxVol > 0 && curVol >= 0) {
                // Ear-safety cap when headphones/Bluetooth earbuds are connected
                val effectivePercent = if (isHeadsetOutputActive()) {
                    minOf(autoBoostTargetPercent, HEADSET_SAFE_MAX_PERCENT)
                } else {
                    autoBoostTargetPercent
                }
                val targetVol = kotlin.math.ceil(maxVol * effectivePercent / 100.0)
                    .toInt()
                    .coerceIn(1, maxVol)
                if (curVol < targetVol) {
                    if (savedPreBoostVolume == null) {
                        savedPreBoostVolume = curVol
                    }
                    try {
                        audioManager.setStreamVolume(
                            AudioManager.STREAM_MUSIC,
                            targetVol,
                            AudioManager.FLAG_SHOW_UI
                        )
                        lastObservedMediaVolume = targetVol
                        Log.i(
                            TAG,
                            "Sound spike detected (%.1f dB vs floor %.1f dB): boosted media volume %d -> %d (%d%%)"
                                .format(result.currentDb, result.noiseFloorDb, curVol, targetVol, effectivePercent)
                        )
                        updateState(
                            currentState.copy(
                                isVolumeBoosted = true,
                                boostedVolumePercent = effectivePercent,
                                soundDetectedWhileMuted = false
                            )
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to auto-boost media volume: ${e.message}")
                    }
                }
            }
        } else {
            // Clear muted-sound indicator after brief quiet
            if (currentState.soundDetectedWhileMuted && lastLoudSoundMs > 0L && now - lastLoudSoundMs >= 8_000L) {
                updateState(currentState.copy(soundDetectedWhileMuted = false))
            }
            // Optional auto-restore back to pre-boost quiet volume after 30s of silence
            if (autoBoostAutoRestore &&
                currentState.isVolumeBoosted &&
                savedPreBoostVolume != null &&
                lastLoudSoundMs > 0L &&
                now - lastLoudSoundMs >= AUTO_RESTORE_QUIET_MS
            ) {
                val prev = savedPreBoostVolume!!
                savedPreBoostVolume = null
                try {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, prev, 0)
                    lastObservedMediaVolume = prev
                } catch (_: Exception) {
                }
                updateState(currentState.copy(isVolumeBoosted = false))
            }
        }
    }

    fun silenceAlarm() {
        alarmSilencedForOutage = true
        stopDisconnectAlarm()
    }

    fun attachVideoSurface(surface: Surface?) {
        h264Decoder.attachSurface(surface)
        if (surface != null) {
            latestH264Config?.let { cfg ->
                h264Decoder.feedPacket(cfg)
            }
            // Request an immediate keyframe when a fresh Surface attaches (e.g. after rotating portrait <-> landscape)
            if (wantVideo.get() && currentState.status == Status.LISTENING) {
                enqueueControlOutbound(
                    Protocol.Frame(
                        Protocol.FRAME_VIDEO_CONTROL,
                        Protocol.encodeVideoControl(true, desiredCameraFacing, desiredVideoQuality, desiredExposure)
                    )
                )
            }
        }
    }

    fun startRecording(): Boolean {
        val s = currentState
        if (s.status != Status.LISTENING) return false
        val started = sessionRecorder.start(
            childName = s.childName,
            audioSampleRate = currentSampleRate,
            videoEnabled = s.videoEnabled && s.cameraAvailable,
            cachedConfig = latestH264Config
        )
        if (!started) {
            emitEventMessage(getString(R.string.recordingFailedToast))
        }
        return started
    }

    fun stopRecording() {
        if (!sessionRecorder.isRecording()) return
        sessionRecorder.stop { clipsSaved ->
            if (clipsSaved > 0) {
                emitEventMessage(getString(R.string.recordingSavedToast, clipsSaved))
            }
        }
    }

    // --- Remote Camera, Exposure, Quality & Child Night-Light Controls ---

    fun toggleRemoteCamera() {
        val s = currentState
        if (s.status != Status.LISTENING) return
        if (!s.cameraAvailable && !wantVideo.get()) {
            emitEventMessage(getString(R.string.cameraNotEnabledOnChild))
            return
        }
        val nextEnabled = !wantVideo.get()
        wantVideo.set(nextEnabled)
        if (!nextEnabled) {
            h264Decoder.reset()
            latestH264Config = null
        }
        sessionRecorder.setVideoActive(nextEnabled && s.cameraAvailable)
        updateState(s.copy(videoEnabled = nextEnabled, videoQuality = desiredVideoQuality))
        enqueueControlOutbound(
            Protocol.Frame(
                Protocol.FRAME_VIDEO_CONTROL,
                Protocol.encodeVideoControl(nextEnabled, desiredCameraFacing, desiredVideoQuality, desiredExposure)
            )
        )
    }

    fun flipRemoteCamera() {
        val s = currentState
        if (s.status != Status.LISTENING || !wantVideo.get()) return
        val nextFacing = if (desiredCameraFacing == Protocol.CAMERA_BACK) {
            Protocol.CAMERA_FRONT
        } else {
            Protocol.CAMERA_BACK
        }
        desiredCameraFacing = nextFacing
        desiredExposure = null
        updateState(s.copy(cameraFacing = nextFacing, exposureCurrent = 0))
        enqueueControlOutbound(
            Protocol.Frame(
                Protocol.FRAME_VIDEO_CONTROL,
                Protocol.encodeVideoControl(true, nextFacing, desiredVideoQuality, null)
            )
        )
    }

    fun setVideoQuality(qualityId: String) {
        desiredVideoQuality = qualityId
        prefs.preferredVideoQuality = qualityId
        val s = currentState
        updateState(s.copy(videoQuality = qualityId))
        if (s.status == Status.LISTENING && wantVideo.get()) {
            enqueueControlOutbound(
                Protocol.Frame(
                    Protocol.FRAME_VIDEO_CONTROL,
                    Protocol.encodeVideoControl(true, desiredCameraFacing, qualityId, desiredExposure)
                )
            )
        }
    }

    fun setCameraExposure(exposureValue: Int) {
        val s = currentState
        if (s.exposureMin >= s.exposureMax) return
        val clamped = exposureValue.coerceIn(s.exposureMin, s.exposureMax)
        if (desiredExposure == clamped && s.exposureCurrent == clamped) return
        desiredExposure = clamped
        updateState(s.copy(exposureCurrent = clamped))
        if (s.status == Status.LISTENING && wantVideo.get()) {
            enqueueControlOutbound(
                Protocol.Frame(
                    Protocol.FRAME_VIDEO_CONTROL,
                    Protocol.encodeVideoControl(true, desiredCameraFacing, desiredVideoQuality, clamped)
                )
            )
        }
    }

    fun setChildLight(
        brightnessPercent: Int,
        temporary: Boolean,
        color: String = Protocol.LIGHT_COLOR_RED
    ) {
        val s = currentState
        if (s.status != Status.LISTENING) return
        val clamped = brightnessPercent.coerceIn(0, 100)
        val effectiveColor = if (clamped == 0) {
            Protocol.LIGHT_COLOR_RED
        } else if (color == Protocol.LIGHT_COLOR_WHITE) {
            Protocol.LIGHT_COLOR_WHITE
        } else {
            Protocol.LIGHT_COLOR_RED
        }
        updateState(
            s.copy(
                childLightBrightness = clamped,
                childLightTemporary = temporary,
                childLightColor = effectiveColor
            )
        )
        enqueueControlOutbound(
            Protocol.Frame(
                Protocol.FRAME_CHILD_LIGHT_CONTROL,
                Protocol.encodeChildLightControl(clamped, temporary, durationSec = 30, color = effectiveColor)
            )
        )
    }

    fun setChildFlash(level: Int, temporary: Boolean) {
        val s = currentState
        if (s.status != Status.LISTENING || !s.flashAllowed) return
        val clamped = level.coerceIn(0, s.flashMaxLevel.coerceAtLeast(1))
        updateState(
            s.copy(
                flashLevel = clamped,
                flashTemporary = temporary
            )
        )
        enqueueControlOutbound(
            Protocol.Frame(
                Protocol.FRAME_CHILD_FLASH_CONTROL,
                Protocol.encodeChildFlashControl(clamped, temporary, durationSec = 30)
            )
        )
    }

    // --- Two-Step Talk-to-Baby-Room Controls (plays on Child Speaker + relays to Other Parents) ---

    fun startSpeakToChild(): Boolean {
        val s = currentState
        if (s.status != Status.LISTENING) return false
        if (!hasRecordAudioPermission()) return false
        if (s.callState.status == CallStatus.ACTIVE) return false

        stopPtt()
        updateState(currentState.copy(isSpeakingToChild = true))
        enqueueControlOutbound(
            Protocol.Frame(
                Protocol.FRAME_CHILD_SPEAK_STATE,
                Protocol.encodeChildSpeakState(active = true)
            )
        )
        startIntercomMic(CHILD_SPEAK_TARGET)
        return true
    }

    fun stopSpeakToChild() {
        val s = currentState
        if (!s.isSpeakingToChild) return
        updateState(s.copy(isSpeakingToChild = false))
        enqueueControlOutbound(
            Protocol.Frame(
                Protocol.FRAME_CHILD_SPEAK_STATE,
                Protocol.encodeChildSpeakState(active = false)
            )
        )
        if (s.callState.status != CallStatus.ACTIVE && s.pttTargetId == null) {
            stopIntercomMic()
        }
    }

    // --- Parent-to-Parent Walkie-Talkie (PTT) Controls ---

    fun startPtt(targetId: String): Boolean {
        val s = currentState
        if (s.status != Status.LISTENING) return false
        if (!hasRecordAudioPermission()) return false
        if (s.callState.status == CallStatus.ACTIVE) return false

        stopSpeakToChild()
        updateState(currentState.copy(pttTargetId = targetId))
        enqueueControlOutbound(
            Protocol.Frame(
                Protocol.FRAME_INTERCOM_STATE,
                Protocol.encodeClientIntercomState(targetId, active = true, mode = Protocol.INTERCOM_MODE_PTT)
            )
        )
        startIntercomMic(targetId)
        return true
    }

    fun stopPtt() {
        val s = currentState
        val target = s.pttTargetId ?: return
        updateState(s.copy(pttTargetId = null))
        enqueueControlOutbound(
            Protocol.Frame(
                Protocol.FRAME_INTERCOM_STATE,
                Protocol.encodeClientIntercomState(target, active = false, mode = Protocol.INTERCOM_MODE_PTT)
            )
        )
        if (s.callState.status != CallStatus.ACTIVE && !s.isSpeakingToChild) {
            stopIntercomMic()
        }
    }

    // --- Parent-to-Parent Full-Duplex Call Controls ---

    fun startCall(peerId: String, peerName: String): Boolean {
        val s = currentState
        if (s.status != Status.LISTENING) return false
        if (!hasRecordAudioPermission()) return false
        if (s.callState.status != CallStatus.NONE) return false

        stopSpeakToChild()
        stopPtt()
        updateState(
            currentState.copy(
                callState = CallState(
                    status = CallStatus.OUTGOING_RINGING,
                    peerId = peerId,
                    peerName = peerName,
                    isMicMuted = false
                )
            )
        )
        enqueueControlOutbound(
            Protocol.Frame(
                Protocol.FRAME_CALL_SIGNAL,
                Protocol.encodeClientCallSignal(peerId, Protocol.CALL_INVITE)
            )
        )
        return true
    }

    fun cancelOutgoingCall() {
        val call = currentState.callState
        if (call.status != CallStatus.OUTGOING_RINGING) return
        enqueueControlOutbound(
            Protocol.Frame(
                Protocol.FRAME_CALL_SIGNAL,
                Protocol.encodeClientCallSignal(call.peerId, Protocol.CALL_CANCEL)
            )
        )
        updateState(currentState.copy(callState = CallState()))
    }

    fun acceptIncomingCall(): Boolean {
        val s = currentState
        val call = s.callState
        if (call.status != CallStatus.INCOMING_RINGING) return false
        if (!hasRecordAudioPermission()) return false

        notificationManager.cancel(CALL_ALERT_NOTIFICATION_ID)
        stopSpeakToChild()
        stopPtt()
        updateState(
            currentState.copy(
                callState = call.copy(status = CallStatus.ACTIVE, isMicMuted = false)
            )
        )
        enqueueControlOutbound(
            Protocol.Frame(
                Protocol.FRAME_CALL_SIGNAL,
                Protocol.encodeClientCallSignal(call.peerId, Protocol.CALL_ACCEPT)
            )
        )
        startIntercomMic(call.peerId)
        updateBabyDucking()
        return true
    }

    fun declineIncomingCall() {
        val call = currentState.callState
        if (call.status != CallStatus.INCOMING_RINGING) return
        notificationManager.cancel(CALL_ALERT_NOTIFICATION_ID)
        enqueueControlOutbound(
            Protocol.Frame(
                Protocol.FRAME_CALL_SIGNAL,
                Protocol.encodeClientCallSignal(call.peerId, Protocol.CALL_DECLINE)
            )
        )
        updateState(currentState.copy(callState = CallState()))
    }

    fun endCall() {
        val call = currentState.callState
        if (call.status == CallStatus.NONE) return
        notificationManager.cancel(CALL_ALERT_NOTIFICATION_ID)
        val signal = when (call.status) {
            CallStatus.OUTGOING_RINGING -> Protocol.CALL_CANCEL
            CallStatus.INCOMING_RINGING -> Protocol.CALL_DECLINE
            else -> Protocol.CALL_END
        }
        enqueueControlOutbound(
            Protocol.Frame(
                Protocol.FRAME_CALL_SIGNAL,
                Protocol.encodeClientCallSignal(call.peerId, signal)
            )
        )
        stopIntercomMic()
        updateState(currentState.copy(callState = CallState()))
        updateBabyDucking()
    }

    fun toggleCallMicMute() {
        val s = currentState
        val call = s.callState
        if (call.status != CallStatus.ACTIVE) return
        val nextMuted = !call.isMicMuted
        updateState(s.copy(callState = call.copy(isMicMuted = nextMuted)))
        if (nextMuted) {
            stopIntercomMic()
        } else {
            startIntercomMic(call.peerId)
        }
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun enqueueControlOutbound(frame: Protocol.Frame) {
        val q = activeOutboundQueue ?: return
        while (!q.offer(frame)) {
            if (q.poll() == null) break
        }
    }

    private fun enqueueAudioOutbound(frame: Protocol.Frame) {
        val q = activeOutboundQueue ?: return
        if (!q.offer(frame)) {
            q.poll()
            q.offer(frame)
        }
    }

    // --- Intercom Mic Capture Thread ---

    private fun startIntercomMic(targetId: String) {
        if (!hasRecordAudioPermission()) return
        synchronized(micLock) {
            micTargetId = targetId
            if (micRunning.get()) return
            micRunning.set(true)
            startOrUpdateForeground(includeMic = true)
            micThread = Thread({
                runIntercomMicLoop()
            }, "IntercomMicThread").apply {
                priority = Thread.MAX_PRIORITY
                isDaemon = true
                start()
            }
        }
    }

    private fun stopIntercomMic() {
        synchronized(micLock) {
            micRunning.set(false)
            micTargetId = null
            micThread?.interrupt()
            micThread = null
            startOrUpdateForeground(includeMic = false)
        }
    }

    @SuppressLint("MissingPermission")
    private fun runIntercomMicLoop() {
        val frequency = AudioCodecDefines.FREQUENCY
        val channelConfig = AudioCodecDefines.CHANNEL_CONFIGURATION_IN
        val encoding = AudioCodecDefines.ENCODING
        val minBuf = AudioRecord.getMinBufferSize(frequency, channelConfig, encoding)
        if (minBuf <= 0) {
            micRunning.set(false)
            return
        }

        val recordBufBytes = (minBuf * 2).coerceAtLeast(1280)
        val chunkSamples = 320 // 40ms at 8kHz

        val audioRecord = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                frequency,
                channelConfig,
                encoding,
                recordBufBytes
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create intercom AudioRecord", e)
            micRunning.set(false)
            return
        }

        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            try { audioRecord.release() } catch (_: Exception) {}
            micRunning.set(false)
            return
        }

        // Attach hardware echo cancellation & noise suppression when available
        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(audioRecord.audioSessionId)?.apply {
                    enabled = true
                }
            }
        } catch (_: Exception) {
        }
        try {
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(audioRecord.audioSessionId)?.apply {
                    enabled = true
                }
            }
        } catch (_: Exception) {
        }

        val pcmBuffer = ShortArray(chunkSamples)
        val ulawBuffer = ByteArray(chunkSamples)

        try {
            audioRecord.startRecording()
            while (micRunning.get() && !Thread.currentThread().isInterrupted) {
                val target = micTargetId ?: break
                val read = audioRecord.read(pcmBuffer, 0, chunkSamples)
                if (read > 0) {
                    val encoded = AudioCodecDefines.CODEC.encode(pcmBuffer, read, ulawBuffer, 0)
                    if (encoded > 0) {
                        if (target == CHILD_SPEAK_TARGET) {
                            enqueueAudioOutbound(
                                Protocol.Frame(
                                    Protocol.FRAME_CHILD_SPEAK_AUDIO,
                                    ulawBuffer.copyOf(encoded)
                                )
                            )
                        } else {
                            val payload = Protocol.encodeIntercomAudio(target, ulawBuffer, encoded)
                            enqueueAudioOutbound(Protocol.Frame(Protocol.FRAME_INTERCOM_AUDIO, payload))
                        }
                    }
                } else if (read < 0) {
                    break
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Intercom mic loop ended: ${e.message}")
        } finally {
            try { aec?.release() } catch (_: Exception) {}
            try { ns?.release() } catch (_: Exception) {}
            try { audioRecord.stop() } catch (_: Exception) {}
            try { audioRecord.release() } catch (_: Exception) {}
            micRunning.set(false)
        }
    }

    // --- Session & Connection Management ---

    private fun stopCurrentSession() {
        stopDisconnectAlarm()
        stopIntercomMic()
        if (::sessionRecorder.isInitialized) {
            sessionRecorder.stop()
        }
        wantVideo.set(false)
        h264Decoder.reset()
        latestH264Config = null
        soundDetector.reset()
        savedPreBoostVolume = null
        lastObservedMediaVolume = -1
        lastLoudSoundMs = 0L
        manualSnoozeUntilMs = 0L
        notificationManager.cancel(CALL_ALERT_NOTIFICATION_ID)
        sessionGen.incrementAndGet()
        synchronized(reconnectWakeLockObj) {
            reconnectWakeLockObj.notifyAll()
        }
        activeOutboundQueue = null
        activeBabyTrack = null
        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }
        activeSocket = null
        listenThread?.interrupt()
        listenThread = null
    }

    private fun startConnection(
        address: String,
        port: Int,
        name: String,
        childId: String,
        pinAttempt: String?
    ) {
        stopCurrentSession()
        acquireLocks()
        registerNetworkCallback()
        volumeHistory.clear()

        val gen = sessionGen.incrementAndGet()
        updateState(
            ListenState(
                status = Status.CONNECTING,
                childId = childId,
                childName = name.ifBlank { address },
                address = address,
                port = port,
                allListeners = emptyList(),
                otherListeners = emptyList(),
                isMuted = muted.get(),
                videoQuality = desiredVideoQuality,
                autoBoostEnabled = autoBoostEnabled,
                autoBoostSensitivity = autoBoostSensitivity.id,
                autoBoostTargetPercent = autoBoostTargetPercent,
                autoBoostAutoRestore = autoBoostAutoRestore
            )
        )

        val thread = Thread({
            connectionLoop(gen, address, port, name.ifBlank { address }, childId, pinAttempt)
        }, "ListenServiceThread")
        thread.isDaemon = true
        listenThread = thread
        thread.start()
    }

    private fun connectionLoop(
        gen: Int,
        address: String,
        port: Int,
        initialName: String,
        initialChildId: String,
        initialPin: String?
    ) {
        var everConnected = false
        var attempt = 0
        var outageStartMs = 0L
        var pendingPin = initialPin
        var knownName = initialName
        var knownChildId = initialChildId
        alarmSilencedForOutage = false

        while (sessionGen.get() == gen && !Thread.currentThread().isInterrupted) {
            attempt++
            updateState(
                currentState.copy(
                    status = if (everConnected) Status.RECONNECTING else Status.CONNECTING,
                    reconnectAttempt = attempt,
                    pinError = null,
                    disconnectReason = null,
                    pttTargetId = null,
                    isSpeakingToChild = false,
                    incomingSpeakers = emptyMap(),
                    callState = CallState(),
                    isAlarmActive = alarmRunning.get()
                )
            )

            val outcome = runSingleConnection(
                gen = gen,
                address = address,
                port = port,
                pinAttempt = pendingPin,
                onHello = { hello ->
                    knownName = hello.childName
                    knownChildId = hello.childId
                },
                onConnected = {
                    everConnected = true
                    attempt = 0
                    outageStartMs = 0L
                    pendingPin = null
                    alarmSilencedForOutage = false
                    stopDisconnectAlarm()
                }
            )

            pendingPin = null
            stopIntercomMic()
            notificationManager.cancel(CALL_ALERT_NOTIFICATION_ID)

            if (sessionGen.get() != gen) break

            when (outcome) {
                is AttemptOutcome.PinRequired -> {
                    stopDisconnectAlarm()
                    updateState(
                        currentState.copy(
                            status = Status.PIN_REQUIRED,
                            childId = knownChildId,
                            childName = knownName,
                            allListeners = emptyList(),
                            otherListeners = emptyList(),
                            pinError = outcome.errorMessage,
                            retryAfterSec = outcome.retryAfterSec,
                            pttTargetId = null,
                            isSpeakingToChild = false,
                            incomingSpeakers = emptyMap(),
                            callState = CallState(),
                            isAlarmActive = false
                        )
                    )
                    return
                }

                is AttemptOutcome.ProtocolMismatch -> {
                    startDisconnectAlarm()
                    updateState(
                        currentState.copy(
                            status = Status.DISCONNECTED,
                            allListeners = emptyList(),
                            otherListeners = emptyList(),
                            disconnectReason = outcome.reason,
                            pttTargetId = null,
                            isSpeakingToChild = false,
                            incomingSpeakers = emptyMap(),
                            callState = CallState(),
                            isAlarmActive = alarmRunning.get()
                        )
                    )
                    return
                }

                is AttemptOutcome.ConnectionError -> {
                    Log.w(TAG, "Connection attempt #$attempt failed: ${outcome.reason}")
                    if (!everConnected && attempt >= MAX_INITIAL_ATTEMPTS) {
                        startDisconnectAlarm()
                        updateState(
                            currentState.copy(
                                status = Status.DISCONNECTED,
                                allListeners = emptyList(),
                                otherListeners = emptyList(),
                                disconnectReason = outcome.reason,
                                pttTargetId = null,
                                isSpeakingToChild = false,
                                incomingSpeakers = emptyMap(),
                                callState = CallState(),
                                isAlarmActive = alarmRunning.get()
                            )
                        )
                        return
                    }

                    if (everConnected) {
                        val now = SystemClock.elapsedRealtime()
                        if (outageStartMs == 0L) outageStartMs = now
                        // Trigger loud BEEP-BEEP-BEEP alarm promptly if audio stops for >3.5s or 2nd retry fails
                        if (!alarmSilencedForOutage && (now - outageStartMs >= OUTAGE_ALARM_DELAY_MS || attempt >= 2)) {
                            startDisconnectAlarm()
                        }
                    }

                    val backoffMs = when (attempt) {
                        1 -> 1500L
                        2 -> 2500L
                        3 -> 4000L
                        else -> 5000L
                    }

                    synchronized(reconnectWakeLockObj) {
                        if (sessionGen.get() != gen) return
                        try {
                            reconnectWakeLockObj.wait(backoffMs)
                        } catch (_: InterruptedException) {
                            return
                        }
                    }
                }
            }
        }
    }

    private sealed class AttemptOutcome {
        data class PinRequired(val errorMessage: String? = null, val retryAfterSec: Int = 0) : AttemptOutcome()
        data class ProtocolMismatch(val reason: String) : AttemptOutcome()
        data class ConnectionError(val reason: String) : AttemptOutcome()
    }

    private fun runSingleConnection(
        gen: Int,
        address: String,
        port: Int,
        pinAttempt: String?,
        onHello: (Protocol.ServerHello) -> Unit,
        onConnected: () -> Unit
    ): AttemptOutcome {
        val socket = Socket()
        activeSocket = socket
        var writerThread: Thread? = null
        var babyTrack: AudioTrack? = null
        var intercomTrack: AudioTrack? = null
        var opusDecoder: OpusAudioDecoder? = null

        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS)
            if (sessionGen.get() != gen) return AttemptOutcome.ConnectionError("Cancelled")

            socket.soTimeout = READ_TIMEOUT_MS
            val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            val output = BufferedOutputStream(socket.getOutputStream())

            // 1. Verify magic header
            if (!Protocol.readAndVerifyMagicHeader(input)) {
                return AttemptOutcome.ProtocolMismatch(
                    "Device on $address:$port needs Child Monitor Plus v2.6+"
                )
            }

            // 2. Read SERVER_HELLO
            val helloFrame = Protocol.readFrame(input)
                ?: return AttemptOutcome.ConnectionError("Child closed connection during handshake")
            if (helloFrame.type != Protocol.FRAME_SERVER_HELLO) {
                return AttemptOutcome.ProtocolMismatch("Unexpected handshake frame")
            }
            val hello = Protocol.ServerHello.fromJsonBytes(helloFrame.payload)
            onHello(hello)

            updateState(
                currentState.copy(
                    status = Status.AUTHENTICATING,
                    childId = hello.childId,
                    childName = hello.childName
                )
            )

            // 3. Check PIN / saved token
            val savedToken = prefs.getAuthTokenForChild(hello.childId)
            val pinProof = pinAttempt?.let { Protocol.computePinProof(it, hello.nonce) }

            if (hello.pinRequired && savedToken.isNullOrBlank() && pinProof.isNullOrBlank()) {
                return AttemptOutcome.PinRequired()
            }

            // 4. Send CLIENT_AUTH (advertise parent hardware HEVC decode capability)
            val auth = Protocol.ClientAuth(
                clientId = prefs.deviceId,
                deviceName = prefs.deviceName,
                authToken = savedToken,
                pinProof = pinProof,
                hevcSupported = CodecUtils.hasHardwareHevcDecoder()
            )
            Protocol.writeFrame(output, Protocol.FRAME_CLIENT_AUTH, auth.toJsonBytes())

            // 5. Read AUTH_RESULT
            val authFrame = Protocol.readFrame(input)
                ?: return AttemptOutcome.ConnectionError("Connection closed during authentication")
            if (authFrame.type != Protocol.FRAME_AUTH_RESULT) {
                return AttemptOutcome.ProtocolMismatch("Unexpected auth response")
            }
            val authResult = Protocol.AuthResult.fromJsonBytes(authFrame.payload)

            when (authResult.status) {
                Protocol.STATUS_OK -> {
                    if (!authResult.authToken.isNullOrBlank()) {
                        prefs.saveAuthTokenForChild(hello.childId, authResult.authToken)
                    }
                    prefs.recentChild = RecentChild(
                        childId = hello.childId,
                        name = hello.childName,
                        address = address,
                        port = port,
                        pinRequired = hello.pinRequired
                    )
                }

                Protocol.STATUS_PIN_REQUIRED -> {
                    prefs.clearAuthTokenForChild(hello.childId)
                    return AttemptOutcome.PinRequired()
                }

                Protocol.STATUS_INVALID_PIN -> {
                    return AttemptOutcome.PinRequired(
                        errorMessage = getString(R.string.wrongPinMessage)
                    )
                }

                Protocol.STATUS_RATE_LIMITED -> {
                    return AttemptOutcome.PinRequired(
                        errorMessage = getString(R.string.rateLimitedMessage, authResult.retryAfterSec),
                        retryAfterSec = authResult.retryAfterSec
                    )
                }

                else -> {
                    return AttemptOutcome.ConnectionError(authResult.message ?: "Authentication rejected")
                }
            }

            // 6. Set up TWO simultaneous AudioTracks:
            //    - babyTrack: plays the child's room continuously (48 kHz Opus HD or 8 kHz G.711)
            //    - intercomTrack: mixes in 8 kHz parent-to-parent Walkie-Talkie / Call audio cleanly
            val isOpusStream = hello.audioCodec == Protocol.AUDIO_CODEC_OPUS
            val sampleRate = hello.sampleRate.takeIf { it > 0 }
                ?: if (isOpusStream) OpusConstants.SAMPLE_RATE else AudioCodecDefines.FREQUENCY
            currentSampleRate = sampleRate
            if (isOpusStream) {
                opusDecoder = OpusAudioDecoder.createOrNull(sampleRate)
            }
            val babyMinBytes = if (sampleRate >= 32_000) 15_360 else 3_200
            babyTrack = createAudioTrack(sampleRate, bufferMultiplier = 3, minBytes = babyMinBytes)
            intercomTrack = createAudioTrack(AudioCodecDefines.FREQUENCY, bufferMultiplier = 2, minBytes = 1_920)
            babyTrack.play()
            intercomTrack.play()
            activeBabyTrack = babyTrack

            // 7. Start unified outbound writer + periodic PING + audio stall watchdog thread
            lastAudioReceivedMs = SystemClock.elapsedRealtime()
            val outboundQueue = ArrayBlockingQueue<Protocol.Frame>(64)
            activeOutboundQueue = outboundQueue
            writerThread = Thread({
                try {
                    while (sessionGen.get() == gen && !socket.isClosed && !Thread.currentThread().isInterrupted) {
                        val outFrame = outboundQueue.poll(WATCHDOG_POLL_MS, TimeUnit.MILLISECONDS)
                        if (outFrame != null) {
                            Protocol.writeFrame(output, outFrame.type, outFrame.payload)
                        } else {
                            // Safety watchdog: if baby audio stops arriving for >7s, force reconnect + alarm!
                            if (SystemClock.elapsedRealtime() - lastAudioReceivedMs > AUDIO_STALL_TIMEOUT_MS) {
                                Log.w(TAG, "Audio stream stalled for >${AUDIO_STALL_TIMEOUT_MS}ms; forcing reconnect")
                                try { socket.close() } catch (_: Exception) {}
                                break
                            }
                            Protocol.writeFrame(output, Protocol.FRAME_PING, Protocol.EMPTY_PAYLOAD)
                        }
                    }
                } catch (_: InterruptedException) {
                } catch (e: Exception) {
                    Log.d(TAG, "Outbound writer stopped: ${e.message}")
                    try { socket.close() } catch (_: Exception) {}
                }
            }, "ListenOutboundWriter").apply {
                isDaemon = true
                start()
            }

            desiredCameraFacing = hello.cameraFacing
            if (!hello.cameraAvailable) {
                wantVideo.set(false)
            }

            soundDetector.reset()
            savedPreBoostVolume = null
            lastObservedMediaVolume = try {
                audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            } catch (_: Exception) {
                -1
            }
            lastLoudSoundMs = 0L

            onConnected()
            updateState(
                currentState.copy(
                    status = Status.LISTENING,
                    childId = hello.childId,
                    childName = hello.childName,
                    reconnectAttempt = 0,
                    pinError = null,
                    disconnectReason = null,
                    isAlarmActive = false,
                    cameraAvailable = hello.cameraAvailable,
                    videoEnabled = wantVideo.get(),
                    cameraFacing = desiredCameraFacing,
                    videoQuality = desiredVideoQuality,
                    audioCodec = hello.audioCodec,
                    childLightBrightness = hello.lightBrightness,
                    childLightTemporary = hello.lightTemporary,
                    childLightColor = hello.lightColor,
                    flashAllowed = hello.flashAllowed,
                    flashLevel = hello.flashLevel,
                    flashMaxLevel = hello.flashMaxLevel,
                    flashTemporary = hello.flashTemporary,
                    isSpeakingToChild = false,
                    freeStorageBytes = SessionRecorder.getFreeStorageBytes(),
                    autoBoostEnabled = autoBoostEnabled,
                    autoBoostSensitivity = autoBoostSensitivity.id,
                    autoBoostTargetPercent = autoBoostTargetPercent,
                    autoBoostAutoRestore = autoBoostAutoRestore,
                    isVolumeBoosted = false,
                    soundDetectedWhileMuted = false
                )
            )

            // Re-enable video automatically if we reconnected while watching
            if (wantVideo.get() && hello.cameraAvailable) {
                enqueueControlOutbound(
                    Protocol.Frame(
                        Protocol.FRAME_VIDEO_CONTROL,
                        Protocol.encodeVideoControl(true, desiredCameraFacing, desiredVideoQuality, desiredExposure)
                    )
                )
            }

            // 8. Main frame receive & dual-track playback loop
            var babyDecodedBuffer = ShortArray(2048)
            var intercomDecodedBuffer = ShortArray(2048)
            val myId = prefs.deviceId

            while (sessionGen.get() == gen && !Thread.currentThread().isInterrupted) {
                val frame = Protocol.readFrame(input)
                    ?: return AttemptOutcome.ConnectionError("Child device stopped streaming")

                when (frame.type) {
                    Protocol.FRAME_AUDIO -> {
                        lastAudioReceivedMs = SystemClock.elapsedRealtime()
                        val len = frame.payload.size
                        if (len > 0) {
                            val activeOpus = opusDecoder
                            if (activeOpus != null) {
                                activeOpus.decode(frame.payload) { pcm, decoded ->
                                    if (decoded > 0) {
                                        processBabySoundForAutoBoost(pcm, decoded, sampleRate)
                                        if (!muted.get()) {
                                            babyTrack.write(pcm, 0, decoded)
                                        }
                                        if (sessionRecorder.isRecording()) {
                                            sessionRecorder.onAudioPcm(pcm, decoded)
                                        }
                                        volumeHistory.onAudioData(pcm, decoded)
                                        val now = SystemClock.elapsedRealtime()
                                        if (now - lastUiUpdateMs >= 50L) {
                                            lastUiUpdateMs = now
                                            onVolumeUpdate?.invoke()
                                        }
                                    }
                                }
                            } else {
                                if (babyDecodedBuffer.size < len) {
                                    babyDecodedBuffer = ShortArray(len)
                                }
                                val decoded = AudioCodecDefines.CODEC.decode(babyDecodedBuffer, frame.payload, len, 0)
                                if (decoded > 0) {
                                    processBabySoundForAutoBoost(babyDecodedBuffer, decoded, sampleRate)
                                    if (!muted.get()) {
                                        babyTrack.write(babyDecodedBuffer, 0, decoded)
                                    }
                                    if (sessionRecorder.isRecording()) {
                                        sessionRecorder.onAudioPcm(babyDecodedBuffer, decoded)
                                    }
                                    volumeHistory.onAudioData(babyDecodedBuffer, decoded)
                                    val now = SystemClock.elapsedRealtime()
                                    if (now - lastUiUpdateMs >= 50L) {
                                        lastUiUpdateMs = now
                                        onVolumeUpdate?.invoke()
                                    }
                                }
                            }
                        }
                    }

                    Protocol.FRAME_VIDEO_H264 -> {
                        handleIncomingH264Packet(frame.payload)
                    }

                    Protocol.FRAME_VIDEO_STATE -> {
                        handleIncomingVideoState(frame.payload)
                    }

                    Protocol.FRAME_CHILD_LIGHT_STATE -> {
                        handleIncomingChildLightState(frame.payload)
                    }

                    Protocol.FRAME_CHILD_FLASH_STATE -> {
                        handleIncomingChildFlashState(frame.payload)
                    }

                    Protocol.FRAME_INTERCOM_AUDIO -> {
                        val decodedPair = Protocol.decodeIntercomAudio(frame.payload)
                        if (decodedPair != null) {
                            val (_, ulaw) = decodedPair
                            if (ulaw.isNotEmpty()) {
                                if (intercomDecodedBuffer.size < ulaw.size) {
                                    intercomDecodedBuffer = ShortArray(ulaw.size)
                                }
                                val decoded = AudioCodecDefines.CODEC.decode(
                                    intercomDecodedBuffer,
                                    ulaw,
                                    ulaw.size,
                                    0
                                )
                                if (decoded > 0) {
                                    intercomTrack.write(intercomDecodedBuffer, 0, decoded)
                                }
                            }
                        }
                    }

                    Protocol.FRAME_INTERCOM_STATE -> {
                        handleIncomingIntercomState(frame.payload)
                    }

                    Protocol.FRAME_CALL_SIGNAL -> {
                        handleIncomingCallSignal(frame.payload)
                    }

                    Protocol.FRAME_LISTENERS_UPDATE -> {
                        val all = Protocol.decodeListenersUpdate(frame.payload)
                        val others = all.filter { it.id != myId }
                        val otherIds = others.map { it.id }.toSet()

                        var state = currentState
                        val filteredSpeakers = state.incomingSpeakers.filterKeys { it in otherIds }
                        var nextCall = state.callState
                        var nextPtt = state.pttTargetId

                        // If our call peer disconnected, clean up the call gracefully
                        if (nextCall.status != CallStatus.NONE && nextCall.peerId !in otherIds) {
                            stopIntercomMic()
                            notificationManager.cancel(CALL_ALERT_NOTIFICATION_ID)
                            nextCall = CallState()
                            emitEventMessage(getString(R.string.callEnded))
                        }
                        // If our PTT target disconnected, stop PTT cleanly
                        if (nextPtt != null && nextPtt != Protocol.TARGET_ALL_PARENTS && nextPtt !in otherIds) {
                            stopIntercomMic()
                            nextPtt = null
                        }

                        state = state.copy(
                            allListeners = all,
                            otherListeners = others,
                            incomingSpeakers = filteredSpeakers,
                            callState = nextCall,
                            pttTargetId = nextPtt
                        )
                        updateState(state)
                        updateBabyDucking()
                    }

                    Protocol.FRAME_PING -> {
                        enqueueControlOutbound(Protocol.Frame(Protocol.FRAME_PONG, Protocol.EMPTY_PAYLOAD))
                    }

                    Protocol.FRAME_PONG -> {
                        // Keepalive acknowledged
                    }
                }
            }
            return AttemptOutcome.ConnectionError("Stopped")
        } catch (e: IOException) {
            return AttemptOutcome.ConnectionError(e.message ?: "Network error")
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected listen error", e)
            return AttemptOutcome.ConnectionError(e.message ?: "Stream error")
        } finally {
            activeOutboundQueue = null
            activeBabyTrack = null
            writerThread?.interrupt()
            try { opusDecoder?.release() } catch (_: Exception) {}
            try { babyTrack?.stop() } catch (_: Exception) {}
            try { babyTrack?.release() } catch (_: Exception) {}
            try { intercomTrack?.stop() } catch (_: Exception) {}
            try { intercomTrack?.release() } catch (_: Exception) {}
            try { socket.close() } catch (_: Exception) {}
            if (activeSocket === socket) {
                activeSocket = null
            }
        }
    }

    private fun handleIncomingIntercomState(payload: ByteArray) {
        try {
            val msg = Protocol.decodeRelayedIntercomState(payload)
            if (msg.peerId.isBlank()) return
            val s = currentState
            val speakers = s.incomingSpeakers.toMutableMap()
            if (msg.active) {
                speakers[msg.peerId] = IncomingSpeaker(msg.peerId, msg.peerName, msg.mode)
            } else {
                speakers.remove(msg.peerId)
            }
            updateState(s.copy(incomingSpeakers = speakers))
            updateBabyDucking()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse intercom state", e)
        }
    }

    private fun handleIncomingCallSignal(payload: ByteArray) {
        try {
            val sig = Protocol.decodeRelayedCallSignal(payload)
            if (sig.peerId.isBlank()) return
            val s = currentState
            val call = s.callState

            when (sig.action) {
                Protocol.CALL_INVITE -> {
                    if (call.status == CallStatus.NONE) {
                        updateState(
                            s.copy(
                                callState = CallState(
                                    status = CallStatus.INCOMING_RINGING,
                                    peerId = sig.peerId,
                                    peerName = sig.peerName
                                )
                            )
                        )
                        playIncomingCallChime()
                        postIncomingCallAlertNotification(sig.peerName)
                    } else if (call.status == CallStatus.OUTGOING_RINGING && call.peerId == sig.peerId) {
                        // Both tapped Call at the exact same moment -> connect immediately!
                        updateState(s.copy(callState = call.copy(status = CallStatus.ACTIVE)))
                        startIntercomMic(sig.peerId)
                        updateBabyDucking()
                    } else {
                        // Busy in another call
                        enqueueControlOutbound(
                            Protocol.Frame(
                                Protocol.FRAME_CALL_SIGNAL,
                                Protocol.encodeClientCallSignal(sig.peerId, Protocol.CALL_DECLINE)
                            )
                        )
                    }
                }

                Protocol.CALL_ACCEPT -> {
                    if (call.status == CallStatus.OUTGOING_RINGING && call.peerId == sig.peerId) {
                        updateState(s.copy(callState = call.copy(status = CallStatus.ACTIVE, isMicMuted = false)))
                        startIntercomMic(sig.peerId)
                        updateBabyDucking()
                    }
                }

                Protocol.CALL_DECLINE -> {
                    if (call.status == CallStatus.OUTGOING_RINGING && call.peerId == sig.peerId) {
                        updateState(s.copy(callState = CallState()))
                        emitEventMessage(getString(R.string.callDeclined, sig.peerName))
                    }
                }

                Protocol.CALL_CANCEL -> {
                    if (call.status == CallStatus.INCOMING_RINGING && call.peerId == sig.peerId) {
                        notificationManager.cancel(CALL_ALERT_NOTIFICATION_ID)
                        updateState(s.copy(callState = CallState()))
                    }
                }

                Protocol.CALL_END -> {
                    if (call.peerId == sig.peerId && call.status != CallStatus.NONE) {
                        notificationManager.cancel(CALL_ALERT_NOTIFICATION_ID)
                        stopIntercomMic()
                        updateState(s.copy(callState = CallState()))
                        updateBabyDucking()
                        emitEventMessage(getString(R.string.callEnded))
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse call signal", e)
        }
    }

    private fun updateBabyDucking() {
        val track = activeBabyTrack ?: return
        val s = currentState
        val shouldDuck = s.incomingSpeakers.isNotEmpty() || s.callState.status == CallStatus.ACTIVE
        try {
            track.setVolume(if (shouldDuck) 0.45f else 1.0f)
        } catch (_: Exception) {
        }
    }

    private fun emitEventMessage(message: String) {
        mainHandler.post {
            onEventMessage?.invoke(message)
        }
    }

    private fun createAudioTrack(sampleRate: Int, bufferMultiplier: Int, minBytes: Int): AudioTrack {
        val channelConfig = AudioCodecDefines.CHANNEL_CONFIGURATION_OUT
        val encoding = AudioCodecDefines.ENCODING
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelConfig, encoding)
            .coerceAtLeast(1024)
        val bufferSize = (minBuf * bufferMultiplier).coerceAtLeast(minBytes)

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(channelConfig)
            .setEncoding(encoding)
            .build()
        return AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    // --- Remote H.264 Video Decoding & State ---

    private fun handleIncomingH264Packet(payload: ByteArray) {
        val pkt = Protocol.decodeH264Packet(payload) ?: return
        if (pkt.isConfig) {
            latestH264Config = pkt
        }
        if (wantVideo.get()) {
            h264Decoder.feedPacket(pkt)
            if (sessionRecorder.isRecording()) {
                sessionRecorder.onVideoPacket(pkt)
            }
        }
    }

    private fun handleIncomingVideoState(payload: ByteArray) {
        try {
            val vs = Protocol.decodeVideoState(payload)
            desiredCameraFacing = vs.facing
            if (vs.exposureMin < vs.exposureMax) {
                desiredExposure = vs.exposureCurrent
            }
            if (!vs.available) {
                wantVideo.set(false)
                h264Decoder.reset()
                latestH264Config = null
            }
            val nowVideoActive = wantVideo.get() && vs.available
            sessionRecorder.setVideoActive(nowVideoActive)
            updateState(
                currentState.copy(
                    cameraAvailable = vs.available,
                    videoEnabled = nowVideoActive,
                    cameraFacing = vs.facing,
                    videoQuality = desiredVideoQuality,
                    activeVideoResolution = vs.activeResolution,
                    videoCodec = vs.videoCodec,
                    availableVideoQualities = vs.availableQualities,
                    exposureMin = vs.exposureMin,
                    exposureMax = vs.exposureMax,
                    exposureCurrent = vs.exposureCurrent
                )
            )
            if (!vs.error.isNullOrBlank()) {
                wantVideo.set(false)
                h264Decoder.reset()
                sessionRecorder.setVideoActive(false)
                updateState(currentState.copy(videoEnabled = false))
                emitEventMessage(vs.error)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse video state", e)
        }
    }

    private fun handleIncomingChildLightState(payload: ByteArray) {
        try {
            val ls = Protocol.decodeChildLightState(payload)
            updateState(
                currentState.copy(
                    childLightBrightness = ls.brightness,
                    childLightTemporary = ls.temporary,
                    childLightColor = ls.color
                )
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse child light state", e)
        }
    }

    private fun handleIncomingChildFlashState(payload: ByteArray) {
        try {
            val fs = Protocol.decodeChildFlashState(payload)
            updateState(
                currentState.copy(
                    flashAllowed = fs.allowed,
                    flashLevel = if (fs.allowed) fs.level else 0,
                    flashMaxLevel = fs.maxLevel.coerceAtLeast(1),
                    flashTemporary = fs.temporary
                )
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse child flash state", e)
        }
    }

    // --- Loud Repeating Safety Disconnect Alarm ("BEEP-BEEP-BEEP") & Incoming Call Chime ---

    private fun startDisconnectAlarm() {
        if (alarmSilencedForOutage) return
        if (!alarmRunning.compareAndSet(false, true)) return
        updateState(currentState.copy(isAlarmActive = true))
        alarmThread = Thread({
            while (alarmRunning.get() && !Thread.currentThread().isInterrupted) {
                playLoudTripleBeepOnce()
                vibrateAlarmPattern()
                try {
                    Thread.sleep(ALARM_REPEAT_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "DisconnectAlarmThread").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopDisconnectAlarm() {
        val wasRunning = alarmRunning.getAndSet(false)
        alarmThread?.interrupt()
        alarmThread = null
        if (wasRunning) {
            updateState(currentState.copy(isAlarmActive = false))
        }
    }

    private fun playLoudTripleBeepOnce() {
        var track: AudioTrack? = null
        try {
            val sampleRate = 24000
            val beepMs = 190
            val gapMs = 110
            val totalMs = (beepMs * 3) + (gapMs * 2)
            val totalSamples = sampleRate * totalMs / 1000
            val pcm = ShortArray(totalSamples)

            fun fillUrgentBeep(startMs: Int, durationMs: Int) {
                val startSample = sampleRate * startMs / 1000
                val count = sampleRate * durationMs / 1000
                val fadeSamples = (sampleRate * 8 / 1000).coerceAtLeast(1)
                for (i in 0 until count) {
                    val idx = startSample + i
                    if (idx >= pcm.size) break
                    val env = when {
                        i < fadeSamples -> i.toDouble() / fadeSamples
                        i > count - fadeSamples -> (count - i).toDouble() / fadeSamples
                        else -> 1.0
                    }.coerceIn(0.0, 1.0)
                    // Sharp, piercing dual-harmonic alarm tone (1046 Hz + 2093 Hz) so sleeping parents wake up
                    val p1 = 2.0 * kotlin.math.PI * 1046.5 * i / sampleRate
                    val p2 = 2.0 * kotlin.math.PI * 2093.0 * i / sampleRate
                    val wave = (0.72 * kotlin.math.sin(p1)) + (0.28 * kotlin.math.sin(p2))
                    val sample = (wave * 0.95 * env * Short.MAX_VALUE).toInt()
                    pcm[idx] = sample.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
            }

            fillUrgentBeep(0, beepMs)
            fillUrgentBeep(beepMs + gapMs, beepMs)
            fillUrgentBeep((beepMs + gapMs) * 2, beepMs)

            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
            track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(pcm, 0, pcm.size)
            track.play()
            Thread.sleep((totalMs + 80).toLong())
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to play loud disconnect alarm", e)
        } finally {
            try { track?.stop() } catch (_: Exception) {}
            try { track?.release() } catch (_: Exception) {}
        }
    }

    private fun vibrateAlarmPattern() {
        try {
            val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (vibrator.hasVibrator()) {
                val effect = VibrationEffect.createWaveform(longArrayOf(0, 200, 100, 200, 100, 260), -1)
                vibrator.vibrate(effect)
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Gentle two-tone chime (C5 -> G5) for incoming parent-to-parent calls.
     */
    private fun playIncomingCallChime() {
        Thread({
            var track: AudioTrack? = null
            try {
                val sampleRate = 24000
                val tone1Ms = 110
                val gapMs = 30
                val tone2Ms = 170
                val totalSamples = sampleRate * (tone1Ms + gapMs + tone2Ms) / 1000
                val pcm = ShortArray(totalSamples)

                fun fillTone(startSample: Int, durationMs: Int, freqHz: Double) {
                    val count = sampleRate * durationMs / 1000
                    val fadeSamples = (sampleRate * 15 / 1000).coerceAtLeast(1)
                    for (i in 0 until count) {
                        val idx = startSample + i
                        if (idx >= pcm.size) break
                        val env = when {
                            i < fadeSamples -> i.toDouble() / fadeSamples
                            i > count - fadeSamples -> (count - i).toDouble() / fadeSamples
                            else -> 1.0
                        }.coerceIn(0.0, 1.0)
                        val phase = 2.0 * kotlin.math.PI * freqHz * i / sampleRate
                        val sample = (kotlin.math.sin(phase) * 0.40 * env * Short.MAX_VALUE).toInt()
                        pcm[idx] = sample.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    }
                }

                fillTone(0, tone1Ms, 523.25) // C5
                val note2Start = sampleRate * (tone1Ms + gapMs) / 1000
                fillTone(note2Start, tone2Ms, 783.99) // G5

                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val format = AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
                track = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep((tone1Ms + gapMs + tone2Ms + 60).toLong())
            } catch (e: Exception) {
                Log.w(TAG, "Failed to play incoming call chime", e)
            } finally {
                try { track?.stop() } catch (_: Exception) {}
                try { track?.release() } catch (_: Exception) {}
            }
        }, "IncomingCallChimeThread").apply {
            isDaemon = true
            start()
        }
    }

    // --- State & Notifications ---

    private fun updateState(newState: ListenState) {
        currentState = newState
        updateNotification(newState)
        mainHandler.post {
            onStateChanged?.invoke(newState)
        }
    }

    private fun startOrUpdateForeground(includeMic: Boolean) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (includeMic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasRecordAudioPermission()) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            }
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(currentState), fgsType)
        } catch (e: Exception) {
            Log.w(TAG, "startForeground update warning: ${e.message}")
        }
    }

    private fun createNotificationChannels() {
        val ongoingChannel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.parentDevice),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(ongoingChannel)

        val alertChannel = NotificationChannel(
            CHANNEL_ALERTS_ID,
            getString(R.string.otherParentsTitle),
            NotificationManager.IMPORTANCE_HIGH
        )
        notificationManager.createNotificationChannel(alertChannel)
    }

    private fun postIncomingCallAlertNotification(callerName: String) {
        val openIntent = Intent(this, ListenActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            2,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ALERTS_ID)
            .setSmallIcon(R.drawable.listening_notification)
            .setContentTitle(getString(R.string.incomingCallTitle, callerName))
            .setContentText(getString(R.string.incomingCallSubtitle))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        try {
            notificationManager.notify(CALL_ALERT_NOTIFICATION_ID, notification)
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(state: ListenState): Notification {
        val openIntent = Intent(this, ListenActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val contentIntent = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        val stopIntent = Intent(this, ListenService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(this, 1, stopIntent, piFlags)

        val name = state.childName.ifBlank { getString(R.string.childDevice) }
        val text = when {
            state.callState.status == CallStatus.ACTIVE ->
                getString(R.string.inCallWith, state.callState.peerName)
            state.callState.status == CallStatus.INCOMING_RINGING ->
                getString(R.string.incomingCallTitle, state.callState.peerName)
            state.isSpeakingToChild ->
                getString(R.string.talkToBabySpeaking)
            state.incomingSpeakers.isNotEmpty() -> {
                val babySpeakers = state.incomingSpeakers.values.filter {
                    it.mode == Protocol.INTERCOM_MODE_CHILD_SPEAK
                }
                if (babySpeakers.isNotEmpty()) {
                    getString(R.string.parentSpeakingToBaby, babySpeakers.joinToString(", ") { it.name })
                } else {
                    getString(R.string.parentIsTalking, state.incomingSpeakers.values.joinToString(", ") { it.name })
                }
            }
            state.status == Status.CONNECTING || state.status == Status.AUTHENTICATING ->
                getString(R.string.listenNotificationConnecting, name)
            state.status == Status.PIN_REQUIRED ->
                getString(R.string.pinRequiredStatus)
            state.status == Status.LISTENING -> {
                if (state.otherListeners.isNotEmpty()) {
                    val others = state.otherListeners.joinToString(", ") { it.name }
                    getString(R.string.listenNotificationAlso, name, others)
                } else {
                    getString(R.string.listenNotificationListening, name)
                }
            }
            state.status == Status.RECONNECTING ->
                getString(R.string.listenNotificationReconnecting, name)
            else ->
                getString(R.string.listenNotificationDisconnected, name)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.listening_notification)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(contentIntent)
            .addAction(0, getString(R.string.stop), stopPendingIntent)
            .build()
    }

    private fun updateNotification(state: ListenState) {
        try {
            notificationManager.notify(NOTIFICATION_ID, buildNotification(state))
        } catch (_: Exception) {
        }
    }

    // --- Power / Wi-Fi Locks & NetworkCallback ---

    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        if (wakeLock == null) {
            try {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ChildMonitor:ListenWakeLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to acquire WakeLock", e)
            }
        }
        if (wifiLock == null) {
            try {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "ChildMonitor:ListenWifiLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to acquire WifiLock", e)
            }
        }
    }

    private fun releaseLocks() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.i(TAG, "Network available; nudging reconnect if waiting")
                    synchronized(reconnectWakeLockObj) {
                        reconnectWakeLockObj.notifyAll()
                    }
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

    inner class ListenBinder : Binder() {
        val service: ListenService
            get() = this@ListenService
    }

    companion object {
        const val TAG = "ListenService"
        const val CHANNEL_ID = "ListenServiceChannel"
        const val CHANNEL_ALERTS_ID = "ListenIntercomAlerts"
        const val NOTIFICATION_ID = 902938409
        const val CALL_ALERT_NOTIFICATION_ID = 902938410
        const val ACTION_STOP = "de.rochefort.childmonitor.action.STOP_LISTEN"

        const val EXTRA_ADDRESS = "address"
        const val EXTRA_PORT = "port"
        const val EXTRA_NAME = "name"
        const val EXTRA_CHILD_ID = "child_id"

        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val READ_TIMEOUT_MS = 10_000
        private const val WATCHDOG_POLL_MS = 2_500L
        private const val AUDIO_STALL_TIMEOUT_MS = 7_000L
        private const val MAX_INITIAL_ATTEMPTS = 3
        private const val OUTAGE_ALARM_DELAY_MS = 3_500L
        private const val ALARM_REPEAT_INTERVAL_MS = 7_000L
        private const val CHILD_SPEAK_TARGET = "__CHILD_ROOM__"
        private const val HEADSET_SAFE_MAX_PERCENT = 65
        private const val MANUAL_LOWER_SNOOZE_MS = 25_000L
        private const val MANUAL_RESTORE_SNOOZE_MS = 10_000L
        private const val AUTO_RESTORE_QUIET_MS = 30_000L
    }
}
