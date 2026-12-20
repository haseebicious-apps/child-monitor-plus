/*
 * This file is part of Child Monitor (v2.0 fork).
 * Modified 2026: Added framed binary protocol, HMAC-SHA256 PIN challenge-response,
 * trusted-device tokens, heartbeats, and multi-listener presence updates.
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

    val MAGIC_HEADER: ByteArray = byteArrayOf(
        'C'.code.toByte(),
        'M'.code.toByte(),
        '0'.code.toByte(),
        '2'.code.toByte(),
        1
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

    // Parent <-> Parent intercom & call frames (relayed by Child, NEVER played in baby's room)
    const val FRAME_INTERCOM_AUDIO: Byte = 0x20
    const val FRAME_INTERCOM_STATE: Byte = 0x21
    const val FRAME_CALL_SIGNAL: Byte = 0x22

    const val TARGET_ALL_PARENTS = "*"

    const val INTERCOM_MODE_PTT = "ptt"
    const val INTERCOM_MODE_CALL = "call"

    const val CALL_INVITE = "INVITE"
    const val CALL_ACCEPT = "ACCEPT"
    const val CALL_DECLINE = "DECLINE"
    const val CALL_CANCEL = "CANCEL"
    const val CALL_END = "END"

    // Remote camera video frames (Child <-> Parent)
    const val FRAME_VIDEO: Byte = 0x30
    const val FRAME_VIDEO_CONTROL: Byte = 0x31
    const val FRAME_VIDEO_STATE: Byte = 0x32

    const val CAMERA_BACK = "back"
    const val CAMERA_FRONT = "front"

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
        val cameraAvailable: Boolean = false,
        val cameraActive: Boolean = false,
        val cameraFacing: String = CAMERA_BACK
    ) {
        fun toJsonBytes(): ByteArray {
            val obj = JSONObject()
                .put("childId", childId)
                .put("childName", childName)
                .put("pinRequired", pinRequired)
                .put("nonce", nonce)
                .put("sampleRate", sampleRate)
                .put("cameraAvailable", cameraAvailable)
                .put("cameraActive", cameraActive)
                .put("cameraFacing", cameraFacing)
            return obj.toString().toByteArray(Charsets.UTF_8)
        }

        companion object {
            fun fromJsonBytes(bytes: ByteArray): ServerHello {
                val obj = JSONObject(String(bytes, Charsets.UTF_8))
                return ServerHello(
                    childId = obj.optString("childId", ""),
                    childName = obj.optString("childName", "Child Device"),
                    pinRequired = obj.optBoolean("pinRequired", false),
                    nonce = obj.optString("nonce", ""),
                    sampleRate = obj.optInt("sampleRate", AudioCodecDefines.FREQUENCY),
                    cameraAvailable = obj.optBoolean("cameraAvailable", false),
                    cameraActive = obj.optBoolean("cameraActive", false),
                    cameraFacing = obj.optString("cameraFacing", CAMERA_BACK)
                )
            }
        }
    }

    data class ClientAuth(
        val clientId: String,
        val deviceName: String,
        val authToken: String? = null,
        val pinProof: String? = null
    ) {
        fun toJsonBytes(): ByteArray {
            val obj = JSONObject()
                .put("clientId", clientId)
                .put("deviceName", deviceName)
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
                    pinProof = obj.optString("pinProof", "").ifBlank { null }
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

    // --- Remote Camera Video Helpers ---

    data class VideoControlMsg(
        val enabled: Boolean,
        val facing: String = CAMERA_BACK
    )

    data class VideoStateMsg(
        val available: Boolean,
        val active: Boolean,
        val facing: String = CAMERA_BACK,
        val error: String? = null
    )

    data class DecodedVideoFrame(
        val rotationDegrees: Int,
        val isFront: Boolean,
        val jpegBytes: ByteArray
    )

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

    fun encodeVideoControl(enabled: Boolean, facing: String): ByteArray {
        return JSONObject()
            .put("enabled", enabled)
            .put("facing", facing)
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    fun decodeVideoControl(bytes: ByteArray): VideoControlMsg {
        val obj = JSONObject(String(bytes, Charsets.UTF_8))
        val facing = obj.optString("facing", CAMERA_BACK)
        return VideoControlMsg(
            enabled = obj.optBoolean("enabled", false),
            facing = if (facing == CAMERA_FRONT) CAMERA_FRONT else CAMERA_BACK
        )
    }

    fun encodeVideoState(state: VideoStateMsg): ByteArray {
        val obj = JSONObject()
            .put("available", state.available)
            .put("active", state.active)
            .put("facing", state.facing)
        if (!state.error.isNullOrBlank()) {
            obj.put("error", state.error)
        }
        return obj.toString().toByteArray(Charsets.UTF_8)
    }

    fun decodeVideoState(bytes: ByteArray): VideoStateMsg {
        val obj = JSONObject(String(bytes, Charsets.UTF_8))
        val facing = obj.optString("facing", CAMERA_BACK)
        return VideoStateMsg(
            available = obj.optBoolean("available", false),
            active = obj.optBoolean("active", false),
            facing = if (facing == CAMERA_FRONT) CAMERA_FRONT else CAMERA_BACK,
            error = obj.optString("error", "").ifBlank { null }
        )
    }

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
        require(length in 0..65535) { "Frame payload length out of range: $length" }
        val header = byteArrayOf(
            type,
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
        val length = input.readUnsignedShort()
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
