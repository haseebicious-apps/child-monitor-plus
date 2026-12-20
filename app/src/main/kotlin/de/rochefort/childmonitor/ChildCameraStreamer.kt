/*
 * This file is part of Child Monitor Plus.
 * Headless Camera2 MJPEG streamer for on-demand remote viewing from parent devices.
 * Works with the child device screen off and supports switching between back and front cameras.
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
import android.util.Size
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ChildCameraStreamer(
    context: Context,
    private val onFrame: (rotationDegrees: Int, isFront: Boolean, jpegBytes: ByteArray) -> Unit,
    private val onStateChanged: (active: Boolean, facing: String, error: String?) -> Unit
) {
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

    @Volatile
    var currentFacing: String = Protocol.CAMERA_BACK
        private set

    @Volatile
    private var sensorOrientation: Int = 90
    @Volatile
    private var isFrontCamera: Boolean = false
    @Volatile
    private var lastFrameEncodedMs: Long = 0L

    fun isActive(): Boolean = running.get()

    fun hasCameraHardware(): Boolean {
        return try {
            cameraManager.cameraIdList.isNotEmpty()
        } catch (_: Exception) {
            false
        }
    }

    fun start(requestedFacing: String) {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            onStateChanged(false, requestedFacing, "Camera permission not granted on child device")
            return
        }

        val normalizedFacing = if (requestedFacing == Protocol.CAMERA_FRONT) {
            Protocol.CAMERA_FRONT
        } else {
            Protocol.CAMERA_BACK
        }

        synchronized(lock) {
            if (running.get() && currentFacing == normalizedFacing && cameraDevice != null) {
                return
            }
            closeCameraLocked()
            val gen = generation.incrementAndGet()
            running.set(true)
            currentFacing = normalizedFacing

            val thread = HandlerThread("ChildCameraThread").apply { start() }
            val handler = Handler(thread.looper)
            cameraThread = thread
            cameraHandler = handler

            handler.post {
                openCameraOnThread(gen, normalizedFacing, handler)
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
            onStateChanged(false, currentFacing, null)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraOnThread(gen: Int, requestedFacing: String, handler: Handler) {
        if (generation.get() != gen || !running.get()) return
        try {
            val selection = selectCamera(requestedFacing)
            if (selection == null) {
                failAndStop(gen, "No camera available on child device")
                return
            }
            val (cameraId, actualFacing, orientation, size) = selection
            currentFacing = actualFacing
            sensorOrientation = orientation
            isFrontCamera = (actualFacing == Protocol.CAMERA_FRONT)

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
                    if (now - lastFrameEncodedMs < MIN_FRAME_INTERVAL_MS) {
                        return@setOnImageAvailableListener
                    }
                    lastFrameEncodedMs = now
                    val jpeg = encodeImageToJpeg(img)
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
            }

            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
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
            failAndStop(gen, "Camera blocked by Android background policy; unlock child device briefly or keep camera enabled")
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
                }
                try {
                    val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(surface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    }
                    session.setRepeatingRequest(reqBuilder.build(), null, handler)
                    Log.i(TAG, "Camera streaming started (facing=$currentFacing, rot=$sensorOrientation)")
                    onStateChanged(true, currentFacing, null)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start repeating capture request", e)
                    failAndStop(gen, "Failed to start camera stream")
                }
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

    private fun failAndStop(gen: Int, error: String) {
        synchronized(lock) {
            if (generation.get() != gen) return
            running.set(false)
            closeCameraLocked()
        }
        onStateChanged(false, currentFacing, error)
    }

    private fun closeCameraLocked() {
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        cameraHandler?.removeCallbacksAndMessages(null)
        cameraHandler = null
        try { cameraThread?.quitSafely() } catch (_: Exception) {}
        cameraThread = null
    }

    private data class CameraSelection(
        val cameraId: String,
        val actualFacing: String,
        val sensorOrientation: Int,
        val size: Size
    )

    private fun selectCamera(requestedFacing: String): CameraSelection? {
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
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888) ?: return null
        if (sizes.isEmpty()) return null

        // Pick a compact 4:3 / 16:9 size <= 640x480 for smooth Wi-Fi streaming & low CPU on older phones
        val preferred = sizes
            .filter { it.width in 320..640 && it.height in 240..480 }
            .maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { it.width * it.height }
            ?: Size(640, 480)

        return CameraSelection(resolvedId, actualFacing, orientation, preferred)
    }

    private fun encodeImageToJpeg(image: Image): ByteArray? {
        val width = image.width
        val height = image.height
        val nv21 = yuv420ToNv21(image)
        val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val rect = Rect(0, 0, width, height)

        val baos = ByteArrayOutputStream(20_000)
        yuvImage.compressToJpeg(rect, DEFAULT_JPEG_QUALITY, baos)
        if (baos.size() <= MAX_JPEG_BYTES) {
            return baos.toByteArray()
        }

        // Fallback to lower quality if scene is very detailed so it always fits inside 2-byte frame length
        baos.reset()
        yuvImage.compressToJpeg(rect, FALLBACK_JPEG_QUALITY, baos)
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
                // NV21 interleaves V then U
                out[dstPos++] = vBuf.get(vRowStart + col * vPixelStride)
                out[dstPos++] = uBuf.get(uRowStart + col * uPixelStride)
            }
        }
        return out
    }

    companion object {
        private const val TAG = "ChildCameraStreamer"
        private const val MIN_FRAME_INTERVAL_MS = 125L // ~8 FPS
        private const val DEFAULT_JPEG_QUALITY = 56
        private const val FALLBACK_JPEG_QUALITY = 38
        private const val MAX_JPEG_BYTES = 60_000
    }
}
