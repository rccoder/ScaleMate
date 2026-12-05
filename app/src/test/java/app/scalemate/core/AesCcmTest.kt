package app.scalemate.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AesCcmTest {
    private fun String.hex(): ByteArray = ByteArray(length / 2) { index ->
        substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }

    @Test fun matchesRfc3610PacketVectorOne() {
        val key = "C0C1C2C3C4C5C6C7C8C9CACBCCCDCECF".hex()
        val nonce = "00000003020100A0A1A2A3A4A5".hex()
        val aad = "0001020304050607".hex()
        val plaintext = "08090A0B0C0D0E0F101112131415161718191A1B1C1D1E".hex()
        val expected = "588C979A61C663D2F066D0C2C0F989806D5F6B61DAC38417E8D12CFDF926E0".hex()

        assertArrayEquals(expected, AesCcm.encrypt(key, nonce, aad, plaintext, tagLength = 8))
        assertArrayEquals(plaintext, AesCcm.decrypt(key, nonce, aad, expected, tagLength = 8))
    }

    @Test fun rejectsTamperedTag() {
        val key = ByteArray(16) { it.toByte() }
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val aad = byteArrayOf(0x11)
        val plaintext = byteArrayOf(0x16, 0x6E, 9, 1, 2, 3, 4, 5, 6, 7, 8, 9)
        val encrypted = AesCcm.encrypt(key, nonce, aad, plaintext)
        encrypted[encrypted.lastIndex] = (encrypted.last().toInt() xor 1).toByte()

        assertNull(AesCcm.decrypt(key, nonce, aad, encrypted))
    }
}
