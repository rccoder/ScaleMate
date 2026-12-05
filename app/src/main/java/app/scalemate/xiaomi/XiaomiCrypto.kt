package app.scalemate.xiaomi

import java.security.MessageDigest
import java.util.Base64

/**
 * Signing and payload encryption for Xiaomi's Mi Cloud API.
 *
 * The flow is community documented and used by the MIT-licensed
 * Xiaomi-cloud-tokens-extractor. This is an independent Kotlin implementation;
 * no third-party source is copied.
 */
internal object XiaomiCrypto {
    private const val RC4_SKIP = 1024

    fun nonce(millis: Long, random: ByteArray): String {
        require(random.size == 8)
        val minutes = millis / 60_000
        val bytes = random + byteArrayOf(
            ((minutes ushr 24) and 0xFF).toByte(),
            ((minutes ushr 16) and 0xFF).toByte(),
            ((minutes ushr 8) and 0xFF).toByte(),
            (minutes and 0xFF).toByte(),
        )
        return base64(bytes)
    }

    fun signedNonce(ssecurity: String, nonce: String): String =
        base64(sha256(base64Decode(ssecurity) + base64Decode(nonce)))

    fun encryptionSignature(
        method: String,
        url: String,
        signedNonce: String,
        params: Map<String, String>,
    ): String {
        val parts = mutableListOf(method.uppercase(), apiPath(url))
        params.forEach { (key, value) -> parts += "$key=$value" }
        parts += signedNonce
        return base64(sha1(parts.joinToString("&").toByteArray(Charsets.UTF_8)))
    }

    fun encryptedParams(
        url: String,
        signedNonce: String,
        nonce: String,
        params: Map<String, String>,
        ssecurity: String,
    ): Map<String, String> {
        val fields = linkedMapOf<String, String>()
        fields.putAll(params)
        fields["rc4_hash__"] = encryptionSignature("POST", url, signedNonce, params)
        val encrypted = linkedMapOf<String, String>()
        fields.forEach { (key, value) -> encrypted[key] = encryptRc4(signedNonce, value) }
        val signature = encryptionSignature("POST", url, signedNonce, encrypted)
        encrypted["signature"] = signature
        encrypted["ssecurity"] = ssecurity
        encrypted["_nonce"] = nonce
        return encrypted
    }

    fun decryptResponse(signedNonce: String, payload: String): String =
        String(decryptRc4(signedNonce, base64Decode(payload)), Charsets.UTF_8)

    fun encryptRc4(password: String, payload: String): String =
        base64(rc4Skipped(base64Decode(password), payload.toByteArray(Charsets.UTF_8)))

    fun decryptRc4(password: String, payload: ByteArray): ByteArray =
        rc4Skipped(base64Decode(password), payload)

    fun md5Upper(value: String): String =
        MessageDigest.getInstance("MD5")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02X".format(it) }

    fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun base64Decode(value: String): ByteArray = Base64.getDecoder().decode(value)

    private fun apiPath(url: String): String =
        url.substringAfter("com").replace("/app/", "/")

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun sha1(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-1").digest(bytes)

    private fun rc4Skipped(key: ByteArray, payload: ByteArray): ByteArray {
        val cipher = Rc4(key)
        cipher.process(ByteArray(RC4_SKIP))
        return cipher.process(payload)
    }

    /** RC4 is implemented directly so the result does not depend on a JCE provider. */
    private class Rc4(key: ByteArray) {
        private val state = IntArray(256) { it }
        private var i = 0
        private var j = 0

        init {
            var index = 0
            for (n in 0..255) {
                index = (index + state[n] + (key[n % key.size].toInt() and 0xFF)) and 0xFF
                val swap = state[n]
                state[n] = state[index]
                state[index] = swap
            }
        }

        fun process(input: ByteArray): ByteArray {
            val output = ByteArray(input.size)
            for (n in input.indices) {
                i = (i + 1) and 0xFF
                j = (j + state[i]) and 0xFF
                val swap = state[i]
                state[i] = state[j]
                state[j] = swap
                val keyByte = state[(state[i] + state[j]) and 0xFF]
                output[n] = (input[n].toInt() xor keyByte).toByte()
            }
            return output
        }
    }
}
