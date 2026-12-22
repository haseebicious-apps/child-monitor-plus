/*
 * This file is part of Child Monitor Plus (v2.5).
 * Hardware H.264 (MediaCodec AVC) decoder rendering directly to a Surface (TextureView)
 * with automatic reconfiguration on resolution changes / camera flips and clean keyframe sync.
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

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer

class H264VideoDecoder(
    private val onFrameRendered: (width: Int, height: Int, rotationDegrees: Int, isFront: Boolean) -> Unit
) {
    private val lock = Any()
    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var configuredW = 0
    private var configuredH = 0
    private var configuredIsHevc = false
    private var cachedConfig: ByteArray? = null
    private var cachedIsHevc = false
    private var waitingForKeyFrame = true
    private var lastRotation = 0
    private var lastIsFront = false
    private val bufferInfo = MediaCodec.BufferInfo()

    fun attachSurface(newSurface: Surface?) {
        synchronized(lock) {
            if (surface === newSurface) return
            releaseCodecLocked()
            surface = newSurface
            waitingForKeyFrame = true
        }
    }

    fun reset() {
        synchronized(lock) {
            releaseCodecLocked()
            cachedConfig = null
            waitingForKeyFrame = true
        }
    }

    fun release() {
        synchronized(lock) {
            releaseCodecLocked()
            surface = null
            cachedConfig = null
        }
    }

    fun feedPacket(pkt: Protocol.H264Packet) {
        synchronized(lock) {
            if (pkt.width <= 0 || pkt.height <= 0 || pkt.data.isEmpty()) return

            if (pkt.isConfig) {
                cachedConfig = pkt.data
                cachedIsHevc = pkt.isHevc
                // If resolution or codec changed, reconfigure right away when surface is ready
                if (codec != null && (pkt.width != configuredW || pkt.height != configuredH || pkt.isHevc != configuredIsHevc)) {
                    releaseCodecLocked()
                }
                val s = surface ?: return
                if (codec == null) {
                    configureCodecLocked(s, pkt.width, pkt.height, pkt.isHevc, pkt.data)
                }
                return
            }

            val s = surface ?: return
            if (codec == null || pkt.width != configuredW || pkt.height != configuredH || pkt.isHevc != configuredIsHevc) {
                val cfg = cachedConfig ?: return
                if (cachedIsHevc != pkt.isHevc) return
                releaseCodecLocked()
                if (!configureCodecLocked(s, pkt.width, pkt.height, pkt.isHevc, cfg)) {
                    return
                }
            }

            if (waitingForKeyFrame) {
                if (!pkt.isKeyFrame) return
                waitingForKeyFrame = false
            }

            val activeCodec = codec ?: return
            lastRotation = pkt.rotationDegrees
            lastIsFront = pkt.isFront

            try {
                val inIdx = activeCodec.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    val inBuf = activeCodec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        if (inBuf.remaining() >= pkt.data.size) {
                            inBuf.put(pkt.data)
                            val flags = if (pkt.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            activeCodec.queueInputBuffer(
                                inIdx,
                                0,
                                pkt.data.size,
                                pkt.presentationTimeUs,
                                flags
                            )
                        } else {
                            activeCodec.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                        }
                    }
                }

                // Drain all decoded output frames straight to the GPU Surface
                var outIdx = activeCodec.dequeueOutputBuffer(bufferInfo, 0L)
                while (outIdx >= 0) {
                    val render = bufferInfo.size > 0
                    activeCodec.releaseOutputBuffer(outIdx, render)
                    if (render) {
                        onFrameRendered(configuredW, configuredH, lastRotation, lastIsFront)
                    }
                    outIdx = activeCodec.dequeueOutputBuffer(bufferInfo, 0L)
                }
            } catch (e: Exception) {
                Log.w(TAG, "H.264 decode error (resetting decoder): ${e.message}")
                releaseCodecLocked()
                waitingForKeyFrame = true
            }
        }
    }

    private fun configureCodecLocked(
        surface: Surface,
        width: Int,
        height: Int,
        isHevc: Boolean,
        configData: ByteArray
    ): Boolean {
        if (!surface.isValid) return false
        val mime = if (isHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        var newCodec: MediaCodec? = null
        return try {
            val match = CodecUtils.findBestVideoDecoder(mime)
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_PRIORITY, 0) // Realtime priority
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    match?.capabilities?.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency) == true
                ) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }
            if (isHevc) {
                // HEVC expects VPS + SPS + PPS concatenated with Annex-B start codes in csd-0
                format.setByteBuffer("csd-0", ByteBuffer.wrap(configData))
            } else {
                val split = H264NalUtils.splitSpsAndPps(configData)
                if (split != null) {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(split.first))
                    format.setByteBuffer("csd-1", ByteBuffer.wrap(split.second))
                } else {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(configData))
                }
            }
            newCodec = if (match != null) {
                MediaCodec.createByCodecName(match.name)
            } else {
                MediaCodec.createDecoderByType(mime)
            }
            newCodec.configure(format, surface, null, 0)
            newCodec.start()
            codec = newCodec
            configuredW = width
            configuredH = height
            configuredIsHevc = isHevc
            waitingForKeyFrame = true
            Log.i(TAG, "Hardware ${if (isHevc) "HEVC" else "H.264"} decoder (${match?.name ?: "default"}) configured for ${width}x${height}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to configure $mime decoder for ${width}x${height}", e)
            try { newCodec?.release() } catch (_: Exception) {}
            false
        }
    }

    private fun releaseCodecLocked() {
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        configuredW = 0
        configuredH = 0
    }

    companion object {
        private const val TAG = "H264VideoDecoder"
    }
}

object H264NalUtils {
    /**
     * Splits an Annex-B codec config buffer into (SPS with start code, PPS with start code).
     * Required by Android MediaMuxer and reliable across all hardware AVC decoders.
     */
    fun splitSpsAndPps(data: ByteArray): Pair<ByteArray, ByteArray>? {
        val starts = ArrayList<Pair<Int, Int>>() // (offset, startCodeLen)
        var i = 0
        while (i + 3 < data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 0.toByte() && i + 3 < data.size && data[i + 3] == 1.toByte()) {
                    starts.add(i to 4)
                    i += 4
                    continue
                } else if (data[i + 2] == 1.toByte()) {
                    starts.add(i to 3)
                    i += 3
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) return null

        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (idx in starts.indices) {
            val (startOffset, scLen) = starts[idx]
            val endOffset = if (idx + 1 < starts.size) starts[idx + 1].first else data.size
            val nalHeaderPos = startOffset + scLen
            if (nalHeaderPos >= endOffset) continue
            val nalType = data[nalHeaderPos].toInt() and 0x1F
            val nalBody = data.copyOfRange(nalHeaderPos, endOffset)
            val with4ByteStart = ByteArray(4 + nalBody.size)
            with4ByteStart[3] = 1
            System.arraycopy(nalBody, 0, with4ByteStart, 4, nalBody.size)
            when (nalType) {
                7 -> sps = with4ByteStart
                8 -> pps = with4ByteStart
            }
        }
        return if (sps != null && pps != null) sps to pps else null
    }
}
