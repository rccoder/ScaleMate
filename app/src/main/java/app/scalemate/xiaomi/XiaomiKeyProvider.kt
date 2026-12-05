package app.scalemate.xiaomi

/** A Bluetooth device returned by the Xiaomi account device list. */
data class XiaomiBleDevice(
    val name: String,
    val model: String,
    val mac: String,
    val did: String,
    val region: String = "cn",
)

enum class XiaomiFailure {
    NETWORK,
    INVALID_CREDENTIALS,
    CAPTCHA,
    EMAIL_CODE,
    REGION,
    NO_DEVICES,
    API,
    UNKNOWN,
}

sealed interface XiaomiStepResult {
    data object Success : XiaomiStepResult
    data class Captcha(val image: ByteArray) : XiaomiStepResult
    data class EmailCode(val hint: String? = null) : XiaomiStepResult
    data class Devices(val devices: List<XiaomiBleDevice>) : XiaomiStepResult
    data class Key(val key: ByteArray) : XiaomiStepResult
    data class Failure(val kind: XiaomiFailure, val detail: String? = null) : XiaomiStepResult
}

/**
 * Obtains a scale bindkey either from the user (PC export) or from the Xiaomi
 * account device list. Implementations keep login state between calls.
 */
interface XiaomiKeyProvider {
    suspend fun login(username: String, password: CharArray, region: String): XiaomiStepResult
    suspend fun submitCaptcha(code: String): XiaomiStepResult
    suspend fun submitEmailCode(code: String): XiaomiStepResult
    suspend fun listDevices(): XiaomiStepResult
    suspend fun fetchBeaconKey(device: XiaomiBleDevice): XiaomiStepResult
    fun reset()
}

/**
 * Debug builds may replace the cloud client with a deterministic fake when the
 * app is launched with the same mock flag used by the scale transport. Release
 * builds never load the debug class.
 */
object XiaomiKeyProviders {
    @Volatile
    private var overrideFactory: (() -> XiaomiKeyProvider)? = null

    /** True only when the debug fake is active; used to allow UI screenshots. */
    val isMock: Boolean get() = overrideFactory != null

    fun installMock(enabled: Boolean) {
        overrideFactory = if (!enabled) null else {
            {
                val factoryClass = Class.forName("app.scalemate.debug.DebugXiaomiKeyProvider")
                factoryClass.getDeclaredConstructor().newInstance() as XiaomiKeyProvider
            }
        }
    }

    fun create(): XiaomiKeyProvider = overrideFactory?.invoke() ?: XiaomiCloudClient()
}
