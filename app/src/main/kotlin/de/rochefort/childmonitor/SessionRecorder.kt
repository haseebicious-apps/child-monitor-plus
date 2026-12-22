/*
 * This file is part of Child Monitor Plus (v2.5).
 * Parent-side 5-minute segmented recorder:
 * - Zero-transcode H.264 video passthrough + lightweight 8 kHz AAC-LC audio muxed into .mp4
 *   (or audio-only .m4a when remote camera is off).
 * - Saves cleanly via Android MediaStore (Movies / Music -> Child Monitor Plus) with zero
 *   legacy storage permissions required on Android 10+.
 * - Auto-rotates every 5 minutes for crash safety and auto-stops if free space < 500 MB.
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

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class SessionRecorder(
    context: Context,
    private val onStatusChanged: (RecordingStatus) -> Unit,
    private val onLowStorageStop: () -> Unit
) {
    data class RecordingStatus(
        val isRecording: Boolean = false,
        val hasVideo: Boolean = false,
        val elapsedSec: Long = 0L,
        val clipsSaved: Int = 0,
        val freeStorageBytes: Long = 0L
    )

    private val appContext = context.applicationContext
    private val active = AtomicBoolean(false)

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    private var childLabel = "BabyRoom"
    private var sampleRate = AudioCodecDefines.FREQUENCY
    private var wantVideoMode = false

    private var sessionStartMs = 0L
    private var segmentStartMs = 0L
    private var segmentBaseUs = 0L
    private var clipsSavedCount = 0

    // Active MediaMuxer & output handle
    private var muxer: MediaMuxer? = null
    private var muxerStarted = false
    private var activePfd: ParcelFileDescriptor? = null
    private var activeMediaUri: Uri? = null
    private var activeLocalFile: File? = null
    private var segmentHasAnySamples = false

    // Audio AAC encoder
    private var aacEncoder: MediaCodec? = null
    private var aacOutputFormat: MediaFormat? = null
    private var audioTrackIndex = -1
    private var lastAudioPtsUs = -1L
    private val aacBufferInfo = MediaCodec.BufferInfo()

    // Video passthrough state
    private var videoTrackIndex = -1
    private var videoHasKeyFrame = false
    private var lastVideoPtsUs = -1L
    private var latestVideoConfig: ByteArray? = null
    private var latestVideoIsHevc = false
    private var latestVideoWidth = 0
    private var latestVideoHeight = 0
    private var latestVideoRotation = 0
    private var segmentVideoIsHevc = false
    private var segmentVideoWidth = 0
    private var segmentVideoHeight = 0
    private var segmentVideoRotation = 0

    private val tickerRunnable = object : Runnable {
        override fun run() {
            if (!active.get()) return
            val freeBytes = getFreeStorageBytes()
            if (freeBytes < MIN_FREE_STORAGE_BYTES) {
                Log.w(TAG, "Low storage ($freeBytes bytes free) — stopping recording cleanly")
                stopInternal(notifyLowSpace = true)
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (muxer != null && now - segmentStartMs >= SEGMENT_DURATION_MS) {
                // Rotate to next 5-minute clip cleanly!
                if (!wantVideoMode) {
                    rotateSegmentInternal(withVideo = false)
                }
                // If video mode is active, rotation also triggers on the very next keyframe (<= 1s)
            }
            emitStatus(freeBytes)
            workerHandler?.postDelayed(this, 1_000L)
        }
    }

    fun isRecording(): Boolean = active.get()

    fun getClipsSaved(): Int = clipsSavedCount

    fun start(
        childName: String,
        audioSampleRate: Int,
        videoEnabled: Boolean,
        cachedConfig: Protocol.H264Packet?
    ): Boolean {
        val freeBytes = getFreeStorageBytes()
        if (freeBytes < MIN_FREE_STORAGE_BYTES) {
            return false
        }
        if (!active.compareAndSet(false, true)) return true

        val thread = HandlerThread("SessionRecorderThread").apply { start() }
        val handler = Handler(thread.looper)
        workerThread = thread
        workerHandler = handler

        handler.post {
            childLabel = sanitizeName(childName)
            sampleRate = audioSampleRate.takeIf { it > 0 } ?: AudioCodecDefines.FREQUENCY
            wantVideoMode = videoEnabled
            sessionStartMs = SystemClock.elapsedRealtime()
            clipsSavedCount = 0

            if (cachedConfig != null && cachedConfig.isConfig) {
                latestVideoConfig = cachedConfig.data
                latestVideoIsHevc = cachedConfig.isHevc
                latestVideoWidth = cachedConfig.width
                latestVideoHeight = cachedConfig.height
                latestVideoRotation = cachedConfig.rotationDegrees
            }

            if (!startAacEncoderInternal()) {
                Log.e(TAG, "Failed to start AAC encoder")
                stopInternal(notifyLowSpace = false)
                return@post
            }

            if (wantVideoMode && latestVideoConfig != null && latestVideoWidth > 0 && latestVideoHeight > 0) {
                openNewSegmentInternal(withVideo = true)
            } else if (!wantVideoMode) {
                openNewSegmentInternal(withVideo = false)
            }
            // If wantVideoMode == true and config hasn't arrived yet, openNewSegmentInternal triggers as soon as config arrives!
            emitStatus(getFreeStorageBytes())
            handler.postDelayed(tickerRunnable, 1_000L)
        }
        return true
    }

    fun setVideoActive(videoEnabled: Boolean) {
        if (!active.get()) return
        workerHandler?.post {
            if (!active.get()) return@post
            if (wantVideoMode == videoEnabled) return@post
            wantVideoMode = videoEnabled
            if (videoEnabled) {
                // Finish audio-only clip and wait for H.264 config/keyframe for new video+audio clip
                finalizeCurrentSegmentInternal()
                if (latestVideoConfig != null && latestVideoWidth > 0 && latestVideoHeight > 0) {
                    openNewSegmentInternal(withVideo = true)
                }
            } else {
                // Finish video+audio clip and seamlessly continue audio-only clip
                rotateSegmentInternal(withVideo = false)
            }
            emitStatus(getFreeStorageBytes())
        }
    }

    fun onAudioPcm(pcm: ShortArray, sampleCount: Int) {
        if (!active.get() || sampleCount <= 0) return
        val bytes = ByteArray(sampleCount * 2)
        for (i in 0 until sampleCount) {
            val s = pcm[i].toInt()
            bytes[i * 2] = (s and 0xFF).toByte()
            bytes[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        val ptsUs = SystemClock.elapsedRealtimeNanos() / 1000L
        workerHandler?.post {
            if (!active.get()) return@post
            encodeAndMuxAudioInternal(bytes, ptsUs)
        }
    }

    fun onVideoPacket(pkt: Protocol.H264Packet) {
        if (!active.get()) return
        workerHandler?.post {
            if (!active.get()) return@post
            handleVideoPacketInternal(pkt)
        }
    }

    fun stop(onDone: ((clipsSaved: Int) -> Unit)? = null) {
        if (!active.get()) {
            onDone?.invoke(clipsSavedCount)
            return
        }
        val h = workerHandler
        if (h != null) {
            h.post {
                val saved = stopInternal(notifyLowSpace = false)
                onDone?.invoke(saved)
            }
        } else {
            active.set(false)
            onDone?.invoke(clipsSavedCount)
        }
    }

    private fun handleVideoPacketInternal(pkt: Protocol.H264Packet) {
        if (pkt.isConfig) {
            val streamChanged = (
                pkt.isHevc != latestVideoIsHevc ||
                    pkt.width != latestVideoWidth ||
                    pkt.height != latestVideoHeight ||
                    pkt.rotationDegrees != latestVideoRotation
                )
            latestVideoConfig = pkt.data
            latestVideoIsHevc = pkt.isHevc
            latestVideoWidth = pkt.width
            latestVideoHeight = pkt.height
            latestVideoRotation = pkt.rotationDegrees
            if (wantVideoMode && (muxer == null || streamChanged)) {
                rotateSegmentInternal(withVideo = true)
            }
            return
        }

        if (!wantVideoMode) return

        // If 5-minute segment elapsed, rotate cleanly right on this IDR keyframe!
        val now = SystemClock.elapsedRealtime()
        if (pkt.isKeyFrame && muxer != null && now - segmentStartMs >= SEGMENT_DURATION_MS) {
            rotateSegmentInternal(withVideo = true)
        }

        if (muxer == null) {
            if (latestVideoConfig != null && latestVideoWidth > 0 && latestVideoHeight > 0 && latestVideoIsHevc == pkt.isHevc) {
                openNewSegmentInternal(withVideo = true)
            } else {
                return
            }
        }

        if (pkt.isHevc != segmentVideoIsHevc ||
            pkt.width != segmentVideoWidth ||
            pkt.height != segmentVideoHeight ||
            pkt.rotationDegrees != segmentVideoRotation
        ) {
            if (latestVideoConfig != null && latestVideoIsHevc == pkt.isHevc) {
                latestVideoWidth = pkt.width
                latestVideoHeight = pkt.height
                latestVideoRotation = pkt.rotationDegrees
                rotateSegmentInternal(withVideo = true)
            }
        }

        if (!muxerStarted || videoTrackIndex < 0) return

        if (!videoHasKeyFrame) {
            if (!pkt.isKeyFrame) return
            videoHasKeyFrame = true
        }

        val nowUs = SystemClock.elapsedRealtimeNanos() / 1000L
        if (segmentBaseUs == 0L) segmentBaseUs = nowUs
        var relPts = (nowUs - segmentBaseUs).coerceAtLeast(0L)
        if (relPts <= lastVideoPtsUs) relPts = lastVideoPtsUs + 1L
        lastVideoPtsUs = relPts

        try {
            val buf = ByteBuffer.wrap(pkt.data)
            val info = MediaCodec.BufferInfo().apply {
                offset = 0
                size = pkt.data.size
                presentationTimeUs = relPts
                flags = if (pkt.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            }
            muxer?.writeSampleData(videoTrackIndex, buf, info)
            segmentHasAnySamples = true
        } catch (e: Exception) {
            Log.w(TAG, "Video mux write skipped: ${e.message}")
        }
    }

    private fun startAacEncoderInternal(): Boolean {
        stopAacEncoderInternal()
        return try {
            val aacBitrate = if (sampleRate >= 32_000) 64_000 else 32_000
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, aacBitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            aacEncoder = codec
            aacOutputFormat = null
            true
        } catch (e: Exception) {
            Log.e(TAG, "AAC encoder init failed", e)
            false
        }
    }

    private fun stopAacEncoderInternal() {
        try { aacEncoder?.stop() } catch (_: Exception) {}
        try { aacEncoder?.release() } catch (_: Exception) {}
        aacEncoder = null
        aacOutputFormat = null
    }

    private fun encodeAndMuxAudioInternal(pcmBytes: ByteArray, captureUs: Long) {
        val codec = aacEncoder ?: return
        try {
            var offset = 0
            while (offset < pcmBytes.size) {
                val inIdx = codec.dequeueInputBuffer(5_000L)
                if (inIdx < 0) break
                val inBuf = codec.getInputBuffer(inIdx) ?: break
                inBuf.clear()
                val chunk = minOf(inBuf.remaining(), pcmBytes.size - offset)
                inBuf.put(pcmBytes, offset, chunk)
                codec.queueInputBuffer(inIdx, 0, chunk, captureUs, 0)
                offset += chunk
            }

            var outIdx = codec.dequeueOutputBuffer(aacBufferInfo, 0L)
            while (outIdx >= 0 || outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    aacOutputFormat = codec.outputFormat
                    tryStartMuxerIfReadyInternal()
                } else if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    val isConfig = (aacBufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (outBuf != null && aacBufferInfo.size > 0 && !isConfig && muxerStarted && audioTrackIndex >= 0) {
                        if (!wantVideoMode || videoHasKeyFrame) {
                            val nowUs = SystemClock.elapsedRealtimeNanos() / 1000L
                            if (segmentBaseUs == 0L) segmentBaseUs = nowUs
                            var relPts = (nowUs - segmentBaseUs).coerceAtLeast(0L)
                            if (relPts <= lastAudioPtsUs) relPts = lastAudioPtsUs + 1L
                            lastAudioPtsUs = relPts

                            outBuf.position(aacBufferInfo.offset)
                            outBuf.limit(aacBufferInfo.offset + aacBufferInfo.size)
                            val muxInfo = MediaCodec.BufferInfo().apply {
                                this.offset = aacBufferInfo.offset
                                this.size = aacBufferInfo.size
                                this.presentationTimeUs = relPts
                                this.flags = 0
                            }
                            try {
                                muxer?.writeSampleData(audioTrackIndex, outBuf, muxInfo)
                                segmentHasAnySamples = true
                            } catch (e: Exception) {
                                Log.w(TAG, "Audio mux write skipped: ${e.message}")
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                }
                outIdx = codec.dequeueOutputBuffer(aacBufferInfo, 0L)
            }
        } catch (e: Exception) {
            Log.w(TAG, "AAC encode step warning: ${e.message}")
        }
    }

    private fun rotateSegmentInternal(withVideo: Boolean) {
        finalizeCurrentSegmentInternal()
        if (active.get()) {
            openNewSegmentInternal(withVideo)
        }
    }

    private fun openNewSegmentInternal(withVideo: Boolean) {
        finalizeCurrentSegmentInternal()

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val ext = if (withVideo) "mp4" else "m4a"
        val mime = if (withVideo) "video/mp4" else "audio/mp4"
        val fileName = "ChildMonitor_${childLabel}_$stamp.$ext"

        try {
            val newMuxer: MediaMuxer
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val collection = if (withVideo) {
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                }
                val relDir = if (withVideo) {
                    "${Environment.DIRECTORY_MOVIES}/Child Monitor Plus"
                } else {
                    "${Environment.DIRECTORY_MUSIC}/Child Monitor Plus"
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = appContext.contentResolver.insert(collection, values)
                    ?: throw IllegalStateException("MediaStore insert returned null")
                val pfd = appContext.contentResolver.openFileDescriptor(uri, "rw")
                    ?: throw IllegalStateException("openFileDescriptor returned null")
                activeMediaUri = uri
                activePfd = pfd
                newMuxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                val baseDir = appContext.getExternalFilesDir(
                    if (withVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_MUSIC
                ) ?: appContext.filesDir
                val dir = File(baseDir, "Child Monitor Plus").apply { mkdirs() }
                val file = File(dir, fileName)
                activeLocalFile = file
                newMuxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }

            muxer = newMuxer
            muxerStarted = false
            audioTrackIndex = -1
            videoTrackIndex = -1
            videoHasKeyFrame = !withVideo
            segmentHasAnySamples = false
            segmentStartMs = SystemClock.elapsedRealtime()
            segmentBaseUs = 0L
            lastAudioPtsUs = -1L
            lastVideoPtsUs = -1L

            if (withVideo) {
                val cfg = latestVideoConfig
                if (cfg != null && latestVideoWidth > 0 && latestVideoHeight > 0) {
                    segmentVideoIsHevc = latestVideoIsHevc
                    segmentVideoWidth = latestVideoWidth
                    segmentVideoHeight = latestVideoHeight
                    segmentVideoRotation = latestVideoRotation
                    val mime = if (segmentVideoIsHevc) {
                        MediaFormat.MIMETYPE_VIDEO_HEVC
                    } else {
                        MediaFormat.MIMETYPE_VIDEO_AVC
                    }
                    val vFmt = MediaFormat.createVideoFormat(
                        mime,
                        segmentVideoWidth,
                        segmentVideoHeight
                    )
                    if (segmentVideoIsHevc) {
                        vFmt.setByteBuffer("csd-0", ByteBuffer.wrap(cfg))
                    } else {
                        val split = H264NalUtils.splitSpsAndPps(cfg)
                        if (split != null) {
                            vFmt.setByteBuffer("csd-0", ByteBuffer.wrap(split.first))
                            vFmt.setByteBuffer("csd-1", ByteBuffer.wrap(split.second))
                        } else {
                            vFmt.setByteBuffer("csd-0", ByteBuffer.wrap(cfg))
                        }
                    }
                    newMuxer.setOrientationHint(segmentVideoRotation)
                    videoTrackIndex = newMuxer.addTrack(vFmt)
                }
            } else {
                segmentVideoIsHevc = false
                segmentVideoWidth = 0
                segmentVideoHeight = 0
                segmentVideoRotation = 0
            }

            tryStartMuxerIfReadyInternal()
            Log.i(TAG, "Opened new recording segment: $fileName (video=$withVideo)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open recording segment", e)
            cleanupFailedOutputInternal()
        }
    }

    private fun tryStartMuxerIfReadyInternal() {
        val m = muxer ?: return
        if (muxerStarted) return
        val aFmt = aacOutputFormat ?: return
        if (audioTrackIndex < 0) {
            audioTrackIndex = m.addTrack(aFmt)
        }
        if (wantVideoMode && videoTrackIndex < 0) {
            return
        }
        try {
            m.start()
            muxerStarted = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start MediaMuxer", e)
            cleanupFailedOutputInternal()
        }
    }

    private fun finalizeCurrentSegmentInternal() {
        val m = muxer
        val hadSamples = segmentHasAnySamples && muxerStarted
        muxer = null
        muxerStarted = false
        audioTrackIndex = -1
        videoTrackIndex = -1
        segmentHasAnySamples = false

        if (m != null) {
            if (hadSamples) {
                try { m.stop() } catch (e: Exception) { Log.w(TAG, "Muxer stop warning: ${e.message}") }
            }
            try { m.release() } catch (_: Exception) {}
        }

        try { activePfd?.close() } catch (_: Exception) {}
        activePfd = null

        val uri = activeMediaUri
        activeMediaUri = null
        if (uri != null) {
            if (hadSamples) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    try {
                        val doneValues = ContentValues().apply {
                            put(MediaStore.MediaColumns.IS_PENDING, 0)
                        }
                        appContext.contentResolver.update(uri, doneValues, null, null)
                    } catch (_: Exception) {}
                }
                clipsSavedCount++
            } else {
                try { appContext.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            }
        }

        val local = activeLocalFile
        activeLocalFile = null
        if (local != null) {
            if (hadSamples) {
                clipsSavedCount++
            } else {
                try { local.delete() } catch (_: Exception) {}
            }
        }
    }

    private fun cleanupFailedOutputInternal() {
        segmentHasAnySamples = false
        finalizeCurrentSegmentInternal()
    }

    private fun stopInternal(notifyLowSpace: Boolean): Int {
        active.set(false)
        workerHandler?.removeCallbacksAndMessages(null)
        finalizeCurrentSegmentInternal()
        stopAacEncoderInternal()
        val saved = clipsSavedCount
        emitStatus(getFreeStorageBytes())
        if (notifyLowSpace) {
            onLowStorageStop()
        }
        val t = workerThread
        workerThread = null
        workerHandler = null
        t?.quitSafely()
        return saved
    }

    private fun emitStatus(freeBytes: Long) {
        val isRec = active.get()
        val elapsed = if (isRec && sessionStartMs > 0L) {
            ((SystemClock.elapsedRealtime() - sessionStartMs) / 1000L).coerceAtLeast(0L)
        } else {
            0L
        }
        onStatusChanged(
            RecordingStatus(
                isRecording = isRec,
                hasVideo = wantVideoMode,
                elapsedSec = elapsed,
                clipsSaved = clipsSavedCount,
                freeStorageBytes = freeBytes
            )
        )
    }

    private fun sanitizeName(raw: String): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9_-]"), "_").trim('_')
        return cleaned.ifBlank { "BabyRoom" }.take(24)
    }

    companion object {
        private const val TAG = "SessionRecorder"
        const val SEGMENT_DURATION_MS = 5L * 60L * 1000L // 5-minute crash-safe segments
        const val MIN_FREE_STORAGE_BYTES = 500L * 1024L * 1024L // 500 MB safety guard

        fun getFreeStorageBytes(): Long {
            return try {
                val stat = StatFs(Environment.getDataDirectory().path)
                stat.availableBytes
            } catch (_: Exception) {
                0L
            }
        }

        fun formatBytes(bytes: Long): String {
            if (bytes <= 0L) return "0 MB"
            val gb = bytes / (1024.0 * 1024.0 * 1024.0)
            return if (gb >= 1.0) {
                String.format(Locale.US, "%.1f GB", gb)
            } else {
                val mb = bytes / (1024.0 * 1024.0)
                String.format(Locale.US, "%.0f MB", mb)
            }
        }
    }
}
