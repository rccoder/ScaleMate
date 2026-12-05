package app.scalemate.xiaomi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class XiaomiCryptoTest {
    private val security = "MDEyMzQ1Njc4OWFiY2RlZg=="
    private val nonce = "MTIzNDU2NzgBwNXg"
    private val signed = "0eLtusWnrAaAt0CmSjtRjw9soCbGbkAdY/38p79O1f4="
    private val url = "https://api.io.mi.com/app/v2/device/blt_get_beaconkey"
    private val data = """{"did":"blt.3.test","pdid":1}"""

    @Test
    fun nonceUsesEightRandomBytesAndMinuteCounter() {
        assertEquals(nonce, XiaomiCrypto.nonce(1_764_892_800_000L, "12345678".toByteArray()))
    }

    @Test
    fun signedNonceMatchesReferenceVector() {
        assertEquals(signed, XiaomiCrypto.signedNonce(security, nonce))
    }

    @Test
    fun encryptedParamsMatchReferenceVector() {
        val encrypted = XiaomiCrypto.encryptedParams(
            url,
            signed,
            nonce,
            linkedMapOf("data" to data),
            security,
        )
        assertEquals(
            "mN0BWUTOUzrN51AJJLOZbg8nE3I=",
            XiaomiCrypto.encryptionSignature("POST", url, signed, linkedMapOf("data" to data)),
        )
        assertEquals("Dy6s5NhpQY10bLA8NDm/WEUixDy6t3qoBZIA1Ng=", encrypted["data"])
        assertEquals("YGeEl+vXQ8zenrLzRg4agXh5+Tc=", encrypted["signature"])
        assertEquals(security, encrypted["ssecurity"])
        assertEquals(nonce, encrypted["_nonce"])
    }

    @Test
    fun rc4SkipsFirstKilobyte() {
        assertEquals("HGmk4dM=", XiaomiCrypto.encryptRc4(signed, "hello"))
    }

    @Test
    fun rc4RoundTrips() {
        val encrypted = XiaomiCrypto.encryptRc4(signed, "hello")
        val plain = XiaomiCrypto.decryptResponse(signed, encrypted)
        assertEquals("hello", plain)
        assertTrue(XiaomiCrypto.decryptRc4(signed, XiaomiCrypto.base64Decode(encrypted)).isNotEmpty())
    }
}
