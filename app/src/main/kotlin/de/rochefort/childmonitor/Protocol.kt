/*
 * This file is part of Child Monitor Plus (v2.4).
 * Modified 2026: Framed binary protocol with 4-byte frame length (supports full HD
 * native-aspect JPEG frames), HMAC-SHA256 PIN auth, multi-parent intercom/call,
 * remote camera quality & exposure control, remote child screen light, and Talk-to-Baby.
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

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object Protocol {
    const val DEFAULT_STREAM_PORT = 10000
    const val DISCOVERY_UDP_PORT = 10001
    const val MDNS_SERVICE_TYPE = "_childmonitor._tcp."
    const val DISCOVERY_MAGIC = "CM_DISC_V2"

    const val MAX_FRAME_BYTES = 6_000_000

    val MAGIC_HEADER: ByteArray = byteArrayOf(
        'C'.code.toByte(),
        'M'.code.toByte(),
        '0'.code.toByte(),
        '2'.code.toByte(),
        4
    )

    // Child -> Parent frame types
    const val FRAME_SERVER_HELLO: Byte = 0x01
    const val FRAME_AUTH_RESULT: Byte = 0x02
    const val FRAME_LISTENERS_UPDATE: Byte = 0x03
    const val FRAME_AUDIO: Byte = 0x04

    // Bidirectional keepalive frames
    const val FRAME_PING: Byte = 0x05
    const val FRAME_PONG: Byte = 0x06

    // Parent -> Child frame types
    const val FRAME_CLIENT_AUTH: Byte = 0x11

    // Parent <-> Parent intercom & call frames (relayed by Child, NEVER played on child speaker)
    const val FRAME_INTERCOM_AUDIO: Byte = 0x20
    const val FRAME_INTERCOM_STATE: Byte = 0x21
    const val FRAME_CALL_SIGNAL: Byte = 0x22

    // Remote camera video & exposure/quality control
    const val FRAME_VIDEO: Byte = 0x30
    const val FRAME_VIDEO_CONTROL: Byte = 0x31
    const val FRAME_VIDEO_STATE: Byte = 0x32
    const val FRAME_VIDEO_H264: Byte = 0x35

    // Remote child screen night-light / brightness control
    const val FRAME_CHILD_LIGHT_CONTROL: Byte = 0x33
    const val FRAME_CHILD_LIGHT_STATE: Byte = 0x34

    // Remote child rear flashlight control (opt-in & tested on child device first)
    const val FRAME_CHILD_FLASH_CONTROL: Byte = 0x36
    const val FRAME_CHILD_FLASH_STATE: Byte = 0x37

    const val LIGHT_COLOR_RED = "red"
    const val LIGHT_COLOR_WHITE = "white"

    // Video packet header flags (supports both hardware HEVC/H.265 and H.264/AVC)
    const val H264_FLAG_CONFIG = 0x01
    const val H264_FLAG_KEYFRAME = 0x02
    const val H264_FLAG_FRONT = 0x04
    const val VIDEO_FLAG_HEVC = 0x08

    const val VIDEO_CODEC_AVC = "avc"
    const val VIDEO_CODEC_HEVC = "hevc"

    const val AUDIO_CODEC_ULAW = "ulaw"
    const val AUDIO_CODEC_OPUS = "opus"

    // Speak-to-child-room talkback (plays on child speaker + notifies/routes to other parents)
    const val FRAME_CHILD_SPEAK_AUDIO: Byte = 0x40
    const val FRAME_CHILD_SPEAK_STATE: Byte = 0x41

    const val TARGET_ALL_PARENTS = "*"

    const val INTERCOM_MODE_PTT = "ptt"
    const val INTERCOM_MODE_CALL = "call"
    const val INTERCOM_MODE_CHILD_SPEAK = "child_speak"

    const val CALL_INVITE = "INVITE"
    const val CALL_ACCEPT = "ACCEPT"
    const val CALL_DECLINE = "DECLINE"
    const val CALL_CANCEL = "CANCEL"
    const val CALL_END = "END"

    const val CAMERA_BACK = "back"
    const val CAMERA_FRONT = "front"

    const val QUALITY_AUTO = "auto"
    const val QUALITY_LOW = "low"
    const val QUALITY_MEDIUM = "medium"
    const val QUALITY_HIGH = "high"
    const val QUALITY_MAX = "max"

    // Auth result statuses
    const val STATUS_OK = "OK"
    const val STATUS_PIN_REQUIRED = "PIN_REQUIRED"
    const val STATUS_INVALID_PIN = "INVALID_PIN"
    const val STATUS_RATE_LIMITED = "RATE_LIMITED"

    val EMPTY_PAYLOAD = ByteArray(0)

    private val secureRandom = SecureRandom()

    data class Frame(val type: Byte, val payload: ByteArray)

    data class ListenerInfo(val id: String, val name: String)

    data class ServerHello(
        val childId: String,
        val childName: String,
        val pinRequired: Boolean,
        val nonce: String,
        val sampleRate: Int,
        val audioCodec: String = AUDIO_CODEC_ULAW,
        val cameraAvailable: Boolean = false,
        val cameraActive: Boolean = false,
        val cameraFacing: String = CAMERA_BACK,
        val hevcSupported: Boolean = false,
        val lightBrightness: Int = 0,
        val lightTemporary: Boolean = true,
        val lightColor: String = LIGHT_COLOR_RED,
        val flashAllowed: Boolean = false,
        val flashLevel: Int = 0,
        val flashMaxLevel: Int = 1,
        val flashTemporary: Boolean = true
    ) {
        fun toJsonBytes(): ByteArray {
            val obj = JSONObject()
                .put("childId", childId)
                .put("childName", childName)
                .put("pinRequired", pinRequired)
                .put("nonce", nonce)
                .put("sampleRate", sampleRate)
                .put("audioCodec", audioCodec)
                .put("cameraAvailable", cameraAvailable)
                .put("cameraActive", cameraActive)
                .put("cameraFacing", cameraFacing)
                .put("hevcSupported", hevcSupported)
                .put("lightBrightness", lightBrightness)
                .put("lightTemporary", lightTemporary)
                .put("lightColor", lightColor)
                .put("flashAllowed", flashAllowed)
                .put("flashLevel", flashLevel)
                .put("flashMaxLevel", flashMaxLevel)
                .put("flashTemporary", flashTemporary)
            return obj.toString().toByteArray(Charsets.UTF_8)
        }

        companion object {
            fun fromJsonBytes(bytes: ByteArray): ServerHello {
                val obj = JSONObject(String(bytes, Charsets.UTF_8))
                val color = obj.optString("lightColor", LIGHT_COLOR_RED)
                val aCodec = obj.optString("audioCodec", AUDIO_CODEC_ULAW)
                return ServerHello(
                    childId = obj.optString("childId", ""),
                    childName = obj.optString("childName", "Child Device"),
                    pinRequired = obj.optBoolean("pinRequired", false),
                    nonce = obj.optString("nonce", ""),
                    sampleRate = obj.optInt("sampleRate", AudioCodecDefines.FREQUENCY),
                    audioCodec = if (aCodec == AUDIO_CODEC_OPUS) AUDIO_CODEC_OPUS else AUDIO_CODEC_ULAW,
                    cameraAvailable = obj.optBoolean("cameraAvailable", false),
                    cameraActive = obj.optBoolean("cameraActive", false),
                    cameraFacing = obj.optString("cameraFacing", CAMERA_BACK),
                    hevcSupported = obj.optBoolean("hevcSupported", false),
                    lightBrightness = obj.optInt("lightBrightness", 0),
                    lightTemporary = obj.optBoolean("lightTemporary", true),
                    lightColor = if (color == LIGHT_COLOR_WHITE) LIGHT_COLOR_WHITE else LIGHT_COLOR_RED,
                    flashAllowed = obj.optBoolean("flashAllowed", false),
                    flashLevel = obj.optInt("flashLevel", 0).coerceAtLeast(0),
                    flashMaxLevel = obj.optInt("flashMaxLevel", 1).coerceAtLeast(1),
                    flashTemporary = obj.optBoolean("flashTemporary", true)
                )
            }
        }
    }

    data class ClientAuth(
        val clientId: String,
        val deviceName: String,
        val authToken: String? = null,
        val pinProof: String? = null,
        val hevcSupported: Boolean = false
    ) {
        fun toJsonBytes(): ByteArray {
            val obj = JSONObject()
                .put("clientId", clientId)
                .put("deviceName", deviceName)
                .put("hevcSupported", hevcSupported)
            if (!authToken.isNullOrEmpty()) {
                obj.put("authToken", authToken)
            }
            if (!pinProof.isNullOrEmpty()) {
                obj.put("pinProof", pinProof)
            }
            return obj.toString().toByteArray(Charsets.UTF_8)
        }

        companion object {
            fun fromJsonBytes(bytes: ByteArray): ClientAuth {
                val obj = JSONObject(String(bytes, Charsets.UTF_8))
                return ClientAuth(
                    clientId = obj.optString("clientId", ""),
                    deviceName = obj.optString("deviceName", "Parent Device").ifBlank { "Parent Device" },
                    authToken = obj.optString("authToken", "").ifBlank { null },
                    pinProof = obj.optString("pinProof", "").ifBlank { null },
                    hevcSupported = obj.optBoolean("hevcSupported", false)
                )
            }
        }
    }

    data class AuthResult(
        val status: String,
        val authToken: String? = null,
        val retryAfterSec: Int = 0,
        val message: String? = null
    ) {
        fun toJsonBytes(): ByteArray {
            val obj = JSONObject().put("status", status)
            if (!authToken.isNullOrEmpty()) {
                obj.put("authToken", authToken)
            }
            if (retryAfterSec > 0) {
                obj.put("retryAfterSec", retryAfterSec)
            }
            if (!message.isNullOrEmpty()) {
                obj.put("message", message)
            }
            return obj.toString().toByteArray(Charsets.UTF_8)
        }

        companion object {
            fun fromJsonBytes(bytes: ByteArray): AuthResult {
                val obj = JSONObject(String(bytes, Charsets.UTF_8))
                return AuthResult(
                    status = obj.optString("status", STATUS_PIN_REQUIRED),
                    authToken = obj.optString("authToken", "").ifBlank { null },
                    retryAfterSec = obj.optInt("retryAfterSec", 0),
                    message = obj.optString("message", "").ifBlank { null }
                )
            }
        }
    }

    fun encodeListenersUpdate(listeners: List<ListenerInfo>): ByteArray {
        val arr = JSONArray()
        for (listener in listeners) {
            arr.put(
                JSONObject()
                    .put("id", listener.id)
                    .put("name", listener.name)
            )
        }
        return JSONObject().put("listeners", arr).toString().toByteArray(Charsets.UTF_8)
    }

    fun decodeListenersUpdate(bytes: ByteArray): List<ListenerInfo> {
        val obj = JSONObject(String(bytes, Charsets.UTF_8))
        val arr = obj.optJSONArray("listeners") ?: return emptyList()
        val result = ArrayList<ListenerInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val id = item.optString("id", "")
            val name = item.optString("name", "Parent Device")
            if (id.isNotEmpty()) {
                result.add(ListenerInfo(id, name))
            }
        }
        return result
    }

    // --- Parent-to-Parent Intercom & Call Helpers ---

    data class IntercomStateMsg(
        val peerId: String,
        val peerName: String = "",
        val active: Boolean,
        val mode: String = INTERCOM_MODE_PTT
    )

    data class CallSignalMsg(
        val peerId: String,
        val peerName: String = "",
        val action: String
    )

    fun encodeIntercomAudio(peerId: String, audio: ByteArray, audioLen: Int = audio.size): ByteArray {
        val idBytes = peerId.toByteArray(Charsets.UTF_8)
        val idLen = idBytes.size.coerceAtMost(255)
        val out = ByteArray(1 + idLen + audioLen)
        out[0] = idLen.toByte()
        System.arraycopy(idBytes, 0, out, 1, idLen)
        if (audioLen > 0) {
            System.arraycopy(audio, 0, out, 1 + idLen, audioLen)
        }
        return out
    }

    fun decodeIntercomAudio(payload: ByteArray): Pair<String, ByteArray>? {
        if (payload.isEmpty()) return null
        val idLen = payload[0].toInt() and 0xFF
        if (1 + idLen > payload.size) return null
        val peerId = String(payload, 1, idLen, Charsets.UTF_8)
        val audioLen = payload.size - (1 + idLen)
        val audio = if (audioLen > 0) {
            payload.copyOfRange(1 + idLen, payload.size)
        } else {
            EMPTY_PAYLOAD
        }
        return peerId to audio
    }

    fun encodeClientIntercomState(targetId: String, active: Boolean, mode: String): ByteArray {
        return JSONObject()
            .put("targetId", targetId)
            .put("active", active)
            .put("mode", mode)
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    fun decodeClientIntercomState(bytes: ByteArray): IntercomStateMsg {
        val obj = JSONObject(String(bytes, Charsets.UTF_8))
        return IntercomStateMsg(
            peerId = obj.optString("targetId", TARGET_ALL_PARENTS),
            active = obj.optBoolean("active", false),
            mode = obj.optString("mode", INTERCOM_MODE_PTT)
        )
    }

    fun encodeRelayedIntercomState(fromId: String, fromName: String, active: Boolean, mode: String): ByteArray {
        return JSONObject()
            .put("fromId", fromId)
            .put("fromName", fromName)
            .put("active", active)
            .put("mode", mode)
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    fun decodeRelayedIntercomState(bytes: ByteArray): IntercomStateMsg {
        val obj = JSONObject(String(bytes, Charsets.UTF_8))
        return IntercomStateMsg(
            peerId = obj.optString("fromId", ""),
            peerName = obj.optString("fromName", "Parent"),
            active = obj.optBoolean("active", false),
            mode = obj.optString("mode", INTERCOM_MODE_PTT)
        )
    }

    fun encodeClientCallSignal(targetId: String, action: String): ByteArray {
        return JSONObject()
            .put("targetId", targetId)
            .put("action", action)
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    fun decodeClientCallSignal(bytes: ByteArray): CallSignalMsg {
        val obj = JSONObject(String(bytes, Charsets.UTF_8))
        return CallSignalMsg(
            peerId = obj.optString("targetId", ""),
            action = obj.optString("action", "")
        )
    }

    fun encodeRelayedCallSignal(fromId: String, fromName: String, action: String): ByteArray {
        return JSONObject()
            .put("fromId", fromId)
            .put("fromName", fromName)
            .put("action", action)
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    fun decodeRelayedCallSignal(bytes: ByteArray): CallSignalMsg {
        val obj = JSONObject(String(bytes, Charsets.UTF_8))
        return CallSignalMsg(
            peerId = obj.optString("fromId", ""),
            peerName = obj.optString("fromName", "Parent"),
            action = obj.optString("action", "")
        )
    }

    // --- Remote Camera Video, Quality & Exposure Helpers ---

    data class QualityOption(
        val id: String,
        val label: String
    )

    data class VideoControlMsg(
        val enabled: Boolean,
        val facing: String = CAMERA_BACK,
        val quality: String = QUALITY_AUTO,
        val exposure: Int? = null
    )

    data class VideoStateMsg(
        val available: Boolean,
        val active: Boolean,
        val facing: String = CAMERA_BACK,
        val quality: String = QUALITY_AUTO,
        val activeResolution: String = "",
        val videoCodec: String = VIDEO_CODEC_AVC,
        val availableQualities: List<QualityOption> = emptyList(),
        val exposureMin: Int = 0,
        val exposureMax: Int = 0,
        val exposureCurrent: Int = 0,
        val error: String? = null
    )

    data class DecodedVideoFrame(
        val rotationDegrees: Int,
        val isFront: Boolean,
        val jpegBytes: ByteArray
    )

    data class H264Packet(
        val isConfig: Boolean,
        val isKeyFrame: Boolean,
        val isFront: Boolean,
        val isHevc: Boolean = false,
        val rotationDegrees: Int,
        val width: Int,
        val height: Int,
        val presentationTimeUs: Long,
        val data: ByteArray
    )

    fun encodeH264Packet(
        isConfig: Boolean,
        isKeyFrame: Boolean,
        isFront: Boolean,
        isHevc: Boolean = false,
        rotationDegrees: Int,
        width: Int,
        height: Int,
        presentationTimeUs: Long,
        data: ByteArray
    ): ByteArray {
        var flags = 0
        if (isConfig) flags = flags or H264_FLAG_CONFIG
        if (isKeyFrame) flags = flags or H264_FLAG_KEYFRAME
        if (isFront) flags = flags or H264_FLAG_FRONT
        if (isHevc) flags = flags or VIDEO_FLAG_HEVC
        val rotCode = ((rotationDegrees % 360 + 360) % 360) / 90

        val out = ByteArray(14 + data.size)
        out[0] = flags.toByte()
        out[1] = (rotCode and 0x03).toByte()
        out[2] = ((width ushr 8) and 0xFF).toByte()
        out[3] = (width and 0xFF).toByte()
        out[4] = ((height ushr 8) and 0xFF).toByte()
        out[5] = (height and 0xFF).toByte()
        for (i in 0 until 8) {
            out[6 + i] = ((presentationTimeUs ushr (56 - i * 8)) and 0xFF).toByte()
        }
        System.arraycopy(data, 0, out, 14, data.size)
        return out
    }

    fun decodeH264Packet(payload: ByteArray): H264Packet? {
        if (payload.size <= 14) return null
        val flags = payload[0].toInt() and 0xFF
        val rotationDegrees = (payload[1].toInt() and 0x03) * 90
        val width = ((payload[2].toInt() and 0xFF) shl 8) or (payload[3].toInt() and 0xFF)
        val height = ((payload[4].toInt() and 0xFF) shl 8) or (payload[5].toInt() and 0xFF)
        var pts = 0L
        for (i in 0 until 8) {
            pts = (pts shl 8) or (payload[6 + i].toLong() and 0xFF)
        }
        val data = payload.copyOfRange(14, payload.size)
        return H264Packet(
            isConfig = (flags and H264_FLAG_CONFIG) != 0,
            isKeyFrame = (flags and H264_FLAG_KEYFRAME) != 0,
            isFront = (flags and H264_FLAG_FRONT) != 0,
            isHevc = (flags and VIDEO_FLAG_HEVC) != 0,
            rotationDegrees = rotationDegrees,
            width = width,
            height = height,
            presentationTimeUs = pts,
            data = data
        )
    }

    fun isH264ConfigFrame(payload: ByteArray): Boolean {
        return payload.isNotEmpty() && ((payload[0].toInt() and H264_FLAG_CONFIG) != 0)
    }

    fun isH264KeyFrame(payload: ByteArray): Boolean {
        return payload.isNotEmpty() && ((payload[0].toInt() and H264_FLAG_KEYFRAME) != 0)
    }

    fun encodeVideoFrame(rotationDegrees: Int, isFront: Boolean, jpegBytes: ByteArray): ByteArray {
        val rotCode = ((rotationDegrees % 360 + 360) % 360) / 90
        val out = ByteArray(2 + jpegBytes.size)
        out[0] = (rotCode and 0x03).toByte()
        out[1] = if (isFront) 1 else 0
        System.arraycopy(jpegBytes, 0, out, 2, jpegBytes.size)
        return out
    }

    fun decodeVideoFrame(payload: ByteArray): DecodedVideoFrame? {
        if (payload.size <= 2) return null
        val rotationDegrees = (payload[0].toInt() and 0x03) * 90
        val isFront = payload[1].toInt() != 0
        val jpeg = payload.copyOfRange(2, payload.size)
        return DecodedVideoFrame(rotationDegrees, isFront, jpeg)
    }

    fun encodeVideoControl(
        enabled: Boolean,
        facing: String,
        quality: String = QUALITY_AUTO,
        exposure: Int? = null
    ): ByteArray {
        val obj = JSONObject()
            .put("enabled", enabled)
            .put("facing", facing)
            .put("quality", quality)
        if (exposure != null) {
            obj.put("exposure", exposure)
        }
        return obj.toString().toByteArray(Charsets.UTF_8)
    }

    fun decodeVideoControl(bytes: ByteArray): VideoControlMsg {
        val obj = JSONObject(String(bytes, Charsets.UTF_8))
        val facing = obj.optString("facing", CAMERA_BACK)
        val quality = obj.optString("quality", QUALITY_AUTO)
        val exposure = if (obj.has("exposure")) obj.optInt("exposure") else null
        return VideoControlMsg(
            enabled = obj.optBoolean("enabled", false),
            facing = if (facing == CAMERA_FRONT) CAMERA_FRONT else CAMERA_BACK,
            quality = quality,
            exposure = exposure
        )
    }

    fun encodeVideoState(state: VideoStateMsg): ByteArray {
        val qArr = JSONArray()
        for (q in state.availableQualities) {
            qArr.put(JSONObject().put("id", q.id).put("label", q.label))
        }
        val obj = JSONObject()
            .put("available", state.available)
            .put("active", state.active)
            .put("facing", state.facing)
            .put("quality", state.quality)
            .put("activeResolution", state.activeResolution)
            .put("videoCodec", state.videoCodec)
            .put("availableQualities", qArr)
            .put("exposureMin", state.exposureMin)
            .put("exposureMax", state.exposureMax)
            .put("exposureCurrent", state.exposureCurrent)
        if (!state.error.isNullOrBlank()) {
            obj.put("error", state.error)
        }
        return obj.toString().toByteArray(Charsets.UTF_8)
    }

    fun decodeVideoState(bytes: ByteArray): VideoStateMsg {
        val obj = JSONObject(String(bytes, Charsets.UTF_8))
        val facing = obj.optString("facing", CAMERA_BACK)
        val qArr = obj.optJSONArray("availableQualities")
        val qualities = ArrayList<QualityOption>()
        if (qArr != null) {
            for (i in 0 until qArr.length()) {
                val item = qArr.optJSONObject(i) ?: continue
                val id = item.optString("id", "")
                val label = item.optString("label", "")
                if (id.isNotEmpty() && label.isNotEmpty()) {
                    qualities.add(QualityOption(id, label))
                }
            }
        }
        return VideoStateMsg(
            available = obj.optBoolean("available", false),
            active = obj.optBoolean("active", false),
            facing = if (facing == CAMERA_FRONT) CAMERA_FRONT else CAMERA_BACK,
            quality = obj.optString("quality", QUALITY_AUTO),
            activeResolution = obj.optString("activeResolution", ""),
            videoCodec = if (obj.optString("videoCodec", VIDEO_CODEC_AVC) == VIDEO_CODEC_HEVC) {
                VIDEO_CODEC_HEVC
            } else {
                VIDEO_CODEC_AVC
            },
            availableQualities = qualities,
            exposureMin = obj.optInt("exposureMin", 0),
            exposureMax = obj.optInt("exposureMax", 0),
            exposureCurrent = obj.optInt("exposureCurrent", 0),
            error = obj.optString("error", "").ifBlank { null }
        )
    }

    // --- Remote Child Screen Brightness / Night-Light Helpers ---

    data class ChildLightControlMsg(
        val brightness: Int,
        val temporary: Boolean,
        val durationSec: Int = 30,
        val color: String = LIGHT_COLOR_RED
    )

    data class ChildLightStateMsg(
        val brightness: Int,
        val temporary: Boolean,
        val color: String = LIGHT_COLOR_RED
    )

    fun encodeChildLightControl(
        brightness: Int,
        temporary: Boolean,
        durationSec: Int = 30,
        color: String = LIGHT_COLOR_RED
    ): ByteArray {
        val safeColor = if (color == LIGHT_COLOR_WHITE) LIGHT_COLOR_WHITE else LIGHT_COLOR_RED
        return JSONObject()
            .put("brightness", brightness.coerceIn(0, 100))
            .put("temporary", temporary)
            .put("durationSec", durationSec.coerceIn(5, 300))
            .put("color", safeColor)
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    fun decodeChildLightControl(bytes: ByteArray): ChildLightControlMsg {
        val obj = JSONObject(String(bytes, Charsets.UTF_8))
        val color = obj.optString("color", LIGHT_COLOR_RED)
        return ChildLightControlMsg(
            brightness = obj.optInt("brightness", 0).coerceIn(0, 100),
            temporary = obj.optBoolean("temporary", true),
            durationSec = obj.optInt("durationSec", 30).coerceIn(5, 300),
            color = if (color == LIGHT_COLOR_WHITE) LIGHT_COLOR_WHITE else LIGHT_COLOR_RED
        )
    }

    fun encodeChildLightState(
        brightness: Int,
        temporary: Boolean,
        color: String = LIGHT_COLOR_RED
    ): ByteArray {
        val safeColor = if (color == LIGHT_COLOR_WHITE) LIGHT_COLOR_WHITE else LIGHT_COLOR_RED
        return JSONObject()
            .put("brightness", brightness.coerceIn(0, 100))
            .put("temporary", temporary)
            .put("color", safeColor)
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    fun decodeChildLightState(bytes: ByteArray): ChildLightStateMsg {
        val obj = JSONObject(String(bytes, Charsets.UTF_8))
        val color = obj.optString("color", LIGHT_COLOR_RED)
        return ChildLightStateMsg(
            brightness = obj.optInt("brightness", 0).coerceIn(0, 100),
            temporary = obj.optBoolean("temporary", true),
            color = if (color == LIGHT_COLOR_WHITE) LIGHT_COLOR_WHITE else LIGHT_COLOR_RED
        )
    }

    // --- Remote Child Rear Flashlight Helpers ---

    data class ChildFlashControlMsg(
        val level: Int,
        val temporary: Boolean,
        val durationSec: Int = 30
    )

    data class ChildFlashStateMsg(
        val allowed: Boolean,
        val level: Int,
        val maxLevel: Int,
        val temporary: Boolean
    )

    fun encodeChildFlashControl(
        level: Int,
        temporary: Boolean,
        durationSec: Int = 30
    ): ByteArray {
        return JSONObject()
            .put("level", level.coerceAtLeast(0))
            .put("temporary", temporary)
            .put("durationSec", durationSec.coerceIn(5, 300))
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    fun decodeChildFlashControl(bytes: ByteArray): ChildFlashControlMsg {
        val obj = JSONObject(String(bytes, Charsets.UTF_8))
        return ChildFlashControlMsg(
            level = obj.optInt("level", 0).coerceAtLeast(0),
            temporary = obj.optBoolean("temporary", true),
            durationSec = obj.optInt("durationSec", 30).coerceIn(5, 300)
        )
    }

    fun encodeChildFlashState(
        allowed: Boolean,
        level: Int,
        maxLevel: Int,
        temporary: Boolean
    ): ByteArray {
        return JSONObject()
            .put("allowed", allowed)
            .put("level", level.coerceAtLeast(0))
            .put("maxLevel", maxLevel.coerceAtLeast(1))
            .put("temporary", temporary)
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    fun decodeChildFlashState(bytes: ByteArray): ChildFlashStateMsg {
        val obj = JSONObject(String(bytes, Charsets.UTF_8))
        return ChildFlashStateMsg(
            allowed = obj.optBoolean("allowed", false),
            level = obj.optInt("level", 0).coerceAtLeast(0),
            maxLevel = obj.optInt("maxLevel", 1).coerceAtLeast(1),
            temporary = obj.optBoolean("temporary", true)
        )
    }

    // --- Talk-to-Baby-Room State Helpers ---

    fun encodeChildSpeakState(active: Boolean): ByteArray {
        return JSONObject().put("active", active).toString().toByteArray(Charsets.UTF_8)
    }

    fun decodeChildSpeakState(bytes: ByteArray): Boolean {
        return JSONObject(String(bytes, Charsets.UTF_8)).optBoolean("active", false)
    }

    // --- Wire I/O (1-byte type + 4-byte unsigned length + payload) ---

    @Throws(IOException::class)
    fun writeMagicHeader(out: OutputStream) {
        out.write(MAGIC_HEADER)
        out.flush()
    }

    @Throws(IOException::class)
    fun readAndVerifyMagicHeader(input: DataInputStream): Boolean {
        val header = ByteArray(MAGIC_HEADER.size)
        return try {
            input.readFully(header)
            header.contentEquals(MAGIC_HEADER)
        } catch (e: EOFException) {
            false
        }
    }

    @Throws(IOException::class)
    fun writeFrame(out: OutputStream, type: Byte, payload: ByteArray, length: Int = payload.size) {
        require(length in 0..MAX_FRAME_BYTES) { "Frame payload length out of range: $length" }
        val header = byteArrayOf(
            type,
            ((length ushr 24) and 0xFF).toByte(),
            ((length ushr 16) and 0xFF).toByte(),
            ((length ushr 8) and 0xFF).toByte(),
            (length and 0xFF).toByte()
        )
        out.write(header)
        if (length > 0) {
            out.write(payload, 0, length)
        }
        out.flush()
    }

    @Throws(IOException::class)
    fun readFrame(input: DataInputStream): Frame? {
        val typeByte = try {
            input.readByte()
        } catch (e: EOFException) {
            return null
        }
        val length = input.readInt()
        if (length < 0 || length > MAX_FRAME_BYTES) {
            throw IOException("Invalid frame payload length: $length")
        }
        val payload = if (length == 0) EMPTY_PAYLOAD else ByteArray(length).also { input.readFully(it) }
        return Frame(typeByte, payload)
    }

    fun generateRandomHex(numBytes: Int = 32): String {
        val bytes = ByteArray(numBytes)
        secureRandom.nextBytes(bytes)
        return bytesToHex(bytes)
    }

    fun computePinProof(pin: String, nonceHex: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        val keySpec = SecretKeySpec(pin.toByteArray(Charsets.UTF_8), "HmacSHA256")
        mac.init(keySpec)
        val digest = mac.doFinal("CM02:$nonceHex".toByteArray(Charsets.UTF_8))
        return bytesToHex(digest)
    }

    fun constantTimeEquals(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        return MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val hexChars = "0123456789abcdef"
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(hexChars[v ushr 4])
            sb.append(hexChars[v and 0x0F])
        }
        return sb.toString()
    }
}
