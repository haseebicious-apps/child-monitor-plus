/*
 * This file is part of Child Monitor Plus (v2.7).
 * Adaptive, zero-AI nursery sound/cry spike detector:
 * - 1-pole high-pass pre-emphasis filter suppresses low-frequency AC/fan/traffic rumble
 *   while preserving 400 Hz - 4 kHz baby cries, whimpers, coughs, and voices.
 * - Time-normalized asymmetric noise-floor tracker locks onto steady background noise
 *   (including fans or white-noise machines) without letting crying drag the baseline up.
 * - Dual-condition trigger (relative dB rise over room floor OR absolute loud safety net)
 *   intentionally biased toward false positives over false negatives for safety.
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

import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

class SoundSpikeDetector {

    enum class Sensitivity(
        val id: String,
        val relativeJumpDb: Double,
        val minRelativeAbsoluteDb: Double,
        val absoluteSafetyDb: Double,
        val persistenceMs: Double
    ) {
        // Biased toward catching soft whimpers & calls over risking missed cries
        HIGH("high", relativeJumpDb = 9.0, minRelativeAbsoluteDb = -48.0, absoluteSafetyDb = -24.0, persistenceMs = 260.0),
        MEDIUM("medium", relativeJumpDb = 13.0, minRelativeAbsoluteDb = -44.0, absoluteSafetyDb = -20.0, persistenceMs = 320.0),
        LOW("low", relativeJumpDb = 17.0, minRelativeAbsoluteDb = -38.0, absoluteSafetyDb = -16.0, persistenceMs = 400.0);

        companion object {
            fun fromId(id: String?): Sensitivity {
                return values().firstOrNull { it.id == id } ?: HIGH
            }
        }
    }

    data class Result(
        val triggered: Boolean,
        val isCurrentlyLoud: Boolean,
        val currentDb: Double,
        val noiseFloorDb: Double
    )

    private var prevSample = 0.0
    private var noiseFloorDb = -55.0
    private var initialized = false
    private var warmupMs = 0.0
    private var aboveThresholdMs = 0.0

    fun reset() {
        prevSample = 0.0
        noiseFloorDb = -55.0
        initialized = false
        warmupMs = 0.0
        aboveThresholdMs = 0.0
    }

    fun processChunk(
        pcm: ShortArray,
        sampleCount: Int,
        sampleRate: Int,
        sensitivity: Sensitivity
    ): Result {
        if (sampleCount <= 0 || sampleRate <= 0) {
            return Result(false, false, -90.0, noiseFloorDb)
        }

        // 1-pole high-pass pre-emphasis (y[n] = x[n] - 0.92 * x[n-1]) suppresses AC/fan rumble
        // while keeping cries, sobs, coughs, and voices strong.
        var sumSq = 0.0
        var prev = prevSample
        for (i in 0 until sampleCount) {
            val x = pcm[i].toDouble()
            val y = x - 0.92 * prev
            prev = x
            sumSq += y * y
        }
        prevSample = prev

        val rms = sqrt(sumSq / sampleCount.toDouble())
        val currentDb = if (rms < 1.0) {
            -90.0
        } else {
            (20.0 * log10(rms / 32768.0)).coerceIn(-90.0, 0.0)
        }

        val dtSec = sampleCount.toDouble() / sampleRate.toDouble()
        val dtMs = dtSec * 1000.0

        if (!initialized) {
            noiseFloorDb = currentDb.coerceIn(-75.0, -25.0)
            initialized = true
            warmupMs = dtMs
            return Result(false, false, currentDb, noiseFloorDb)
        }

        // Fast initial settle during the first 1.5s, then asymmetric tracking:
        // - drops quickly when room gets quieter
        // - drifts gently upward if a fan/white-noise machine turns on
        // - nearly freezes upward during loud spikes so crying never pulls the baseline up
        if (warmupMs < 1500.0) {
            warmupMs += dtMs
            val alpha = 1.0 - exp(-dtSec / 0.6)
            val clamped = currentDb.coerceIn(-75.0, -25.0)
            if (clamped < noiseFloorDb || clamped < noiseFloorDb + 6.0) {
                noiseFloorDb += alpha * (clamped - noiseFloorDb)
            }
        } else {
            val tauSec = when {
                currentDb <= noiseFloorDb -> 3.0
                currentDb <= noiseFloorDb + 5.0 -> 14.0
                else -> 120.0
            }
            val alpha = 1.0 - exp(-dtSec / tauSec)
            noiseFloorDb = (noiseFloorDb + alpha * (currentDb - noiseFloorDb)).coerceIn(-75.0, -20.0)
        }

        val relativeHit = (currentDb >= noiseFloorDb + sensitivity.relativeJumpDb) &&
            (currentDb >= sensitivity.minRelativeAbsoluteDb)
        val absoluteHit = currentDb >= sensitivity.absoluteSafetyDb
        val isLoud = relativeHit || absoluteHit

        // Leaky-bucket persistence: ignores 10ms mic pops/clicks while staying sensitive across brief pauses in sobbing
        if (isLoud) {
            aboveThresholdMs = (aboveThresholdMs + dtMs).coerceAtMost(1200.0)
        } else {
            aboveThresholdMs = max(0.0, aboveThresholdMs - dtMs * 0.5)
        }

        val triggered = aboveThresholdMs >= sensitivity.persistenceMs
        return Result(
            triggered = triggered,
            isCurrentlyLoud = isLoud,
            currentDb = currentDb,
            noiseFloorDb = noiseFloorDb
        )
    }
}
