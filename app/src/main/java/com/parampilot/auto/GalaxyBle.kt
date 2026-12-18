package com.parampilot.auto

import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Galaxy BLE wire protocol implementation matching Comma's starpilot galaxy_bluetooth
 * and the official companion app BleWire.kt byte-for-byte.
 */
object GalaxyBle {
    const val SERVICE_UUID = "bd490001-6dc1-4de7-a7d0-6cdb441f7650"
    const val RX_UUID = "bd490002-6dc1-4de7-a7d0-6cdb441f7650"
    const val TX_UUID = "bd490003-6dc1-4de7-a7d0-6cdb441f7650"
    const val INFO_UUID = "bd490004-6dc1-4de7-a7d0-6cdb441f7650"
    const val NOTIFY_UUID = "bd490005-6dc1-4de7-a7d0-6cdb441f7650"

    const val MAX_FRAME = 2 * 1024 * 1024

    fun uint32be(v: Int): ByteArray = byteArrayOf(
        (v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()
    )

    fun readUint32be(b: ByteArray, off: Int = 0): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Odd-length hex string" }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex character" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format("%02x", b.toInt() and 0xFF))
        return sb.toString()
    }

    /**
     * Accepts a 64-character hex key (or Comma JSON) and returns the 32-byte AES key.
     */
    fun parsePairingKey(text: String): ByteArray {
        val trimmed = text.trim()
        val keyHex: String = if (trimmed.startsWith("{")) {
            val obj = try {
                JSONObject(trimmed)
            } catch (_: Exception) {
                throw IllegalArgumentException("This isn't a Galaxy Bluetooth pairing code.")
            }
            obj.optString("key", trimmed)
        } else {
            trimmed
        }
        require(keyHex.length == 64) { "Pairing key must be 64 hex characters." }
        return hexToBytes(keyHex.lowercase())
    }

    /** Raw-deflate [plain] (no zlib wrapper), matching the bridge. */
    private fun deflateRaw(plain: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        try {
            deflater.setInput(plain)
            deflater.finish()
            val out = java.io.ByteArrayOutputStream(plain.size / 2 + 64)
            val buf = ByteArray(8192)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            check(deflater.finished()) { "deflate did not finish" }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun envelope(codec: Int, plain: ByteArray, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(5 + payload.size)
            .put(codec.toByte())
            .putInt(plain.size)
            .put(payload)
            .array()

    /**
     * Seals request JSON into length-prefixed frame: [4-byte frame len][12-byte nonce][ciphertext + tag].
     *
     * StarPort disconnect on navigation push (2026-12-18): this used
     * codec 0 (uncompressed) with the HTTP body base64-inflated
     * inside, so a phone-trip route crossed BLE as ~130 KB of
     * acked 507-byte writes, saturating the comma's shared
     * Bluetooth/Wi-Fi radio while StarPort streamed video to the
     * car (its ack timeout is 2.5 s). The bridge
     * (galaxy_bluetooth/protocol.py open_message) already accepts
     * codec 1 (raw-deflated JSON) and codec 2 (metadata + raw body
     * bytes, deflated) — the same envelopes its own seal() emits
     * for responses. Emit whichever envelope is smallest; small
     * requests stay codec 0, byte-identical to before.
     */
    fun sealRequest(
        requestJson: JSONObject,
        key: ByteArray,
        direction: String = "request",
        nonce: ByteArray = ByteArray(12).also { SecureRandom().nextBytes(it) }
    ): ByteArray {
        val json = requestJson.toString().toByteArray(Charsets.UTF_8)
        require(json.size in 1..MAX_FRAME && key.size == 32 && nonce.size == 12)

        // Pick the winning (codec, plain, payload) first; allocate
        // the envelope once. Codec 2 (raw body) first: it strictly
        // beats deflating base64 text, so codec 1 runs only when
        // there is no decodable body. Any compression failure
        // falls back to codec 0 — never abort the request.
        var codec = 0
        var plain = json
        var payload = json
        if (json.size > COMPRESS_MIN_BYTES) {
            try {
                val bodyB64 = requestJson.opt("body") as? String
                var codec2Done = false
                if (!bodyB64.isNullOrEmpty()) {
                    try {
                        val body = Base64.getDecoder().decode(bodyB64)
                        val metadata = JSONObject()
                        for (k in requestJson.keys()) {
                            if (k != "body") metadata.put(k, requestJson.get(k))
                        }
                        val metaBytes = metadata.toString().toByteArray(Charsets.UTF_8)
                        val compactPlain = ByteBuffer.allocate(4 + metaBytes.size + body.size)
                            .putInt(metaBytes.size).put(metaBytes).put(body).array()
                        if (compactPlain.size in 1..MAX_FRAME) {
                            val compactPayload = deflateRaw(compactPlain)
                            if (compactPayload.size < payload.size) {
                                codec = 2; plain = compactPlain; payload = compactPayload
                                codec2Done = true
                            }
                        }
                    } catch (_: IllegalArgumentException) {
                        // Body was not base64: codec 1 below applies.
                    }
                }
                if (!codec2Done) {
                    val deflated = deflateRaw(json)
                    if (deflated.size < json.size) {
                        codec = 1; plain = json; payload = deflated
                    }
                }
            } catch (_: Exception) {
                codec = 0; plain = json; payload = json
            }
        }
        val encoded = envelope(codec, plain, payload)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD("galaxy-ble-v1/$direction".toByteArray(Charsets.UTF_8))

        val data = nonce + cipher.doFinal(encoded)
        require(data.size <= MAX_FRAME)
        return ByteBuffer.allocate(4 + data.size).putInt(data.size).put(data).array()
    }

    /** Below this, deflate cannot pay for its own CPU on the radio path. */
    private const val COMPRESS_MIN_BYTES = 512

    /**
     * Opens sealed response frame (supports Codec 0, 1, and 2 with raw inflate).
     */
    fun openResponse(data: ByteArray, key: ByteArray, direction: String = "response"): JSONObject {
        require(data.size in 33..MAX_FRAME && key.size == 32) { "Invalid message length" }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, data.copyOfRange(0, 12)))
        cipher.updateAAD("galaxy-ble-v1/$direction".toByteArray(Charsets.UTF_8))
        val encoded = cipher.doFinal(data.copyOfRange(12, data.size))
        require(encoded.size >= 5) { "Invalid envelope" }

        val size = ByteBuffer.wrap(encoded, 1, 4).int
        require(size in 1..MAX_FRAME)
        val codec = encoded[0].toInt()

        val plaintext: ByteArray = when (codec) {
            0 -> encoded.copyOfRange(5, encoded.size).also { require(it.size == size) }
            1, 2 -> {
                val inflater = Inflater(true /* raw deflate, nowrap */)
                try {
                    inflater.setInput(encoded, 5, encoded.size - 5)
                    val result = ByteArray(size + 1)
                    var count = 0
                    while (!inflater.finished() && count < result.size) {
                        val n = inflater.inflate(result, count, result.size - count)
                        require(n > 0 || inflater.finished())
                        count += n
                    }
                    require(inflater.finished() && inflater.remaining == 0 && count == size)
                    result.copyOf(size)
                } finally {
                    inflater.end()
                }
            }
            else -> throw IllegalArgumentException("Unknown Bluetooth codec $codec")
        }

        if (codec == 2) {
            require(size >= 4)
            val metadataLen = ByteBuffer.wrap(plaintext, 0, 4).int
            require(metadataLen in 1..(size - 4))
            val metaJson = JSONObject(String(plaintext.copyOfRange(4, 4 + metadataLen), Charsets.UTF_8))
            val bodyBytes = plaintext.copyOfRange(4 + metadataLen, size)
            if (bodyBytes.isNotEmpty()) {
                metaJson.put("body", Base64.getEncoder().encodeToString(bodyBytes))
            }
            return metaJson
        }

        return JSONObject(String(plaintext, Charsets.UTF_8))
    }

    /**
     * Splits sealed frame into packets [1][seq 4-bytes][chunk].
     * [size] is the negotiated ATT MTU: the largest attribute
     * value is MTU-3 (ATT header), so a packet is at most
     * MTU-3 bytes — sizing packets at the full MTU made
     * writeCharacteristic fail to start whenever the negotiated
     * MTU was below 517 (Galaxy-over-Bluetooth black screen,
     * 2026-12-17). At the 23-byte default MTU this yields the
     * classic 20-byte packet (15 payload + 5 header).
     */
    fun packets(frame: ByteArray, size: Int): List<ByteArray> {
        val payloadSize = (size - 3 - 5).coerceIn(15, 507)
        return (frame.indices step payloadSize).mapIndexed { index, start ->
            val count = minOf(payloadSize, frame.size - start)
            ByteBuffer.allocate(5 + count).put(1).putInt(index).put(frame, start, count).array()
        }
    }

    /**
     * Reassembles TX fragments into one frame.
     */
    class FrameAssembler {
        private val data = java.io.ByteArrayOutputStream()
        private var sequence = 0
        private var expectedLength: Int? = null
        // First 4 payload bytes (length prefix), captured as they
        // arrive so append() never copies the whole buffer just to
        // learn the expected length (was O(N^2) per frame).
        private val header = ByteArray(4)
        private var headerLen = 0

        fun reset() {
            data.reset()
            sequence = 0
            expectedLength = null
            headerLen = 0
        }

        fun append(packet: ByteArray): ByteArray? {
            require(packet.size >= 6 && packet[0].toInt() == 1) { "Invalid fragment" }
            val seq = ByteBuffer.wrap(packet, 1, 4).int
            require(seq == sequence) { "Out of order fragment: got $seq, expected $sequence" }
            sequence++
            // I-19: hard cap while assembling — the declared length
            // is only validated once 4 bytes have arrived, so without
            // this a peer could stream fragments until the caller's
            // deadline, growing (and re-copying) the buffer without
            // bound.
            require(data.size() + packet.size - 5 <= MAX_FRAME + 4) {
                "Frame exceeds $MAX_FRAME-byte cap"
            }
            if (headerLen < 4) {
                val take = minOf(4 - headerLen, packet.size - 5)
                System.arraycopy(packet, 5, header, headerLen, take)
                headerLen += take
                if (headerLen == 4 && expectedLength == null) {
                    expectedLength = ByteBuffer.wrap(header, 0, 4).int
                    require(expectedLength!! in 28..MAX_FRAME)
                }
            }
            data.write(packet, 5, packet.size - 5)

            val exp = expectedLength ?: return null
            if (data.size() >= exp + 4) {
                require(data.size() == exp + 4) { "Trailing frame bytes" }
                val result = data.toByteArray().copyOfRange(4, exp + 4)
                reset()
                return result
            }
            return null
        }
    }

    data class BridgeResponse(
        val id: String,
        val status: Int,
        val headers: JSONObject,
        val body: ByteArray
    ) {
        fun bodyText(): String = String(body, Charsets.UTF_8)
        fun bodyJson(): JSONObject? = try {
            JSONObject(String(body, Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    fun buildRequest(
        id: String,
        session: String,
        counter: Long,
        path: String,
        method: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0)
    ): JSONObject {
        val o = JSONObject()
        o.put("id", id)
        o.put("session", session)
        o.put("counter", counter)
        o.put("path", path)
        o.put("method", method)
        if (headers.isNotEmpty()) {
            val h = JSONObject()
            for ((k, v) in headers) h.put(k, v)
            o.put("headers", h)
        }
        if (body.isNotEmpty()) {
            o.put("body", Base64.getEncoder().encodeToString(body))
        }
        o.put("responseCodec", 2)
        o.put("responseFlow", "read-stream")
        return o
    }

    fun parseResponse(
        json: JSONObject,
        expectId: String,
        expectSession: String,
        expectCounter: Long
    ): BridgeResponse {
        require(json.optString("id") == expectId) { "Response id mismatch" }
        require(json.optString("session") == expectSession) { "Response session mismatch" }
        require(json.optLong("counter") == expectCounter) { "Response counter mismatch" }
        val bodyB64 = json.optString("body", "")
        val body = if (bodyB64.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(bodyB64)
        return BridgeResponse(
            id = expectId,
            status = json.optInt("status", 0),
            headers = json.optJSONObject("headers") ?: JSONObject(),
            body = body
        )
    }
}
