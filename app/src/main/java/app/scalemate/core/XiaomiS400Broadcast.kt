package app.scalemate.core

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Xiaomi Body Composition Scale S400 (MJTZC01YM) broadcasts encrypted
 * MiBeacon v5 frames under service 0xFE95. Weight is the only field ScaleMate
 * keeps; heart rate and impedance are deliberately ignored.
 *
 * The protocol is community reverse-engineered, not an official Xiaomi
 * specification. The implementation follows the Gadgetbridge S400 decryptor
 * and Bluetooth-Devices/xiaomi-ble MiBeacon v4/v5 handling.
 */
object XiaomiS400Broadcast : ScaleParser {
    const val ADAPTER = "xiaomi-mi-body-composition-scale-s400-adv-v5"
    override val adapterId = ADAPTER

    internal const val SERVICE_FE95 = "0000fe95-0000-1000-8000-00805f9b34fb"
    internal const val PRODUCT_ID_S400 = 0x3BD5
    internal const val OBJECT_BODY_COMPOSITION = 0x6E16
    internal const val MIBEACON_VERSION = 5
    internal const val BIND_KEY_BYTES = 16

    private const val FRAME_CONTROL_ENCRYPTED = 0x08
    private const val FRAME_CONTROL_MAC_INCLUDED = 0x10
    private const val FRAME_CONTROL_CAPABILITY = 0x20
    private const val FRAME_CONTROL_OBJECT = 0x40
    private const val CAPABILITY_IO = 0x20
    private const val HEADER_LENGTH = 5
    private const val ASSOCIATED_DATA = 0x11

    private data class LastSample(val kg: Double, val token: Int, val timestamp: Long)

    /** Kept per device so the trailing 250 kHz impedance frame can finish a weigh-in. */
    private val lastSamples = ConcurrentHashMap<String, LastSample>()

    internal fun clearSamples() = lastSamples.clear()

    override fun identify(advertisement: ScaleAdvertisement): ScaleModel? {
        val data = payload(advertisement) ?: return null
        if (data.size < HEADER_LENGTH) return null
        val frameControl = data.u16le(0)
        if (frameControl ushr 12 != MIBEACON_VERSION) return null
        if (data.u16le(2) != PRODUCT_ID_S400) return null
        return ScaleCatalog.xiaomiS400
    }

    override fun parse(advertisement: ScaleAdvertisement): DetectedScaleFrame? = null

    override fun parse(
        advertisement: ScaleAdvertisement,
        credential: ByteArray?,
    ): DetectedScaleFrame? {
        val address = canonicalBluetoothAddress(advertisement.address) ?: return null
        val data = payload(advertisement) ?: return null
        if (data.size < HEADER_LENGTH + 1) return null

        val frameControl = data.u16le(0)
        if (frameControl ushr 12 != MIBEACON_VERSION) return null
        if (data.u16le(2) != PRODUCT_ID_S400) return null
        if (frameControl and FRAME_CONTROL_OBJECT == 0) return null
        if (frameControl and FRAME_CONTROL_ENCRYPTED == 0) return null
        val key = credential?.takeIf { it.size == BIND_KEY_BYTES } ?: return null

        var offset = HEADER_LENGTH
        var nonceMac: ByteArray? = null
        if (frameControl and FRAME_CONTROL_MAC_INCLUDED != 0) {
            if (data.size < offset + 6) return null
            nonceMac = data.copyOfRange(offset, offset + 6)
            offset += 6
        }
        if (frameControl and FRAME_CONTROL_CAPABILITY != 0) {
            if (offset >= data.size) return null
            val capabilities = data.u8(offset)
            offset += 1
            if (capabilities and CAPABILITY_IO != 0) offset += 2
        }
        if (offset + 7 > data.size) return null

        val ciphertext = data.copyOfRange(offset, data.size - 7)
        if (ciphertext.isEmpty()) return null
        val extendedCounter = data.copyOfRange(data.size - 7, data.size - 4)
        val mic = data.copyOfRange(data.size - 4, data.size)
        val reversedMac = nonceMac ?: reversedAddressBytes(address) ?: return null
        val nonce = reversedMac + data.copyOfRange(2, 5) + extendedCounter
        val plaintext = AesCcm.decrypt(
            key = key,
            nonce = nonce,
            associatedData = byteArrayOf(ASSOCIATED_DATA.toByte()),
            ciphertextAndTag = ciphertext + mic,
        ) ?: return null

        return parseObjects(plaintext, address)
    }

    private fun parseObjects(payload: ByteArray, address: String): DetectedScaleFrame? {
        var offset = 0
        while (offset + 3 <= payload.size) {
            val objectId = payload.u16le(offset)
            val length = payload.u8(offset + 2)
            offset += 3
            if (offset + length > payload.size) return null
            if (objectId == OBJECT_BODY_COMPOSITION && length == 9) {
                return parseBodyComposition(payload, offset, address)
            }
            offset += length
        }
        return null
    }

    private fun parseBodyComposition(
        payload: ByteArray,
        offset: Int,
        address: String,
    ): DetectedScaleFrame? {
        val profile = payload.u8(offset)
        val packed = payload.u32le(offset + 1)
        val timestamp = payload.u32le(offset + 5)

        if (packed == 0L) {
            lastSamples.remove(address)
            return frame(address, 0.0, protocolToken(profile, 0, timestamp.toInt()))
        }

        val rawMass = (packed and 0x7FF).toInt().let { if (it == 0x7FF) 0 else it }
        val heartRate = ((packed ushr 11) and 0x7F).toInt()
        val impedance = (packed ushr 18).toInt()

        if (rawMass == 0) {
            // The second frame carries the 250 kHz impedance and no weight.
            // Complete the preceding weight sample instead of resetting it.
            if (heartRate == 0 && impedance > 0) {
                val last = lastSamples.remove(address)
                if (last != null && last.timestamp == timestamp) {
                    return frame(address, last.kg, last.token, final = true)
                }
            }
            return null
        }

        val kg = rawMass / 10.0
        if (!validScaleWeight(kg)) return null
        val token = protocolToken(profile, rawMass, timestamp.toInt())
        lastSamples[address] = LastSample(kg, token, timestamp)
        return frame(address, kg, token)
    }

    private fun frame(address: String, kg: Double, token: Int, final: Boolean = false): DetectedScaleFrame =
        DetectedScaleFrame(
            ScaleCatalog.xiaomiS400,
            ScaleFrame(
                identity = address,
                kg = kg,
                state = 1,
                token = token,
                final = final,
            ),
        )

    private fun payload(advertisement: ScaleAdvertisement): ByteArray? {
        val expected = SERVICE_FE95.lowercase(Locale.ROOT)
        val short = expected.removePrefix("0000").substringBefore('-')
        val raw = advertisement.serviceData.entries.firstOrNull { (key, _) ->
            val normalized = key.lowercase(Locale.ROOT)
            normalized == expected ||
                normalized == "0000$short" ||
                normalized == short
        }?.value ?: return null
        // Some scanners keep the AD type and UUID prefix in the service data.
        return if (raw.size >= 2 && raw[0].u8() == 0x95 && raw[1].u8() == 0xFE) {
            raw.copyOfRange(2, raw.size)
        } else {
            raw
        }
    }

    private fun reversedAddressBytes(address: String): ByteArray? {
        val octets = address.split(':').map { it.toIntOrNull(16) ?: return null }
        if (octets.size != 6 || octets.any { it !in 0..255 }) return null
        return ByteArray(6) { index -> octets[5 - index].toByte() }
    }
}
