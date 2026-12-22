/*
 * This file is part of Child Monitor Plus (v2.4).
 * Pinch-to-zoom, drag-to-pan, and double-tap zoomable ImageView that preserves the full
 * uncropped aspect ratio of wide landscape or portrait camera frames across live updates.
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
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.min

class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    private val drawMatrix = Matrix()
    private var userScale = 1f
    private var panX = 0f
    private var panY = 0f

    private var lastBitmapW = 0
    private var lastBitmapH = 0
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
        scaleType = ScaleType.MATRIX
    }

    fun setVideoBitmap(bitmap: Bitmap) {
        val dimsChanged = (bitmap.width != lastBitmapW || bitmap.height != lastBitmapH)
        lastBitmapW = bitmap.width
        lastBitmapH = bitmap.height
        setImageBitmap(bitmap)
        if (dimsChanged) {
            userScale = 1f
            panX = 0f
            panY = 0f
        }
        applyTransform()
    }

    fun resetZoom() {
        userScale = 1f
        panX = 0f
        panY = 0f
        applyTransform()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyTransform()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (drawable == null) return false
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
                    val dx = event.x - lastTouchX
                    val dy = event.y - lastTouchY
                    panX += dx
                    panY += dy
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
        val d = drawable ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (vw <= 0f || vh <= 0f || dw <= 0f || dh <= 0f) return

        // Base fit-center scale shows the FULL uncropped image (wide landscape OR portrait)
        val baseScale = min(vw / dw, vh / dh)
        val totalScale = baseScale * userScale
        val scaledW = dw * totalScale
        val scaledH = dh * totalScale

        // Clamp pan so image edges stay cleanly inside view bounds
        val maxPanX = ((scaledW - vw) * 0.5f).coerceAtLeast(0f)
        val maxPanY = ((scaledH - vh) * 0.5f).coerceAtLeast(0f)
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)

        val tx = (vw - scaledW) * 0.5f + panX
        val ty = (vh - scaledH) * 0.5f + panY

        drawMatrix.reset()
        drawMatrix.postScale(totalScale, totalScale)
        drawMatrix.postTranslate(tx, ty)
        imageMatrix = drawMatrix
    }

    companion object {
        private const val MIN_SCALE = 1.0f
        private const val MAX_SCALE = 5.0f
    }
}
