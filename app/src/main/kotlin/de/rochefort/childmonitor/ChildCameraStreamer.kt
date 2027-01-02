/*
 * This file is part of Child Monitor Plus (v2.5).
 * Hardware H.264 (MediaCodec Surface-input) Camera2 streamer preserving full native
 * sensor aspect ratio up to 4K (3840x2160), capped <= 30 fps for low-light shutter
 * intake, with live exposure compensation and Wi-Fi auto-adaptive quality tiers.
 *
 * Child Monitor Plus is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Child Monitor Plus is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Child Monitor Plus. If not, see <http://www.gnu.org/licenses/>.
 */
package de.rochefort.childmonitor

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Display
import android.view.OrientationEventListener
import android.view.Surface
import androidx.core.content.ContextCompat
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class ChildCameraStreamer(
    context: Context,
    private val onPacket: (
        isConfig: Boolean,
        isKeyFrame: Boolean,
        isFront: Boolean,
        isHevc: Boolean,
        rotationDegrees: Int,
        width: Int,
        height: Int,
        presentationTimeUs: Long,
        data: ByteArray
    ) -> Unit,
    private val onStateChanged: (CameraStatus) -> Unit
) {
    data class CameraStatus(
        val active: Boolean,
        val facing: String,
        val requestedQuality: String,
        val activeResolution: String,
        val videoCodec: String,
        val availableQualities: List<Protocol.QualityOption>,
        val exposureMin: Int,
        val exposureMax: Int,
        val exposureCurrent: Int,
        val error: String? = null
    )

    private data class QualityTier(
        val id: String,
        val label: String,
        val size: Size,
        val avcBitrate: Int,
        val hevcBitrate: Int,
        val fps: Int
    )

    private val appContext = context.applicationContext
    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private val lock = Any()
    private val generation = AtomicInteger(0)
    private val running = AtomicBoolean(false)

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var encoder: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var encoderDrainThread: Thread? = null

    @Volatile
    var currentFacing: String = Protocol.CAMERA_BACK
        private set

    @Volatile
    var requestedQuality: String = Protocol.QUALITY_AUTO
        private set

    @Volatile
    private var activeTierIndex: Int = 0
    @Volatile
    private var availableTiers: List<QualityTier> = emptyList()

    @Volatile
    private var sensorOrientation: Int = 90
    @Volatile
    private var deviceCwOrientation: Int = 0
    @Volatile
    private var isFrontCamera: Boolean = false
    private var orientationListener: OrientationEventListener? = null
    @Volatile
    private var lowLightFpsRange: Range<Int>? = null
    @Volatile
    private var exposureMin: Int = 0
    @Volatile
    private var exposureMax: Int = 0
    @Volatile
    private var exposureCurrent: Int = 0
    @Volatile
    private var activeWidth: Int = 0
    @Volatile
    private var activeHeight: Int = 0
    @Volatile
    private var usingHevc: Boolean = false
    @Volatile
    private var preferHevcRequested: Boolean = false
    @Volatile
    private var latestConfigPayload: ByteArray? = null

    // Rear flashlight state (hardware torch when camera closed; CaptureRequest.FLASH_MODE_TORCH when rear camera live)
    private val rearFlashCameraId: String?
    private val rearFlashHwMaxLevel: Int
    @Volatile
    private var currentFlashLevel: Int = 0

    init {
        val (flashId, hwMax) = queryRearFlashHardware()
        rearFlashCameraId = flashId
        rearFlashHwMaxLevel = hwMax
        deviceCwOrientation = readInitialDisplayCwOrientation()
    }

    private fun readInitialDisplayCwOrientation(): Int {
        return try {
            val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val rot = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
            // Display.ROTATION_* is counter-clockwise; convert to clockwise matching OrientationEventListener
            when (rot) {
                Surface.ROTATION_90 -> 270
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 90
                else -> 0
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun computeUprightRotation(): Int {
        // Both SENSOR_ORIENTATION and OrientationEventListener use the device's natural orientation as 0 deg,
        // so this handles BOTH portrait-natural phones AND landscape-natural tablets automatically!
        return if (isFrontCamera) {
            (sensorOrientation - deviceCwOrientation + 360) % 360
        } else {
            (sensorOrientation + deviceCwOrientation) % 360
        }
    }

    private fun startOrientationTrackingLocked() {
        stopOrientationTrackingLocked()
        deviceCwOrientation = readInitialDisplayCwOrientation()
        try {
            val listener = object : OrientationEventListener(appContext, SensorManager.SENSOR_DELAY_NORMAL) {
                override fun onOrientationChanged(orientation: Int) {
                    if (orientation == ORIENTATION_UNKNOWN) return
                    val snapped = when {
                        orientation >= 335 || orientation < 25 -> 0
                        orientation in 65..115 -> 90
                        orientation in 155..205 -> 180
                        orientation in 245..295 -> 270
                        else -> return // Deadband hysteresis near 45 deg diagonals
                    }
                    if (snapped != deviceCwOrientation) {
                        deviceCwOrientation = snapped
                        Log.i(TAG, "Child orientation changed -> cw=${snapped}deg, uprightRot=${computeUprightRotation()}deg")
                    }
                }
            }
            if (listener.canDetectOrientation()) {
                listener.enable()
                orientationListener = listener
            }
        } catch (e: Exception) {
            Log.d(TAG, "OrientationEventListener unavailable: ${e.message}")
        }
    }

    private fun stopOrientationTrackingLocked() {
        try {
            orientationListener?.disable()
        } catch (_: Exception) {
        }
        orientationListener = null
    }

    // Auto-adaptive Wi-Fi quality metrics
    private var consecutiveSlowCount = 0
    private var consecutiveFastCount = 0
    private var lastAdaptMs = 0L

    fun isActive(): Boolean = running.get()

    fun getLatestConfigPayload(): ByteArray? = latestConfigPayload

    fun requestSyncFrame() {
        synchronized(lock) {
            val codec = encoder ?: return
            try {
                val params = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                }
                codec.setParameters(params)
            } catch (e: Exception) {
                Log.d(TAG, "requestSyncFrame skipped: ${e.message}")
            }
        }
    }

    fun hasCameraHardware(): Boolean {
        return try {
            cameraManager.cameraIdList.isNotEmpty()
        } catch (_: Exception) {
            false
        }
    }

    fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun hasRearFlashHardware(): Boolean = rearFlashCameraId != null

    fun getHardwareFlashMaxLevel(): Int = rearFlashHwMaxLevel

    fun getCurrentFlashLevel(): Int = currentFlashLevel

    fun getCurrentFlashMaxLevel(): Int {
        if (rearFlashCameraId == null) return 1
        return if (running.get()) {
            if (currentFacing == Protocol.CAMERA_BACK && liveFlashStrengthKey != null && rearFlashHwMaxLevel > 1) {
                rearFlashHwMaxLevel
            } else {
                1
            }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && rearFlashHwMaxLevel > 1) {
                rearFlashHwMaxLevel
            } else {
                1
            }
        }
    }

    fun setRearFlashLevel(requestedLevel: Int): Int {
        synchronized(lock) {
            val flashId = rearFlashCameraId ?: return 0
            val maxLvl = getCurrentFlashMaxLevel()
            val clamped = requestedLevel.coerceIn(0, maxLvl)

            if (running.get()) {
                if (currentFacing != Protocol.CAMERA_BACK) {
                    currentFlashLevel = 0
                    return 0
                }
                currentFlashLevel = clamped
                applyLiveCaptureSettingsLocked()
                return currentFlashLevel
            } else {
                currentFlashLevel = clamped
                applyExternalTorchLocked(flashId, clamped)
                return currentFlashLevel
            }
        }
    }

    fun turnOffRearFlash() {
        synchronized(lock) {
            currentFlashLevel = 0
            if (running.get()) {
                applyLiveCaptureSettingsLocked()
            } else {
                rearFlashCameraId?.let { applyExternalTorchLocked(it, 0) }
            }
        }
    }

    private fun applyExternalTorchLocked(cameraId: String, level: Int) {
        try {
            if (level <= 0) {
                cameraManager.setTorchMode(cameraId, false)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && rearFlashHwMaxLevel > 1) {
                cameraManager.turnOnTorchWithStrengthLevel(
                    cameraId,
                    level.coerceIn(1, rearFlashHwMaxLevel)
                )
            } else {
                cameraManager.setTorchMode(cameraId, true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Torch control warning (level=$level): ${e.message}")
            if (level > 0) currentFlashLevel = 0
        }
    }

    private fun queryRearFlashHardware(): Pair<String?, Int> {
        return try {
            for (id in cameraManager.cameraIdList) {
                val chars = cameraManager.getCameraCharacteristics(id)
                val lens = chars.get(CameraCharacteristics.LENS_FACING)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                if (lens == CameraCharacteristics.LENS_FACING_BACK && hasFlash) {
                    val maxLvl = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        (chars.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1).coerceAtLeast(1)
                    } else {
                        1
                    }
                    return id to maxLvl
                }
            }
            null to 1
        } catch (_: Exception) {
            null to 1
        }
    }

    fun getCurrentStatus(error: String? = null): CameraStatus {
        val tiers = availableTiers
        val activeRes = tiers.getOrNull(activeTierIndex)?.let {
            "${it.size.width}×${it.size.height}"
        }.orEmpty()
        val options = buildQualityOptions(tiers)
        return CameraStatus(
            active = running.get(),
            facing = currentFacing,
            requestedQuality = requestedQuality,
            activeResolution = activeRes,
            videoCodec = if (usingHevc) Protocol.VIDEO_CODEC_HEVC else Protocol.VIDEO_CODEC_AVC,
            availableQualities = options,
            exposureMin = exposureMin,
            exposureMax = exposureMax,
            exposureCurrent = exposureCurrent,
            error = error
        )
    }

    fun startOrUpdate(facing: String, quality: String, exposure: Int?, preferHevc: Boolean = false) {
        val normalizedFacing = if (facing == Protocol.CAMERA_FRONT) {
            Protocol.CAMERA_FRONT
        } else {
            Protocol.CAMERA_BACK
        }
        val normalizedQuality = quality.ifBlank { Protocol.QUALITY_AUTO }
        val wantHevc = preferHevc && CodecUtils.hasHardwareHevcEncoder()

        synchronized(lock) {
            if (!hasCameraPermission()) {
                onStateChanged(getCurrentStatus("Camera permission not granted on child device"))
                return
            }

            val codecChanged = running.get() && (wantHevc != preferHevcRequested)
            preferHevcRequested = wantHevc

            val alreadyRunningSameCamera = running.get() && normalizedFacing == currentFacing && !codecChanged
            if (alreadyRunningSameCamera) {
                if (exposure != null && exposureMin < exposureMax) {
                    val clamped = exposure.coerceIn(exposureMin, exposureMax)
                    if (clamped != exposureCurrent) {
                        exposureCurrent = clamped
                        applyLiveCaptureSettingsLocked()
                    }
                }
                if (normalizedQuality != requestedQuality) {
                    requestedQuality = normalizedQuality
                    val desiredIndex = resolveTargetTierIndex(availableTiers, normalizedQuality)
                    if (desiredIndex != activeTierIndex) {
                        reopenCameraLocked(normalizedFacing, normalizedQuality, autoTierOverride = null)
                        return
                    }
                }
                onStateChanged(getCurrentStatus())
                return
            }

            if (exposure != null) {
                exposureCurrent = exposure
            } else if (normalizedFacing != currentFacing) {
                exposureCurrent = 0
            }
            reopenCameraLocked(normalizedFacing, normalizedQuality, autoTierOverride = null)
        }
    }

    fun reportNetworkHealth(sendDurationMs: Long, droppedFrame: Boolean) {
        if (!running.get() || requestedQuality != Protocol.QUALITY_AUTO) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastAdaptMs < ADAPT_COOLDOWN_MS) return

        val tiers = availableTiers
        if (tiers.size <= 1) return

        if (droppedFrame || sendDurationMs > SLOW_FRAME_MS) {
            consecutiveSlowCount++
            consecutiveFastCount = 0
            if (consecutiveSlowCount >= 4 && activeTierIndex > 0) {
                consecutiveSlowCount = 0
                lastAdaptMs = now
                val lowerIdx = activeTierIndex - 1
                Log.i(TAG, "Auto quality stepping down -> ${tiers[lowerIdx].label}")
                synchronized(lock) {
                    if (running.get() && requestedQuality == Protocol.QUALITY_AUTO) {
                        reopenCameraLocked(currentFacing, Protocol.QUALITY_AUTO, autoTierOverride = lowerIdx)
                    }
                }
            }
        } else if (sendDurationMs < FAST_FRAME_MS) {
            consecutiveFastCount++
            consecutiveSlowCount = 0
            if (consecutiveFastCount >= 45 && activeTierIndex < tiers.lastIndex) {
                consecutiveFastCount = 0
                lastAdaptMs = now
                val higherIdx = activeTierIndex + 1
                Log.i(TAG, "Auto quality stepping up -> ${tiers[higherIdx].label}")
                synchronized(lock) {
                    if (running.get() && requestedQuality == Protocol.QUALITY_AUTO) {
                        reopenCameraLocked(currentFacing, Protocol.QUALITY_AUTO, autoTierOverride = higherIdx)
                    }
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            generation.incrementAndGet()
            running.set(false)
            latestConfigPayload = null
            closeResourcesLocked()
            // If rear flash was explicitly left on (e.g. Keep On / remaining 30s timer), hand it cleanly back to Torch mode
            if (currentFlashLevel > 0) {
                rearFlashCameraId?.let { applyExternalTorchLocked(it, currentFlashLevel) }
            }
        }
        onStateChanged(getCurrentStatus())
    }

    @SuppressLint("MissingPermission")
    private fun reopenCameraLocked(facing: String, quality: String, autoTierOverride: Int?) {
        val gen = generation.incrementAndGet()
        closeResourcesLocked()
        latestConfigPayload = null

        val selection = selectCameraAndTiers(facing)
        if (selection == null) {
            running.set(false)
            onStateChanged(getCurrentStatus("No camera available on child device"))
            return
        }

        currentFacing = selection.resolvedFacing
        isFrontCamera = selection.resolvedFacing == Protocol.CAMERA_FRONT
        if (isFrontCamera && currentFlashLevel > 0) {
            currentFlashLevel = 0
            rearFlashCameraId?.let { applyExternalTorchLocked(it, 0) }
        } else if (!isFrontCamera && currentFlashLevel > 0) {
            val liveMax = if (liveFlashStrengthKey != null && rearFlashHwMaxLevel > 1) rearFlashHwMaxLevel else 1
            currentFlashLevel = currentFlashLevel.coerceIn(1, liveMax)
        }
        sensorOrientation = selection.sensorOrientation
        lowLightFpsRange = selection.lowLightFpsRange
        exposureMin = selection.exposureMin
        exposureMax = selection.exposureMax
        exposureCurrent = exposureCurrent.coerceIn(exposureMin, exposureMax)
        availableTiers = selection.tiers
        requestedQuality = quality

        activeTierIndex = when {
            autoTierOverride != null -> autoTierOverride.coerceIn(0, selection.tiers.lastIndex)
            quality == Protocol.QUALITY_AUTO -> selection.tiers.lastIndex // Start at highest available (up to 4K!)
            else -> resolveTargetTierIndex(selection.tiers, quality)
        }
        consecutiveSlowCount = 0
        consecutiveFastCount = 0
        lastAdaptMs = SystemClock.elapsedRealtime()

        val chosenTier = selection.tiers[activeTierIndex]
        activeWidth = chosenTier.size.width
        activeHeight = chosenTier.size.height

        val thread = HandlerThread("ChildCameraThread").apply { start() }
        val handler = Handler(thread.looper)
        cameraThread = thread
        cameraHandler = handler

        val startedEncoder = startVideoEncoderLocked(gen, chosenTier, wantHevc = preferHevcRequested)
        if (!startedEncoder) {
            // Fallback to lower tier if hardware encoder rejected 4K/max tier
            if (activeTierIndex > 0) {
                val fallbackIdx = activeTierIndex - 1
                Log.w(TAG, "Hardware encoder rejected ${chosenTier.label}; retrying ${selection.tiers[fallbackIdx].label}")
                reopenCameraLocked(facing, quality, autoTierOverride = fallbackIdx)
                return
            }
            closeResourcesLocked()
            running.set(false)
            onStateChanged(getCurrentStatus("Hardware video encoder unavailable"))
            return
        }

        running.set(true)
        startOrientationTrackingLocked()
        onStateChanged(getCurrentStatus())

        Log.i(
            TAG,
            "Opening ${if (usingHevc) "HEVC" else "H.264"} camera id=${selection.cameraId} facing=$currentFacing " +
                "tier=${chosenTier.label} bitrate=${if (usingHevc) chosenTier.hevcBitrate else chosenTier.avcBitrate} " +
                "fps=${chosenTier.fps} aeFps=$lowLightFpsRange rot=$sensorOrientation ev=$exposureCurrent ($exposureMin..$exposureMax)"
        )

        try {
            cameraManager.openCamera(
                selection.cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        synchronized(lock) {
                            if (generation.get() != gen || !running.get()) {
                                try { camera.close() } catch (_: Exception) {}
                                return
                            }
                            cameraDevice = camera
                            createCaptureSessionLocked(gen, camera)
                        }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        Log.w(TAG, "Camera disconnected")
                        synchronized(lock) {
                            try { camera.close() } catch (_: Exception) {}
                            if (cameraDevice === camera) {
                                cameraDevice = null
                                running.set(false)
                            }
                        }
                        onStateChanged(getCurrentStatus("Camera disconnected"))
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.e(TAG, "Camera error code=$error")
                        synchronized(lock) {
                            try { camera.close() } catch (_: Exception) {}
                            if (cameraDevice === camera) {
                                cameraDevice = null
                                running.set(false)
                            }
                        }
                        onStateChanged(getCurrentStatus("Camera error ($error)"))
                    }
                },
                handler
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open camera", e)
            closeResourcesLocked()
            running.set(false)
            onStateChanged(getCurrentStatus("Failed to open camera: ${e.message}"))
        }
    }

    private fun startVideoEncoderLocked(gen: Int, tier: QualityTier, wantHevc: Boolean): Boolean {
        // Try hardware HEVC first when negotiated, then fall back seamlessly to hardware H.264
        if (wantHevc) {
            val hwHevc = CodecUtils.findHardwareVideoEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC)
            val hevcSupportsSize = hwHevc?.capabilities?.videoCapabilities?.isSizeSupported(
                tier.size.width,
                tier.size.height
            ) == true
            if (hwHevc != null && hevcSupportsSize) {
                if (configureAndStartEncoderLocked(
                        gen = gen,
                        tier = tier,
                        mime = MediaFormat.MIMETYPE_VIDEO_HEVC,
                        codecName = hwHevc.name,
                        bitrate = tier.hevcBitrate,
                        isHevc = true
                    )
                ) {
                    return true
                }
                Log.w(TAG, "Hardware HEVC failed for ${tier.size}, falling back to H.264")
            }
        }

        val avcMatch = CodecUtils.findBestVideoEncoder(MediaFormat.MIMETYPE_VIDEO_AVC)
        return configureAndStartEncoderLocked(
            gen = gen,
            tier = tier,
            mime = MediaFormat.MIMETYPE_VIDEO_AVC,
            codecName = avcMatch?.name,
            bitrate = tier.avcBitrate,
            isHevc = false
        )
    }

    private fun configureAndStartEncoderLocked(
        gen: Int,
        tier: QualityTier,
        mime: String,
        codecName: String?,
        bitrate: Int,
        isHevc: Boolean
    ): Boolean {
        var codec: MediaCodec? = null
        var surface: Surface? = null
        try {
            val format = MediaFormat.createVideoFormat(
                mime,
                tier.size.width,
                tier.size.height
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, tier.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                )
            }

            codec = if (!codecName.isNullOrBlank()) {
                MediaCodec.createByCodecName(codecName)
            } else {
                MediaCodec.createEncoderByType(mime)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
            codec.start()

            encoder = codec
            encoderSurface = surface
            usingHevc = isHevc

            val activeCodec = codec
            val w = tier.size.width
            val h = tier.size.height
            val drainThread = Thread({
                drainEncoderLoop(gen, activeCodec, w, h, isHevc)
            }, "ChildVideoDrainThread").apply {
                isDaemon = true
                start()
            }
            encoderDrainThread = drainThread
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to configure $mime encoder for ${tier.size}", e)
            try { surface?.release() } catch (_: Exception) {}
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            return false
        }
    }

    private fun drainEncoderLoop(gen: Int, codec: MediaCodec, width: Int, height: Int, isHevc: Boolean) {
        val info = MediaCodec.BufferInfo()
        try {
            while (generation.get() == gen && running.get() && !Thread.currentThread().isInterrupted) {
                val outIdx = codec.dequeueOutputBuffer(info, 25_000L)
                if (outIdx >= 0) {
                    val buf = codec.getOutputBuffer(outIdx)
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        buf.get(bytes)

                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        val ptsUs = if (info.presentationTimeUs > 0) {
                            info.presentationTimeUs
                        } else {
                            SystemClock.elapsedRealtimeNanos() / 1000L
                        }

                        val uprightRot = computeUprightRotation()
                        if (isConfig) {
                            latestConfigPayload = Protocol.encodeH264Packet(
                                isConfig = true,
                                isKeyFrame = false,
                                isFront = isFrontCamera,
                                isHevc = isHevc,
                                rotationDegrees = uprightRot,
                                width = width,
                                height = height,
                                presentationTimeUs = 0L,
                                data = bytes
                            )
                        }

                        onPacket(
                            isConfig,
                            isKey,
                            isFrontCamera,
                            isHevc,
                            uprightRot,
                            width,
                            height,
                            ptsUs,
                            bytes
                        )
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    Log.d(TAG, "${if (isHevc) "HEVC" else "H.264"} encoder output format: ${codec.outputFormat}")
                }
            }
        } catch (e: Exception) {
            if (generation.get() == gen && running.get()) {
                Log.w(TAG, "Video encoder drain ended: ${e.message}")
            }
        }
    }

    private fun createCaptureSessionLocked(gen: Int, camera: CameraDevice) {
        val surface = encoderSurface ?: return
        val handler = cameraHandler ?: return

        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                synchronized(lock) {
                    if (generation.get() != gen || !running.get()) {
                        try { session.close() } catch (_: Exception) {}
                        return
                    }
                    captureSession = session
                    applyLiveCaptureSettingsLocked()
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                Log.e(TAG, "CameraCaptureSession configuration failed")
                synchronized(lock) {
                    running.set(false)
                }
                onStateChanged(getCurrentStatus("Failed to configure camera stream"))
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val outputConfig = OutputConfiguration(surface)
                val executor = Executor { cmd -> handler.post(cmd) }
                val sessionConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(outputConfig),
                    executor,
                    stateCallback
                )
                camera.createCaptureSession(sessionConfig)
            } else {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(listOf(surface), stateCallback, handler)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error creating capture session", e)
            running.set(false)
            onStateChanged(getCurrentStatus("Camera session error: ${e.message}"))
        }
    }

    private fun applyLiveCaptureSettingsLocked() {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val surface = encoderSurface ?: return
        val handler = cameraHandler ?: return
        try {
            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                lowLightFpsRange?.let { range ->
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
                }
                if (exposureMin < exposureMax) {
                    set(
                        CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                        exposureCurrent.coerceIn(exposureMin, exposureMax)
                    )
                }
                if (currentFacing == Protocol.CAMERA_BACK && currentFlashLevel > 0) {
                    set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                    val strengthKey = liveFlashStrengthKey
                    if (strengthKey != null && rearFlashHwMaxLevel > 1) {
                        set(strengthKey, currentFlashLevel.coerceIn(1, rearFlashHwMaxLevel))
                    }
                } else {
                    set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                }
            }
            session.setRepeatingRequest(req.build(), null, handler)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update repeating capture request", e)
        }
    }

    private fun closeResourcesLocked() {
        stopOrientationTrackingLocked()
        try { captureSession?.stopRepeating() } catch (_: Exception) {}
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null

        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null

        val drain = encoderDrainThread
        encoderDrainThread = null
        drain?.interrupt()

        try { encoder?.signalEndOfInputStream() } catch (_: Exception) {}
        try { encoder?.stop() } catch (_: Exception) {}
        try { encoder?.release() } catch (_: Exception) {}
        encoder = null

        try { encoderSurface?.release() } catch (_: Exception) {}
        encoderSurface = null

        try { cameraThread?.quitSafely() } catch (_: Exception) {}
        cameraThread = null
        cameraHandler = null
    }

    private data class CameraSelection(
        val cameraId: String,
        val resolvedFacing: String,
        val sensorOrientation: Int,
        val tiers: List<QualityTier>,
        val lowLightFpsRange: Range<Int>?,
        val exposureMin: Int,
        val exposureMax: Int
    )

    private fun findAvcVideoCapabilities(): MediaCodecInfo.VideoCapabilities? {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val hardwareFirst = list.codecInfos
                .filter { it.isEncoder }
                .sortedBy { info ->
                    val name = info.name.lowercase()
                    if (name.startsWith("omx.google.") || name.startsWith("c2.android.")) 1 else 0
                }
            for (info in hardwareFirst) {
                if (info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) {
                    val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    if (caps?.videoCapabilities != null) {
                        return caps.videoCapabilities
                    }
                }
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "Could not query AVC VideoCapabilities: ${e.message}")
            null
        }
    }

    private fun selectCameraAndTiers(preferredFacing: String): CameraSelection? {
        val ids = try {
            cameraManager.cameraIdList
        } catch (_: Exception) {
            return null
        }
        if (ids.isEmpty()) return null

        val wantedLens = if (preferredFacing == Protocol.CAMERA_FRONT) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }

        var chosenId: String? = null
        var chosenFacing = preferredFacing
        for (id in ids) {
            val chars = cameraManager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == wantedLens) {
                chosenId = id
                break
            }
        }
        if (chosenId == null) {
            chosenId = ids.first()
            val chars = cameraManager.getCameraCharacteristics(chosenId)
            chosenFacing = if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT) {
                Protocol.CAMERA_FRONT
            } else {
                Protocol.CAMERA_BACK
            }
        }

        val resolvedId = chosenId ?: return null
        val chars = cameraManager.getCameraCharacteristics(resolvedId)
        val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

        val compRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val evMin = compRange?.lower ?: 0
        val evMax = compRange?.upper ?: 0

        // Strictly cap AE FPS <= 30 fps for better low-light shutter intake; prefer wide low-light range (e.g. [7, 30] or [10, 30])
        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        val cappedRanges = fpsRanges?.filter { it.upper <= MAX_FPS }.orEmpty()
        val lowLightFps = cappedRanges
            .filter { it.lower <= 15 }
            .minWithOrNull(compareBy<Range<Int>> { it.lower }.thenByDescending { it.upper })
            ?: cappedRanges.minWithOrNull(compareBy<Range<Int>> { it.lower }.thenByDescending { it.upper })

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val rawSizes = (
            map.getOutputSizes(MediaCodec::class.java)?.toList()
                ?: map.getOutputSizes(SurfaceTexture::class.java)?.toList()
            ).orEmpty()
        if (rawSizes.isEmpty()) return null

        val videoCaps = findAvcVideoCapabilities()
        val encoderCompatibleSizes = rawSizes.filter { size ->
            size.width in 320..3840 &&
                size.height in 180..2160 &&
                size.width % 2 == 0 &&
                size.height % 2 == 0 &&
                (videoCaps == null || videoCaps.isSizeSupported(size.width, size.height))
        }.ifEmpty {
            rawSizes.filter { it.width in 320..1920 && it.height in 180..1080 }
        }.ifEmpty {
            listOf(rawSizes.minByOrNull { it.width * it.height }!!)
        }

        // Preserve the sensor's native wide/full aspect ratio so wide tablet cameras are NEVER cropped!
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val sensorRatio = if (activeArray != null && activeArray.height() > 0) {
            activeArray.width().toFloat() / activeArray.height().toFloat()
        } else {
            val largest = encoderCompatibleSizes.maxByOrNull { it.width * it.height }!!
            largest.width.toFloat() / largest.height.toFloat()
        }

        val usableSizes = encoderCompatibleSizes.filter { size ->
            if (size.height <= 0) return@filter false
            val ratio = size.width.toFloat() / size.height.toFloat()
            abs(ratio - sensorRatio) <= 0.15f
        }.ifEmpty { encoderCompatibleSizes }
            .sortedBy { it.width * it.height }

        fun closestToWidth(targetW: Int): Size {
            return usableSizes.minByOrNull { abs(it.width - targetW) }!!
        }

        val lowSize = closestToWidth(640)
        val medSize = closestToWidth(1280)
        val highSize = closestToWidth(1920)
        val maxSize = usableSizes.last()

        val maxLabelPrefix = when {
            maxSize.width >= 3000 -> "4K"
            maxSize.width >= 2200 -> "2K"
            else -> "Max"
        }
        val maxAvcBitrate = when {
            maxSize.width >= 3000 -> 7_500_000
            maxSize.width >= 2200 -> 5_000_000
            else -> 3_500_000
        }
        val maxHevcBitrate = when {
            maxSize.width >= 3000 -> 4_800_000
            maxSize.width >= 2200 -> 3_200_000
            else -> 2_200_000
        }

        val rawCandidates = listOf(
            QualityTier(Protocol.QUALITY_LOW, "Low (${lowSize.width}×${lowSize.height})", lowSize, 550_000, 360_000, 15),
            QualityTier(Protocol.QUALITY_MEDIUM, "Medium (${medSize.width}×${medSize.height})", medSize, 1_600_000, 1_000_000, 24),
            QualityTier(Protocol.QUALITY_HIGH, "High (${highSize.width}×${highSize.height})", highSize, 3_200_000, 2_000_000, MAX_FPS),
            QualityTier(Protocol.QUALITY_MAX, "$maxLabelPrefix (${maxSize.width}×${maxSize.height})", maxSize, maxAvcBitrate, maxHevcBitrate, MAX_FPS)
        )

        val seenSizes = LinkedHashMap<String, QualityTier>()
        for (tier in rawCandidates) {
            val key = "${tier.size.width}x${tier.size.height}"
            seenSizes[key] = tier
        }
        val dedupedTiers = seenSizes.values.sortedBy { it.size.width * it.size.height }

        return CameraSelection(
            cameraId = resolvedId,
            resolvedFacing = chosenFacing,
            sensorOrientation = orientation,
            tiers = dedupedTiers,
            lowLightFpsRange = lowLightFps,
            exposureMin = evMin,
            exposureMax = evMax
        )
    }

    private fun resolveTargetTierIndex(tiers: List<QualityTier>, qualityId: String): Int {
        if (tiers.isEmpty()) return 0
        if (qualityId == Protocol.QUALITY_AUTO || qualityId == Protocol.QUALITY_MAX) {
            return tiers.lastIndex
        }
        val exact = tiers.indexOfFirst { it.id == qualityId }
        if (exact >= 0) return exact
        return when (qualityId) {
            Protocol.QUALITY_LOW -> 0
            Protocol.QUALITY_MEDIUM -> (tiers.size / 2).coerceIn(0, tiers.lastIndex)
            else -> tiers.lastIndex
        }
    }

    private fun buildQualityOptions(tiers: List<QualityTier>): List<Protocol.QualityOption> {
        val list = ArrayList<Protocol.QualityOption>(tiers.size + 1)
        list.add(Protocol.QualityOption(Protocol.QUALITY_AUTO, "Auto (Best)"))
        for (tier in tiers) {
            list.add(Protocol.QualityOption(tier.id, tier.label))
        }
        return list
    }

    companion object {
        private const val TAG = "ChildCameraStreamer"
        private const val MAX_FPS = 30
        private const val SLOW_FRAME_MS = 180L
        private const val FAST_FRAME_MS = 40L
        private const val ADAPT_COOLDOWN_MS = 4_000L

        @Suppress("UNCHECKED_CAST")
        private val liveFlashStrengthKey: CaptureRequest.Key<Int>? by lazy {
            try {
                CaptureRequest::class.java.getField("FLASH_STRENGTH_LEVEL").get(null) as? CaptureRequest.Key<Int>
            } catch (_: Exception) {
                null
            }
        }
    }
}
