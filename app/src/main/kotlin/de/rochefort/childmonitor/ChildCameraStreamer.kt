/*
 * This file is part of Child Monitor Plus (v2.4).
 * Headless Camera2 MJPEG streamer with native sensor aspect-ratio preservation
 * (no squarish cropping on wide tablet/phone cameras), selectable & auto-adaptive
 * resolution tiers up to Full HD, and live hardware exposure compensation for dark rooms.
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
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class ChildCameraStreamer(
    context: Context,
    private val onFrame: (rotationDegrees: Int, isFront: Boolean, jpegBytes: ByteArray) -> Unit,
    private val onStateChanged: (CameraStatus) -> Unit
) {
    data class CameraStatus(
        val active: Boolean,
        val facing: String,
        val requestedQuality: String,
        val activeResolution: String,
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
        val jpegQuality: Int,
        val frameIntervalMs: Long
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
    private var imageReader: ImageReader? = null
    private var currentSurface: android.view.Surface? = null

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
    private var isFrontCamera: Boolean = false
    @Volatile
    private var lowLightFpsRange: Range<Int>? = null
    @Volatile
    private var exposureMin: Int = 0
    @Volatile
    private var exposureMax: Int = 0
    @Volatile
    private var exposureCurrent: Int = 0
    @Volatile
    private var lastFrameEncodedMs: Long = 0L

    // Auto-adaptive quality metrics
    private var consecutiveSlowCount = 0
    private var fastStreakStartMs = 0L
    private var lastAdaptSwitchMs = 0L

    fun isActive(): Boolean = running.get()

    fun getCurrentStatus(error: String? = null): CameraStatus {
        val tiers = availableTiers
        val activeSize = tiers.getOrNull(activeTierIndex)?.size
        val resText = if (activeSize != null) "${activeSize.width}×${activeSize.height}" else ""
        val options = buildList {
            add(Protocol.QualityOption(Protocol.QUALITY_AUTO, "Auto (Best)"))
            for (t in tiers.reversed()) {
                add(Protocol.QualityOption(t.id, t.label))
            }
        }
        return CameraStatus(
            active = running.get(),
            facing = currentFacing,
            requestedQuality = requestedQuality,
            activeResolution = resText,
            availableQualities = options,
            exposureMin = exposureMin,
            exposureMax = exposureMax,
            exposureCurrent = exposureCurrent,
            error = error
        )
    }

    fun hasCameraHardware(): Boolean {
        return try {
            cameraManager.cameraIdList.isNotEmpty()
        } catch (_: Exception) {
            false
        }
    }

    fun startOrUpdate(requestedFacing: String, quality: String, exposure: Int?) {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            onStateChanged(getCurrentStatus("Camera permission not granted on child device"))
            return
        }

        val normFacing = if (requestedFacing == Protocol.CAMERA_FRONT) {
            Protocol.CAMERA_FRONT
        } else {
            Protocol.CAMERA_BACK
        }
        val normQuality = when (quality) {
            Protocol.QUALITY_LOW,
            Protocol.QUALITY_MEDIUM,
            Protocol.QUALITY_HIGH,
            Protocol.QUALITY_MAX -> quality
            else -> Protocol.QUALITY_AUTO
        }

        synchronized(lock) {
            val sameCamera = running.get() && currentFacing == normFacing && cameraDevice != null
            val qualityChanged = requestedQuality != normQuality
            requestedQuality = normQuality

            // If only exposure changed on an already-running camera, apply live without reopening!
            if (sameCamera && !qualityChanged) {
                if (exposure != null) {
                    val clamped = exposure.coerceIn(exposureMin, exposureMax)
                    if (clamped != exposureCurrent) {
                        exposureCurrent = clamped
                        applyLiveCaptureSettingsLocked()
                        onStateChanged(getCurrentStatus())
                    }
                }
                return
            }

            if (exposure != null) {
                exposureCurrent = exposure
            } else if (!sameCamera) {
                // Reset exposure to 0 when switching lenses since front/back sensors have different ranges
                exposureCurrent = 0
            }

            // Reopen camera with the requested facing & quality tier
            reopenCameraLocked(normFacing, normQuality, autoTierOverride = null)
        }
    }

    /**
     * Called by MonitorService after sending video frames so Auto mode adapts smoothly
     * to Wi-Fi link speed (aiming for maximum crispness when Wi-Fi is fast).
     */
    fun reportNetworkHealth(sendDurationMs: Long, droppedFrame: Boolean) {
        if (!running.get() || requestedQuality != Protocol.QUALITY_AUTO) return
        val tiers = availableTiers
        if (tiers.size <= 1) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastAdaptSwitchMs < ADAPT_COOLDOWN_MS) return

        val slow = droppedFrame || sendDurationMs > SLOW_SEND_MS
        if (slow) {
            fastStreakStartMs = 0L
            consecutiveSlowCount++
            if (consecutiveSlowCount >= 4 && activeTierIndex > 0) {
                consecutiveSlowCount = 0
                lastAdaptSwitchMs = now
                val lowerIdx = activeTierIndex - 1
                Log.i(TAG, "Auto-quality stepping down to ${tiers[lowerIdx].label} (sendMs=$sendDurationMs)")
                synchronized(lock) {
                    if (running.get() && requestedQuality == Protocol.QUALITY_AUTO) {
                        reopenCameraLocked(currentFacing, Protocol.QUALITY_AUTO, autoTierOverride = lowerIdx)
                    }
                }
            }
        } else if (sendDurationMs < FAST_SEND_MS) {
            consecutiveSlowCount = 0
            if (fastStreakStartMs == 0L) {
                fastStreakStartMs = now
            } else if (now - fastStreakStartMs >= STEP_UP_STABLE_MS && activeTierIndex < tiers.lastIndex) {
                fastStreakStartMs = now
                lastAdaptSwitchMs = now
                val higherIdx = activeTierIndex + 1
                Log.i(TAG, "Auto-quality stepping up to ${tiers[higherIdx].label}")
                synchronized(lock) {
                    if (running.get() && requestedQuality == Protocol.QUALITY_AUTO) {
                        reopenCameraLocked(currentFacing, Protocol.QUALITY_AUTO, autoTierOverride = higherIdx)
                    }
                }
            }
        }
    }

    fun stop() {
        val wasRunning = running.getAndSet(false)
        synchronized(lock) {
            generation.incrementAndGet()
            closeCameraLocked()
        }
        if (wasRunning) {
            onStateChanged(getCurrentStatus())
        }
    }

    private fun reopenCameraLocked(normFacing: String, normQuality: String, autoTierOverride: Int?) {
        closeCameraLocked()
        val gen = generation.incrementAndGet()
        running.set(true)
        currentFacing = normFacing
        requestedQuality = normQuality
        consecutiveSlowCount = 0
        fastStreakStartMs = 0L

        val thread = HandlerThread("ChildCameraThread").apply { start() }
        val handler = Handler(thread.looper)
        cameraThread = thread
        cameraHandler = handler

        handler.post {
            openCameraOnThread(gen, normFacing, normQuality, autoTierOverride, handler)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraOnThread(
        gen: Int,
        requestedFacing: String,
        qualityMode: String,
        autoTierOverride: Int?,
        handler: Handler
    ) {
        if (generation.get() != gen || !running.get()) return
        try {
            val selection = selectCameraAndTiers(requestedFacing)
            if (selection == null) {
                failAndStop(gen, "No camera available on child device")
                return
            }

            currentFacing = selection.actualFacing
            sensorOrientation = selection.sensorOrientation
            isFrontCamera = (selection.actualFacing == Protocol.CAMERA_FRONT)
            exposureMin = selection.exposureMin
            exposureMax = selection.exposureMax
            exposureCurrent = exposureCurrent.coerceIn(exposureMin, exposureMax)
            lowLightFpsRange = selection.lowLightFpsRange
            availableTiers = selection.tiers

            val tierIdx = when {
                autoTierOverride != null -> autoTierOverride.coerceIn(0, selection.tiers.lastIndex)
                qualityMode == Protocol.QUALITY_AUTO -> selection.tiers.lastIndex // Start at max available quality!
                else -> {
                    val exact = selection.tiers.indexOfFirst { it.id == qualityMode }
                    if (exact >= 0) exact else selection.tiers.lastIndex
                }
            }
            activeTierIndex = tierIdx
            val chosenTier = selection.tiers[tierIdx]
            val size = chosenTier.size

            val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
            reader.setOnImageAvailableListener({ r ->
                val img = try {
                    r.acquireLatestImage()
                } catch (_: Exception) {
                    null
                } ?: return@setOnImageAvailableListener

                try {
                    if (generation.get() != gen || !running.get()) return@setOnImageAvailableListener
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastFrameEncodedMs < chosenTier.frameIntervalMs) {
                        return@setOnImageAvailableListener
                    }
                    lastFrameEncodedMs = now
                    val jpeg = encodeImageToJpeg(img, chosenTier.jpegQuality)
                    if (jpeg != null && jpeg.size <= MAX_JPEG_BYTES) {
                        onFrame(sensorOrientation, isFrontCamera, jpeg)
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Frame encode skipped: ${e.message}")
                } finally {
                    try { img.close() } catch (_: Exception) {}
                }
            }, handler)

            synchronized(lock) {
                if (generation.get() != gen || !running.get()) {
                    reader.close()
                    return
                }
                imageReader = reader
                currentSurface = reader.surface
            }

            cameraManager.openCamera(selection.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    synchronized(lock) {
                        if (generation.get() != gen || !running.get()) {
                            camera.close()
                            return
                        }
                        cameraDevice = camera
                    }
                    createSession(gen, camera, reader, handler)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    Log.w(TAG, "Camera disconnected")
                    camera.close()
                    if (generation.get() == gen) {
                        failAndStop(gen, "Camera disconnected")
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    Log.e(TAG, "Camera error: $error")
                    camera.close()
                    if (generation.get() == gen) {
                        failAndStop(gen, "Camera error ($error)")
                    }
                }
            }, handler)
        } catch (e: SecurityException) {
            Log.e(TAG, "Camera permission/FGS error", e)
            failAndStop(gen, "Camera blocked by Android background policy; keep Remote Camera enabled on child device")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open camera", e)
            failAndStop(gen, e.message ?: "Failed to open camera")
        }
    }

    private fun createSession(
        gen: Int,
        camera: CameraDevice,
        reader: ImageReader,
        handler: Handler
    ) {
        val surface = reader.surface
        val sessionCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                synchronized(lock) {
                    if (generation.get() != gen || !running.get()) {
                        try { session.close() } catch (_: Exception) {}
                        return
                    }
                    captureSession = session
                    applyLiveCaptureSettingsLocked()
                }
                val tier = availableTiers.getOrNull(activeTierIndex)
                Log.i(TAG, "Camera streaming started (facing=$currentFacing, size=${tier?.size}, rot=$sensorOrientation, ev=$exposureCurrent)")
                onStateChanged(getCurrentStatus())
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                Log.e(TAG, "Camera capture session configuration failed")
                failAndStop(gen, "Camera session configuration failed")
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(surface)),
                    Executor { cmd -> handler.post(cmd) },
                    sessionCallback
                )
                camera.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(listOf(surface), sessionCallback, handler)
            }
        } catch (e: Exception) {
            Log.e(TAG, "createCaptureSession failed", e)
            failAndStop(gen, e.message ?: "Failed to start camera session")
        }
    }

    private fun applyLiveCaptureSettingsLocked() {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val surface = currentSurface ?: return
        val handler = cameraHandler ?: return
        try {
            val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                if (exposureMin < exposureMax) {
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, exposureCurrent.coerceIn(exposureMin, exposureMax))
                }
                lowLightFpsRange?.let { range ->
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
                }
            }
            session.setRepeatingRequest(reqBuilder.build(), null, handler)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to apply live capture settings: ${e.message}")
        }
    }

    private fun failAndStop(gen: Int, error: String) {
        synchronized(lock) {
            if (generation.get() != gen) return
            running.set(false)
            closeCameraLocked()
        }
        onStateChanged(getCurrentStatus(error))
    }

    private fun closeCameraLocked() {
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        currentSurface = null
        cameraHandler?.removeCallbacksAndMessages(null)
        cameraHandler = null
        try { cameraThread?.quitSafely() } catch (_: Exception) {}
        cameraThread = null
    }

    private data class CameraSelection(
        val cameraId: String,
        val actualFacing: String,
        val sensorOrientation: Int,
        val exposureMin: Int,
        val exposureMax: Int,
        val lowLightFpsRange: Range<Int>?,
        val tiers: List<QualityTier>
    )

    private fun selectCameraAndTiers(requestedFacing: String): CameraSelection? {
        val wantLens = if (requestedFacing == Protocol.CAMERA_FRONT) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }

        val ids = cameraManager.cameraIdList
        if (ids.isEmpty()) return null

        var chosenId: String? = null
        var chosenChars: CameraCharacteristics? = null
        for (id in ids) {
            val chars = cameraManager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == wantLens) {
                chosenId = id
                chosenChars = chars
                break
            }
        }
        if (chosenId == null) {
            chosenId = ids[0]
            chosenChars = cameraManager.getCameraCharacteristics(chosenId)
        }

        val resolvedId = chosenId ?: return null
        val chars = chosenChars ?: return null
        val actualLens = chars.get(CameraCharacteristics.LENS_FACING)
        val actualFacing = if (actualLens == CameraCharacteristics.LENS_FACING_FRONT) {
            Protocol.CAMERA_FRONT
        } else {
            Protocol.CAMERA_BACK
        }
        val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

        val aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val expMin = aeRange?.lower ?: 0
        val expMax = aeRange?.upper ?: 0

        // Choose an FPS range with a low minimum bound so dark rooms allow longer shutter exposures!
        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        val lowLightFps = fpsRanges
            ?.filter { it.lower <= 15 && it.upper <= 30 }
            ?.minWithOrNull(compareBy<Range<Int>> { it.lower }.thenBy { it.upper })

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val allSizes = map.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
        if (allSizes.isEmpty()) return null

        // Preserve the sensor's native wide/full aspect ratio so wide tablet cameras are NEVER cropped!
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val sensorRatio = if (activeArray != null && activeArray.height() > 0) {
            activeArray.width().toFloat() / activeArray.height().toFloat()
        } else {
            val largest = allSizes.maxByOrNull { it.width * it.height }!!
            largest.width.toFloat() / largest.height().toFloat()
        }

        val nativeAspectSizes = allSizes.filter { size ->
            if (size.height <= 0) return@filter false
            val ratio = size.width.toFloat() / size.height.toFloat()
            abs(ratio - sensorRatio) <= 0.12f
        }.ifEmpty { allSizes }

        val usableSizes = nativeAspectSizes
            .filter { it.width in 320..1920 && it.height in 180..1440 }
            .sortedBy { it.width * it.height }
            .ifEmpty { listOf(allSizes.minByOrNull { it.width * it.height }!!) }

        fun closestToWidth(targetW: Int): Size {
            return usableSizes.minByOrNull { abs(it.width - targetW) }!!
        }

        val lowSize = closestToWidth(640)
        val medSize = closestToWidth(1024)
        val highSize = closestToWidth(1280)
        val maxSize = usableSizes.last()

        val rawCandidates = listOf(
            QualityTier(Protocol.QUALITY_LOW, "Low (${lowSize.width}×${lowSize.height})", lowSize, 62, 110L),
            QualityTier(Protocol.QUALITY_MEDIUM, "Medium (${medSize.width}×${medSize.height})", medSize, 72, 130L),
            QualityTier(Protocol.QUALITY_HIGH, "High (${highSize.width}×${highSize.height})", highSize, 78, 150L),
            QualityTier(Protocol.QUALITY_MAX, "Max (${maxSize.width}×${maxSize.height})", maxSize, 85, 180L)
        )

        // Deduplicate by resolution while keeping highest-named preset for the largest size
        val seenSizes = LinkedHashMap<String, QualityTier>()
        for (tier in rawCandidates) {
            val key = "${tier.size.width}x${tier.size.height}"
            seenSizes[key] = tier
        }
        val tiers = seenSizes.values.sortedBy { it.size.width * it.size.height }

        return CameraSelection(
            cameraId = resolvedId,
            actualFacing = actualFacing,
            sensorOrientation = orientation,
            exposureMin = expMin,
            exposureMax = expMax,
            lowLightFpsRange = lowLightFps,
            tiers = tiers
        )
    }

    private fun encodeImageToJpeg(image: Image, jpegQuality: Int): ByteArray? {
        val width = image.width
        val height = image.height
        val nv21 = yuv420ToNv21(image)
        val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val rect = Rect(0, 0, width, height)

        val baos = ByteArrayOutputStream(64_000)
        yuvImage.compressToJpeg(rect, jpegQuality, baos)
        if (baos.size() <= MAX_JPEG_BYTES) {
            return baos.toByteArray()
        }

        baos.reset()
        yuvImage.compressToJpeg(rect, (jpegQuality - 20).coerceAtLeast(40), baos)
        return if (baos.size() <= MAX_JPEG_BYTES) baos.toByteArray() else null
    }

    /**
     * Spec-compliant YUV_420_888 -> NV21 conversion handling arbitrary rowStride and pixelStride.
     */
    private fun yuv420ToNv21(image: Image): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val out = ByteArray(ySize + (ySize / 2))

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride

        var dstPos = 0
        if (yPixelStride == 1 && yRowStride == width) {
            yBuf.position(0)
            yBuf.get(out, 0, ySize)
            dstPos = ySize
        } else {
            for (row in 0 until height) {
                val rowStart = row * yRowStride
                for (col in 0 until width) {
                    out[dstPos++] = yBuf.get(rowStart + col * yPixelStride)
                }
            }
        }

        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vPixelStride = vPlane.pixelStride
        val chromaHeight = height / 2
        val chromaWidth = width / 2

        for (row in 0 until chromaHeight) {
            val uRowStart = row * uRowStride
            val vRowStart = row * vRowStride
            for (col in 0 until chromaWidth) {
                out[dstPos++] = vBuf.get(vRowStart + col * vPixelStride)
                out[dstPos++] = uBuf.get(uRowStart + col * uPixelStride)
            }
        }
        return out
    }

    companion object {
        private const val TAG = "ChildCameraStreamer"
        private const val MAX_JPEG_BYTES = 1_500_000
        private const val SLOW_SEND_MS = 240L
        private const val FAST_SEND_MS = 90L
        private const val ADAPT_COOLDOWN_MS = 6_000L
        private const val STEP_UP_STABLE_MS = 12_000L
    }
}
