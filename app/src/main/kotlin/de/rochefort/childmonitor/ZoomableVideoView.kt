/*
 * This file is part of Child Monitor Plus (v2.5).
 * GPU-accelerated TextureView for hardware H.264 playback with exact uncropped native
 * aspect ratio (portrait, wide landscape tablets, 4K), front-camera mirroring,
 * pinch-to-zoom (1x-5x), drag-to-pan, and double-tap reset.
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

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import kotlin.math.min

class ZoomableVideoView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : TextureView(context, attrs, defStyleAttr), TextureView.SurfaceTextureListener {

    var onSurfaceChanged: ((Surface?) -> Unit)? = null

    private var activeSurface: Surface? = null
    private val transformMatrix = Matrix()

    private var videoW = 0
    private var videoH = 0
    private var videoRotation = 0
    private var manualRotationOffset = 0
    private var videoIsFront = false

    private var userScale = 1f
    private var panX = 0f
    private var panY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var isDragging = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val prevScale = userScale
                val nextScale = (userScale * detector.scaleFactor).coerceIn(MIN_SCALE, MAX_SCALE)
                if (nextScale != prevScale) {
                    val factor = nextScale / prevScale
                    val cx = width * 0.5f
                    val cy = height * 0.5f
                    panX = (panX - (detector.focusX - cx)) * factor + (detector.focusX - cx)
                    panY = (panY - (detector.focusY - cy)) * factor + (detector.focusY - cy)
                    userScale = nextScale
                    applyTransform()
                }
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (userScale > 1.2f) {
                    resetZoom()
                } else {
                    val target = 2.5f
                    val cx = width * 0.5f
                    val cy = height * 0.5f
                    userScale = target
                    panX = -(e.x - cx) * (target - 1f)
                    panY = -(e.y - cy) * (target - 1f)
                    applyTransform()
                }
                return true
            }
        }
    )

    init {
        surfaceTextureListener = this
        isOpaque = false
    }

    fun currentSurface(): Surface? = activeSurface

    fun setVideoGeometry(width: Int, height: Int, rotationDegrees: Int, isFront: Boolean) {
        if (width <= 0 || height <= 0) return
        val aspectOrOrientChanged =
            videoW != width || videoH != height || videoRotation != rotationDegrees || videoIsFront != isFront
        videoW = width
        videoH = height
        videoRotation = ((rotationDegrees % 360) + 360) % 360
        videoIsFront = isFront
        if (aspectOrOrientChanged) {
            applyTransform()
        }
    }

    fun resetZoom() {
        userScale = 1f
        panX = 0f
        panY = 0f
        applyTransform()
    }

    fun rotateClockwise90(): Int {
        manualRotationOffset = (manualRotationOffset + 90) % 360
        applyTransform()
        return manualRotationOffset
    }

    fun setManualRotationOffset(degrees: Int) {
        val norm = ((degrees % 360) + 360) % 360
        if (norm != manualRotationOffset) {
            manualRotationOffset = norm
            applyTransform()
        }
    }

    fun getManualRotationOffset(): Int = manualRotationOffset

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        releaseSurface()
        val s = Surface(surface)
        activeSurface = s
        applyTransform()
        onSurfaceChanged?.invoke(s)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        applyTransform()
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        onSurfaceChanged?.invoke(null)
        releaseSurface()
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        // Rendered directly by hardware MediaCodec
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyTransform()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (videoW <= 0 || videoH <= 0) return false
        parent?.requestDisallowInterceptTouchEvent(userScale > 1.01f || event.pointerCount > 1)
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y
                isDragging = true
            }

            MotionEvent.ACTION_MOVE -> {
                if (isDragging && !scaleDetector.isInProgress && userScale > 1.01f) {
                    panX += event.x - lastTouchX
                    panY += event.y - lastTouchY
                    applyTransform()
                }
                lastTouchX = event.x
                lastTouchY = event.y
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    private fun applyTransform() {
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f || videoW <= 0 || videoH <= 0) return

        val effectiveRotation = (videoRotation + manualRotationOffset) % 360
        val rotated90 = (effectiveRotation == 90 || effectiveRotation == 270)
        val effW = if (rotated90) videoH.toFloat() else videoW.toFloat()
        val effH = if (rotated90) videoW.toFloat() else videoH.toFloat()

        val fitScale = min(vw / effW, vh / effH)
        val fitW = effW * fitScale
        val fitH = effH * fitScale

        val cx = vw * 0.5f
        val cy = vh * 0.5f

        val maxPanX = ((fitW * userScale - vw) * 0.5f).coerceAtLeast(0f)
        val maxPanY = ((fitH * userScale - vh) * 0.5f).coerceAtLeast(0f)
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)

        // Undo TextureView's default full-stretch -> scale to true aspect * userScale -> rotate -> mirror -> pan
        val sx = (videoW.toFloat() * fitScale * userScale) / vw
        val sy = (videoH.toFloat() * fitScale * userScale) / vh

        transformMatrix.reset()
        transformMatrix.setScale(sx, sy, cx, cy)
        if (effectiveRotation != 0) {
            transformMatrix.postRotate(effectiveRotation.toFloat(), cx, cy)
        }
        if (videoIsFront) {
            transformMatrix.postScale(-1f, 1f, cx, cy)
        }
        transformMatrix.postTranslate(panX, panY)
        setTransform(transformMatrix)
        invalidate()
    }

    private fun releaseSurface() {
        try {
            activeSurface?.release()
        } catch (_: Exception) {
        }
        activeSurface = null
    }

    companion object {
        private const val MIN_SCALE = 1.0f
        private const val MAX_SCALE = 5.0f
    }
}
