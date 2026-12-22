/*
 * This file is part of Child Monitor Plus (v2.6).
 * Hardware video codec discovery (strictly hardware-accelerated HEVC/AVC selection)
 * and Opus audio codec availability checks across Android 8 (API 26) to Android 15+.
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

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

object CodecUtils {

    data class CodecMatch(
        val name: String,
        val info: MediaCodecInfo,
        val capabilities: MediaCodecInfo.CodecCapabilities
    )

    fun isHardwareCodec(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return info.isHardwareAccelerated && !info.isSoftwareOnly
        }
        val lower = info.name.lowercase()
        return !lower.startsWith("omx.google.") &&
            !lower.startsWith("c2.android.") &&
            !lower.contains(".sw.") &&
            !lower.contains("software") &&
            !lower.contains("ffmpeg")
    }

    fun findHardwareVideoEncoder(mime: String): CodecMatch? {
        return findVideoCodec(mime, wantEncoder = true, hardwareOnly = true)
    }

    fun findHardwareVideoDecoder(mime: String): CodecMatch? {
        return findVideoCodec(mime, wantEncoder = false, hardwareOnly = true)
    }

    fun findBestVideoEncoder(mime: String): CodecMatch? {
        return findVideoCodec(mime, wantEncoder = true, hardwareOnly = true)
            ?: findVideoCodec(mime, wantEncoder = true, hardwareOnly = false)
    }

    fun findBestVideoDecoder(mime: String): CodecMatch? {
        return findVideoCodec(mime, wantEncoder = false, hardwareOnly = true)
            ?: findVideoCodec(mime, wantEncoder = false, hardwareOnly = false)
    }

    fun hasHardwareHevcEncoder(): Boolean {
        return findHardwareVideoEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC) != null
    }

    fun hasHardwareHevcDecoder(): Boolean {
        return findHardwareVideoDecoder(MediaFormat.MIMETYPE_VIDEO_HEVC) != null
    }

    fun hasOpusEncoder(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return findAudioCodec(MediaFormat.MIMETYPE_AUDIO_OPUS, wantEncoder = true) != null
    }

    fun hasOpusDecoder(): Boolean {
        return findAudioCodec(MediaFormat.MIMETYPE_AUDIO_OPUS, wantEncoder = false) != null
    }

    private fun findVideoCodec(mime: String, wantEncoder: Boolean, hardwareOnly: Boolean): CodecMatch? {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (info.isEncoder != wantEncoder) continue
                if (hardwareOnly && !isHardwareCodec(info)) continue
                if (info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) {
                    val caps = info.getCapabilitiesForType(mime)
                    if (caps?.videoCapabilities != null) {
                        return CodecMatch(info.name, info, caps)
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun findAudioCodec(mime: String, wantEncoder: Boolean): CodecMatch? {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (info.isEncoder != wantEncoder) continue
                if (info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) {
                    val caps = info.getCapabilitiesForType(mime)
                    if (caps != null) {
                        return CodecMatch(info.name, info, caps)
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }
}
