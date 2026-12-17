/*
 * This file is part of Child Monitor (v2.1 fork).
 * Modified 2026: Theme-aware Light/Dark waveform visualization with smooth bars.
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
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat

class VolumeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var volumeHistory: VolumeHistory? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.waveform_bg)
        style = Paint.Style.FILL
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.waveform_grid)
        strokeWidth = 2f
    }

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val colorLow = ContextCompat.getColor(context, R.color.waveform_bar_low)
    private val colorMid = ContextCompat.getColor(context, R.color.waveform_bar_mid)
    private val colorHigh = ContextCompat.getColor(context, R.color.waveform_bar_high)

    private val rect = RectF()
    private val bgRect = RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val corner = 24f
        bgRect.set(0f, 0f, w, h)
        canvas.drawRoundRect(bgRect, corner, corner, bgPaint)

        val midY = h * 0.5f
        canvas.drawLine(24f, midY, w - 24f, midY, gridPaint)

        val history = volumeHistory ?: return
        val snap = history.snapshot()
        val values = snap.values
        if (values.isEmpty()) return

        val padX = 20f
        val padY = 24f
        val usableW = (w - padX * 2f).coerceAtLeast(1f)
        val usableH = (h - padY * 2f).coerceAtLeast(1f)

        val maxBars = 80
        val barSlot = usableW / maxBars
        val barWidth = (barSlot * 0.62f).coerceAtLeast(3f)
        val startIdx = (values.size - maxBars).coerceAtLeast(0)
        val count = values.size - startIdx
        val offsetSlots = maxBars - count

        val peak = snap.peak.coerceAtLeast(0.01)

        for (i in 0 until count) {
            val level = (values[startIdx + i] / peak).coerceIn(0.0, 1.0).toFloat()
            val barHalfH = (usableH * 0.5f * level).coerceAtLeast(4f)
            val left = padX + (offsetSlots + i) * barSlot + (barSlot - barWidth) * 0.5f
            val right = left + barWidth
            val top = midY - barHalfH
            val bottom = midY + barHalfH

            barPaint.color = when {
                level > 0.78f -> colorHigh
                level > 0.45f -> colorMid
                else -> colorLow
            }

            rect.set(left, top, right, bottom)
            canvas.drawRoundRect(rect, barWidth * 0.5f, barWidth * 0.5f, barPaint)
        }
    }
}
