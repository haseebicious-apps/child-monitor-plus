/*
 * This file is part of Child Monitor (v2.0 fork).
 * Modified 2026: Replaced main-thread Handler flooding and per-chunk allocations
 * with a lock-safe circular buffer and decaying auto-gain normalization.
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

import kotlin.math.sqrt

class VolumeHistory(private val maxHistory: Int = 240) {
    private val ring = DoubleArray(maxHistory)
    private var head = 0
    private var count = 0
    private var peakLevel = MIN_PEAK

    @Synchronized
    fun onAudioData(samples: ShortArray, length: Int) {
        if (length <= 0) return
        val n = length.coerceAtMost(samples.size)
        var sumSq = 0.0
        for (i in 0 until n) {
            val norm = samples[i].toDouble() / 32768.0
            sumSq += norm * norm
        }
        val rms = sqrt(sumSq / n)

        // Gently decay peak so one loud noise doesn't flatten the waveform permanently
        peakLevel = (peakLevel * PEAK_DECAY).coerceAtLeast(MIN_PEAK)
        if (rms > peakLevel) {
            peakLevel = rms
        }

        ring[head] = rms
        head = (head + 1) % maxHistory
        if (count < maxHistory) {
            count++
        }
    }

    @Synchronized
    fun clear() {
        head = 0
        count = 0
        peakLevel = MIN_PEAK
    }

    data class Snapshot(val values: DoubleArray, val peak: Double)

    @Synchronized
    fun snapshot(): Snapshot {
        val out = DoubleArray(count)
        val start = if (count < maxHistory) 0 else head
        for (i in 0 until count) {
            out[i] = ring[(start + i) % maxHistory]
        }
        return Snapshot(out, peakLevel)
    }

    companion object {
        private const val MIN_PEAK = 0.04
        private const val PEAK_DECAY = 0.992
    }
}
