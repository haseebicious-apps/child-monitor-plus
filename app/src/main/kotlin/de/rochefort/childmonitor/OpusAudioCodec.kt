/*
 * This file is part of Child Monitor Plus (v2.6).
 * Open-source 48 kHz mono Opus audio encoder & decoder using Android's built-in AOSP
 * MediaCodec (libopus) with standard RFC 7845 OpusHead CSD headers for fullband,
 * ultra-low-latency baby monitor audio at ~24 kbps (less than half G.711 bandwidth).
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
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

object OpusConstants {
    const val SAMPLE_RATE = 48_000
    const val CHANNELS = 1
    const val BITRATE = 24_000 // ~3 KB/s fullband nursery audio
    const val FRAME_SAMPLES = 960 // 20 ms at 48 kHz

    /**
     * Standard 19-byte RFC 7845 OpusHead header for 48 kHz mono.
     */
    fun buildOpusHead(sampleRate: Int = SAMPLE_RATE, channels: Int = CHANNELS, preSkip: Int = 312): ByteArray {
        val buf = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("OpusHead".toByteArray(Charsets.US_ASCII))
        buf.put(1.toByte()) // Version
        buf.put(channels.toByte())
        buf.putShort(preSkip.toShort())
        buf.putInt(sampleRate)
        buf.putShort(0.toShort()) // Output gain
        buf.put(0.toByte()) // Channel mapping family 0
        return buf.array()
    }

    fun buildLongLittleEndian(value: Long): ByteArray {
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()
    }
}

class OpusAudioEncoder private constructor(
    private val codec: MediaCodec
) {
    private val bufferInfo = MediaCodec.BufferInfo()
    private var ptsUs = 0L
    private var pcmScratch = ByteArray(OpusConstants.FRAME_SAMPLES * 2)

    fun encode(pcm: ShortArray, sampleCount: Int, onEncodedPacket: (ByteArray) -> Unit) {
        if (sampleCount <= 0) return
        val byteLen = sampleCount * 2
        if (pcmScratch.size < byteLen) {
            pcmScratch = ByteArray(byteLen)
        }
        for (i in 0 until sampleCount) {
            val s = pcm[i].toInt()
            pcmScratch[i * 2] = (s and 0xFF).toByte()
            pcmScratch[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }

        var offset = 0
        while (offset < byteLen) {
            val inIdx = codec.dequeueInputBuffer(10_000L)
            if (inIdx < 0) break
            val inBuf = codec.getInputBuffer(inIdx) ?: break
            inBuf.clear()
            val chunk = minOf(inBuf.remaining(), byteLen - offset)
            inBuf.put(pcmScratch, offset, chunk)
            val chunkSamples = chunk / 2
            codec.queueInputBuffer(inIdx, 0, chunk, ptsUs, 0)
            ptsUs += (chunkSamples * 1_000_000L) / OpusConstants.SAMPLE_RATE
            offset += chunk
        }

        var outIdx = codec.dequeueOutputBuffer(bufferInfo, 0L)
        while (outIdx >= 0) {
            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
            val outBuf = codec.getOutputBuffer(outIdx)
            if (!isConfig && outBuf != null && bufferInfo.size > 0) {
                outBuf.position(bufferInfo.offset)
                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                val packet = ByteArray(bufferInfo.size)
                outBuf.get(packet)
                onEncodedPacket(packet)
            }
            codec.releaseOutputBuffer(outIdx, false)
            outIdx = codec.dequeueOutputBuffer(bufferInfo, 0L)
        }
    }

    fun release() {
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
    }

    companion object {
        private const val TAG = "OpusAudioEncoder"

        fun createOrNull(): OpusAudioEncoder? {
            if (!CodecUtils.hasOpusEncoder()) return null
            var codec: MediaCodec? = null
            return try {
                val format = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_OPUS,
                    OpusConstants.SAMPLE_RATE,
                    OpusConstants.CHANNELS
                ).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, OpusConstants.BITRATE)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, OpusConstants.FRAME_SAMPLES * 4)
                }
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                Log.i(TAG, "Opus 48 kHz encoder initialized (${OpusConstants.BITRATE} bps)")
                OpusAudioEncoder(codec)
            } catch (e: Exception) {
                Log.w(TAG, "Opus encoder unavailable, will fall back to G.711: ${e.message}")
                try { codec?.release() } catch (_: Exception) {}
                null
            }
        }
    }
}

class OpusAudioDecoder private constructor(
    private val codec: MediaCodec
) {
    private val bufferInfo = MediaCodec.BufferInfo()
    private var ptsUs = 0L
    private var outPcm = ShortArray(OpusConstants.FRAME_SAMPLES * 2)

    fun decode(packet: ByteArray, onPcmReady: (ShortArray, Int) -> Unit) {
        if (packet.isEmpty()) return
        try {
            val inIdx = codec.dequeueInputBuffer(10_000L)
            if (inIdx >= 0) {
                val inBuf = codec.getInputBuffer(inIdx)
                if (inBuf != null && inBuf.remaining() >= packet.size) {
                    inBuf.clear()
                    inBuf.put(packet)
                    codec.queueInputBuffer(inIdx, 0, packet.size, ptsUs, 0)
                    ptsUs += 20_000L
                } else {
                    codec.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                }
            }

            var outIdx = codec.dequeueOutputBuffer(bufferInfo, 2_000L)
            while (outIdx >= 0) {
                val outBuf = codec.getOutputBuffer(outIdx)
                if (outBuf != null && bufferInfo.size >= 2) {
                    outBuf.position(bufferInfo.offset)
                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                    val sampleCount = bufferInfo.size / 2
                    if (outPcm.size < sampleCount) {
                        outPcm = ShortArray(sampleCount)
                    }
                    outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(outPcm, 0, sampleCount)
                    onPcmReady(outPcm, sampleCount)
                }
                codec.releaseOutputBuffer(outIdx, false)
                outIdx = codec.dequeueOutputBuffer(bufferInfo, 0L)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Opus decode packet warning: ${e.message}")
        }
    }

    fun release() {
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
    }

    companion object {
        private const val TAG = "OpusAudioDecoder"

        fun createOrNull(sampleRate: Int = OpusConstants.SAMPLE_RATE): OpusAudioDecoder? {
            if (!CodecUtils.hasOpusDecoder()) return null
            var codec: MediaCodec? = null
            return try {
                val format = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_OPUS,
                    sampleRate,
                    OpusConstants.CHANNELS
                ).apply {
                    setByteBuffer("csd-0", ByteBuffer.wrap(OpusConstants.buildOpusHead(sampleRate, OpusConstants.CHANNELS)))
                    // Pre-skip (6.5 ms) and seek pre-roll (80 ms) in nanoseconds
                    setByteBuffer("csd-1", ByteBuffer.wrap(OpusConstants.buildLongLittleEndian(6_500_000L)))
                    setByteBuffer("csd-2", ByteBuffer.wrap(OpusConstants.buildLongLittleEndian(80_000_000L)))
                }
                codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                codec.configure(format, null, null, 0)
                codec.start()
                Log.i(TAG, "Opus $sampleRate Hz decoder initialized")
                OpusAudioDecoder(codec)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize Opus decoder", e)
                try { codec?.release() } catch (_: Exception) {}
                null
            }
        }
    }
}
