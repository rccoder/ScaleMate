package app.scalemate.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class XiaomiS400BroadcastTest {
    private val key = "000102030405060708090A0B0C0D0E0F".hex()
    private val address = "8C:D0:B2:F6:BE:EF"
    private val timestamp = 1_767_225_600L

    @Before fun clearParserState() {
        XiaomiS400Broadcast.clearSamples()
    }

    private fun String.hex(): ByteArray = ByteArray(length / 2) { index ->
        substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }

    private fun objectPayload(profile: Int, packed: Long, timestamp: Long): ByteArray =
        ByteArray(9).apply {
            this[0] = profile.toByte()
            for (index in 0..3) this[1 + index] = ((packed ushr (8 * index)) and 0xFF).toByte()
            for (index in 0..3) this[5 + index] = ((timestamp ushr (8 * index)) and 0xFF).toByte()
        }

    private fun frame(
        key: ByteArray = this.key,
        address: String = this.address,
        counter: Int = 1,
        extendedCounter: ByteArray = byteArrayOf(1, 2, 3),
        profile: Int = 1,
        packed: Long,
        timestamp: Long = this.timestamp,
        productId: Int = XiaomiS400Broadcast.PRODUCT_ID_S400,
        frameControl: Int = 0x5948,
    ): ByteArray {
        val plaintext = byteArrayOf(0x16, 0x6E, 9) + objectPayload(profile, packed, timestamp)
        val mac = address.split(':').map { it.toInt(16).toByte() }.toByteArray()
        val nonce = mac.reversedArray() +
            byteArrayOf((productId and 0xFF).toByte(), ((productId ushr 8) and 0xFF).toByte(), counter.toByte()) +
            extendedCounter
        val encrypted = AesCcm.encrypt(key, nonce, byteArrayOf(0x11), plaintext)
        val ciphertext = encrypted.copyOfRange(0, encrypted.size - 4)
        val mic = encrypted.copyOfRange(encrypted.size - 4, encrypted.size)
        val header = byteArrayOf(
            (frameControl and 0xFF).toByte(),
            ((frameControl ushr 8) and 0xFF).toByte(),
            (productId and 0xFF).toByte(),
            ((productId ushr 8) and 0xFF).toByte(),
            counter.toByte(),
        )
        return header + ciphertext + extendedCounter + mic
    }

    private fun advertisement(
        payload: ByteArray,
        address: String = this.address,
    ): ScaleAdvertisement = ScaleAdvertisement(
        address = address,
        name = "Xiaomi Scale S400",
        manufacturerData = emptyMap(),
        serviceData = mapOf(XiaomiS400Broadcast.SERVICE_FE95 to payload),
    )

    private fun weightPacked(weightRaw: Int = 700, heartRateRaw: Int = 20, impedanceRaw: Int = 5_000): Long =
        weightRaw.toLong() or (heartRateRaw.toLong() shl 11) or (impedanceRaw.toLong() shl 18)

    @Test fun identifiesS400FromTheUnencryptedIdleBeacon() {
        val advertisement = advertisement("1059D53B12EFBEF6B2D08C".hex())

        assertSame(ScaleCatalog.xiaomiS400, XiaomiS400Broadcast.identify(advertisement))
        assertSame(ScaleCatalog.xiaomiS400, ScaleProtocols.identify(advertisement))
        assertNull(XiaomiS400Broadcast.parse(advertisement, key))
    }

    @Test fun decryptsWeightAndIgnoresHeartRateAndImpedance() {
        val advertisement = advertisement(frame(packed = weightPacked()))
        val detected = XiaomiS400Broadcast.parse(advertisement, key)

        assertNotNull(detected)
        assertSame(ScaleCatalog.xiaomiS400, detected!!.model)
        assertEquals(70.0, detected.frame.kg, 0.0001)
        assertEquals(1, detected.frame.state)
        assertFalse(detected.frame.final)
        assertEquals(address, detected.frame.identity)
    }

    @Test fun secondImpedanceFrameCompletesThePreviousWeight() {
        val weight = XiaomiS400Broadcast.parse(advertisement(frame(packed = weightPacked())), key)
        assertNotNull(weight)

        val finalFrame = frame(packed = 2_500L shl 18)
        val detected = XiaomiS400Broadcast.parse(advertisement(finalFrame), key)

        assertNotNull(detected)
        assertEquals(70.0, detected!!.frame.kg, 0.0001)
        assertTrue(detected.frame.final)
        assertEquals(weight!!.frame.token, detected.frame.token)
    }

    @Test fun allZeroObjectResetsTheSession() {
        val detected = XiaomiS400Broadcast.parse(advertisement(frame(packed = 0)), key)

        assertNotNull(detected)
        assertEquals(0.0, detected!!.frame.kg, 0.0)
        assertFalse(detected.frame.final)
    }

    @Test fun finalFrameWithoutAPreviousWeightIsIgnored() {
        val detected = XiaomiS400Broadcast.parse(advertisement(frame(packed = 2_500L shl 18)), key)

        assertNull(detected)
    }

    @Test fun wrongKeyAndWrongProductAreRejected() {
        val advertisement = advertisement(frame(packed = weightPacked()))
        assertNull(XiaomiS400Broadcast.parse(advertisement, ByteArray(16) { 0x55 }))
        assertNull(XiaomiS400Broadcast.parse(advertisement, null))

        val wrongProduct = advertisement(frame(packed = weightPacked(), productId = 0x1234))
        assertNull(XiaomiS400Broadcast.parse(wrongProduct, key))
    }

    @Test fun acceptsServiceDataWithTheUuidPrefix() {
        val prefixed = byteArrayOf(0x95.toByte(), 0xFE.toByte()) + frame(packed = weightPacked())
        val detected = XiaomiS400Broadcast.parse(advertisement(prefixed), key)

        assertNotNull(detected)
        assertEquals(70.0, detected!!.frame.kg, 0.0001)
    }

    @Test fun routesThroughTheProtocolRegistryWithACredential() {
        val advertisement = advertisement(frame(packed = weightPacked()))

        assertNull(ScaleProtocols.parse(advertisement, XiaomiS400Broadcast.ADAPTER))
        assertSame(
            ScaleCatalog.xiaomiS400,
            ScaleProtocols.parse(advertisement, XiaomiS400Broadcast.ADAPTER, key)?.model,
        )
    }
}
