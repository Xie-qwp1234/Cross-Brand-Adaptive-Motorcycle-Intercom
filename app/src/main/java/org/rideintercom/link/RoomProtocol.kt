package org.rideintercom.link

import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.UUID
import java.security.SecureRandom
import java.security.MessageDigest
import javax.crypto.Mac
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal const val RELAY_PORT = 8765
internal const val MAX_PARTICIPANTS = 4
internal const val MAX_RIDE_PARTICIPANTS = 16
internal const val MAX_RIDE_BLUETOOTH_GUESTS = 3
internal const val MAX_WIRE_BYTES = 32_768
internal val idPattern = Regex("[A-Za-z0-9_-]{22}")
private val tokenPattern = Regex("[A-Za-z0-9_-]{43}")
private val random = SecureRandom()
private val encoder = Base64.getUrlEncoder().withoutPadding()
private val decoder = Base64.getUrlDecoder()

private fun randomBytes(size: Int) = ByteArray(size).also(random::nextBytes)
internal fun newId(): String = encoder.encodeToString(randomBytes(16))

internal class Invitation private constructor(
    val room: String,
    private val secret: ByteArray,
    private val encoded: String,
    val unpairedService: UUID? = null,
) {
    fun code(): String = encoded
    fun cipher(): RoomCipher = RoomCipher(room, secret)

    fun rideSignalingRoom(distributed: Boolean = false): String {
        val scheme = if (distributed) "ride-peer/2" else "ride-data/1"
        return encoder.encodeToString(
            MessageDigest.getInstance("SHA-256").digest("$scheme|$room".toByteArray()).copyOf(16),
        )
    }

    fun bluetoothKey(from: String, to: String): SecretKeySpec =
        SecretKeySpec(derive(secret, "ride-rfcomm/1|$room|$from|$to"), "AES")

    companion object {
        fun create(): Invitation = compact(randomBytes(16))

        fun parse(code: String): Invitation {
            val normalized = code.trim()
            if (idPattern.matches(normalized)) {
                val seed = decoder.decode(normalized)
                require(encoder.encodeToString(seed) == normalized) { "請輸入有效的房間邀請碼" }
                return compact(seed)
            }
            val parts = normalized.split('.', limit = 3)
            require(parts.size == 2 && idPattern.matches(parts[0]) && tokenPattern.matches(parts[1])) {
                "請輸入有效的房間邀請碼"
            }
            return Invitation(parts[0], decoder.decode(parts[1]), normalized)
        }

        private fun compact(seed: ByteArray): Invitation {
            val room = encoder.encodeToString(derive(seed, "ride-invite/2|room").copyOf(16))
            val roomSecret = derive(seed, "ride-invite/2|secret")
            val service = ByteBuffer.wrap(derive(seed, "ride-invite/2|rfcomm"))
            return Invitation(room, roomSecret, encoder.encodeToString(seed), UUID(service.long, service.long))
        }

        private fun derive(key: ByteArray, purpose: String): ByteArray = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(key, "HmacSHA256"))
        }.doFinal(purpose.toByteArray(Charsets.UTF_8))
    }
}

internal data class SignalFrame(val sender: String, val recipient: String, val nonce: String, val body: String) {
    fun json(): JSONObject = JSONObject().put("type", "signal").put("from", sender)
        .put("to", recipient).put("nonce", nonce).put("body", body)

    companion object {
        fun parse(json: JSONObject): SignalFrame? {
            val frame = SignalFrame(json.optString("from"), json.optString("to"),
                json.optString("nonce"), json.optString("body"))
            return frame.takeIf { idPattern.matches(it.sender) &&
                (it.recipient == "*" || idPattern.matches(it.recipient)) &&
                it.nonce.length == 16 && it.body.length in 22 until MAX_WIRE_BYTES }
        }
    }
}

internal class RoomCipher(private val room: String, key: ByteArray) {
    private val secret = SecretKeySpec(key, "AES")
    private val seen = LinkedHashSet<String>()

    fun seal(sender: String, recipient: String, payload: JSONObject): SignalFrame {
        val nonce = randomBytes(12)
        val cipher = cipher(Cipher.ENCRYPT_MODE, nonce, sender, recipient)
        return SignalFrame(sender, recipient, encoder.encodeToString(nonce),
            encoder.encodeToString(cipher.doFinal(payload.toString().toByteArray(Charsets.UTF_8))))
    }

    fun open(frame: SignalFrame, self: String): JSONObject? {
        if (frame.sender == self || frame.recipient !in listOf(self, "*") || frame.nonce in seen) return null
        return runCatching {
            val cipher = cipher(Cipher.DECRYPT_MODE, decoder.decode(frame.nonce), frame.sender, frame.recipient)
            val payload = JSONObject(cipher.doFinal(decoder.decode(frame.body)).toString(Charsets.UTF_8))
            if (seen.size >= 8192) seen.remove(seen.first())
            seen.add(frame.nonce)
            payload
        }.getOrNull()
    }

    private fun cipher(mode: Int, nonce: ByteArray, from: String, to: String): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, secret, GCMParameterSpec(128, nonce))
            updateAAD("rideintercom/1|$room|$from|$to".toByteArray(Charsets.UTF_8))
        }
}
