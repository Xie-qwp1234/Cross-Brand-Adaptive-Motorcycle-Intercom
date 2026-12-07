package org.rideintercom.link

import org.json.JSONObject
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

internal class Invitation private constructor(val room: String, private val secret: String) {
    fun code(): String = "$room.$secret"
    fun cipher(): RoomCipher = RoomCipher(room, decoder.decode(secret))

    fun rideSignalingRoom(distributed: Boolean = false): String {
        val scheme = if (distributed) "ride-peer/2" else "ride-data/1"
        return encoder.encodeToString(
            MessageDigest.getInstance("SHA-256").digest("$scheme|$room".toByteArray()).copyOf(16),
        )
    }

    fun bluetoothKey(from: String, to: String): SecretKeySpec {
        val bytes = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(decoder.decode(secret), "HmacSHA256"))
        }.doFinal("ride-rfcomm/1|$room|$from|$to".toByteArray(Charsets.UTF_8))
        return SecretKeySpec(bytes, "AES")
    }

    companion object {
        fun create() = Invitation(newId(), encoder.encodeToString(randomBytes(32)))

        fun parse(code: String): Invitation {
            val parts = code.trim().split('.', limit = 3)
            require(parts.size == 2 && idPattern.matches(parts[0]) && tokenPattern.matches(parts[1])) {
                "請輸入有效的房間邀請碼"
            }
            return Invitation(parts[0], parts[1])
        }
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
