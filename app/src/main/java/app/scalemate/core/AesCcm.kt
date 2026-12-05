package app.scalemate.core

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Minimal AES-CCM (RFC 3610) used by Xiaomi MiBeacon v4/v5 advertisements.
 *
 * Android and the host JVM do not consistently expose AES/CCM through
 * [Cipher], so CCM is composed here from AES-ECB (used only as a block
 * primitive) plus the standard CBC-MAC and CTR construction. The parser only
 * needs 16-byte keys and 4-byte tags; the general parameters keep the
 * implementation testable against RFC vectors.
 */
internal object AesCcm {
    fun decrypt(
        key: ByteArray,
        nonce: ByteArray,
        associatedData: ByteArray,
        ciphertextAndTag: ByteArray,
        tagLength: Int = 4,
    ): ByteArray? {
        if (!validParameters(key, nonce, tagLength)) return null
        if (ciphertextAndTag.size < tagLength) return null

        val ciphertext = ciphertextAndTag.copyOfRange(0, ciphertextAndTag.size - tagLength)
        val tag = ciphertextAndTag.copyOfRange(ciphertextAndTag.size - tagLength, ciphertextAndTag.size)
        val plaintext = ctrCrypt(key, nonce, ciphertext)
        val expected = computeTag(key, nonce, associatedData, plaintext, tagLength)
        return if (MessageDigest.isEqual(expected, tag)) plaintext else null
    }

    /** Encryption is used by tests to build deterministic MiBeacon vectors. */
    fun encrypt(
        key: ByteArray,
        nonce: ByteArray,
        associatedData: ByteArray,
        plaintext: ByteArray,
        tagLength: Int = 4,
    ): ByteArray {
        require(validParameters(key, nonce, tagLength)) { "invalid AES-CCM parameters" }
        val tag = computeTag(key, nonce, associatedData, plaintext, tagLength)
        return ctrCrypt(key, nonce, plaintext) + tag
    }

    private fun validParameters(key: ByteArray, nonce: ByteArray, tagLength: Int): Boolean =
        key.size == 16 &&
            nonce.size in 7..13 &&
            tagLength in 4..16 &&
            tagLength % 2 == 0

    private fun computeTag(
        key: ByteArray,
        nonce: ByteArray,
        associatedData: ByteArray,
        plaintext: ByteArray,
        tagLength: Int,
    ): ByteArray {
        val lengthBytes = 15 - nonce.size
        val tagBytes = (tagLength - 2) / 2
        val flags = (if (associatedData.isNotEmpty()) 0x40 else 0) or (tagBytes shl 3) or (lengthBytes - 1)
        val b0 = ByteArray(16)
        b0[0] = flags.toByte()
        nonce.copyInto(b0, destinationOffset = 1)
        writeBigEndian(b0, 16 - lengthBytes, plaintext.size.toLong(), lengthBytes)

        var mac = aesBlock(key, b0)
        if (associatedData.isNotEmpty()) {
            for (block in associatedDataBlocks(associatedData)) mac = aesBlock(key, xor(mac, block))
        }
        for (block in plaintextBlocks(plaintext)) mac = aesBlock(key, xor(mac, block))

        val s0 = ctrBlock(key, nonce, 0)
        return ByteArray(tagLength) { index -> (mac[index].toInt() xor s0[index].toInt()).toByte() }
    }

    private fun ctrCrypt(key: ByteArray, nonce: ByteArray, input: ByteArray): ByteArray {
        val output = ByteArray(input.size)
        var counter = 1
        var offset = 0
        while (offset < input.size) {
            val stream = ctrBlock(key, nonce, counter++)
            val count = minOf(16, input.size - offset)
            for (index in 0 until count) {
                output[offset + index] = (input[offset + index].toInt() xor stream[index].toInt()).toByte()
            }
            offset += count
        }
        return output
    }

    private fun ctrBlock(key: ByteArray, nonce: ByteArray, counter: Int): ByteArray {
        val lengthBytes = 15 - nonce.size
        val block = ByteArray(16)
        block[0] = (lengthBytes - 1).toByte()
        nonce.copyInto(block, destinationOffset = 1)
        writeBigEndian(block, 16 - lengthBytes, counter.toLong(), lengthBytes)
        return aesBlock(key, block)
    }

    private fun aesBlock(key: ByteArray, block: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(block)
    }

    private fun associatedDataBlocks(data: ByteArray): List<ByteArray> {
        val prefix = when {
            data.size < 0xFF00 -> byteArrayOf((data.size ushr 8).toByte(), data.size.toByte())
            data.size <= 0xFFFF -> byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
                byteArrayOf((data.size ushr 24).toByte(), (data.size ushr 16).toByte(), (data.size ushr 8).toByte(), data.size.toByte())
            else -> byteArrayOf(0xFF.toByte(), 0xFF.toByte()) +
                longBytes(data.size.toLong(), 8)
        }
        return (prefix + data).paddedBlocks()
    }

    private fun plaintextBlocks(data: ByteArray): List<ByteArray> = data.paddedBlocks()

    private fun ByteArray.paddedBlocks(): List<ByteArray> {
        if (isEmpty()) return emptyList()
        val blocks = ArrayList<ByteArray>((size + 15) / 16)
        var offset = 0
        while (offset < size) {
            val block = ByteArray(16)
            val count = minOf(16, size - offset)
            copyInto(block, destinationOffset = 0, startIndex = offset, endIndex = offset + count)
            blocks += block
            offset += count
        }
        return blocks
    }

    private fun xor(left: ByteArray, right: ByteArray): ByteArray =
        ByteArray(16) { index -> (left[index].toInt() xor right[index].toInt()).toByte() }

    private fun writeBigEndian(destination: ByteArray, offset: Int, value: Long, length: Int) {
        longBytes(value, length).copyInto(destination, destinationOffset = offset)
    }

    private fun longBytes(value: Long, length: Int): ByteArray =
        ByteArray(length) { index -> (value ushr (8 * (length - 1 - index))).toByte() }
}
