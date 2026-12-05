package app.scalemate.xiaomi

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.security.SecureRandom

/**
 * Talks to Xiaomi's Mi Cloud account API to read the BLE bindkey of a scale
 * that is already bound to the user's Mi Home account.
 *
 * The protocol is the same one used by the MIT-licensed
 * Xiaomi-cloud-tokens-extractor; this is an independent implementation. The
 * service is unofficial, may change without notice, and needs the user's
 * account password. Nothing here persists the password, the service token or
 * the session: only the bindkey is returned to the caller.
 */
internal class XiaomiCloudClient(
    private val jar: XiaomiCookieJar = XiaomiCookieJar(),
    httpFactory: (XiaomiCookieJar) -> XiaomiHttp = { UrlConnectionXiaomiHttp(it) },
) : XiaomiKeyProvider {
    private val http: XiaomiHttp = httpFactory(jar)
    private val random = SecureRandom()
    private val mutex = Mutex()

    private val agent: String = buildAgent()
    private val deviceId: String = randomLetters(6)

    private var username: String? = null
    private var region: String = "cn"
    private var ssecurity: String? = null
    private var userId: String? = null
    private var serviceToken: String? = null
    private var pendingCaptchaFields: MutableMap<String, String>? = null
    private var identitySession: IdentitySession? = null

    private data class IdentitySession(val flag: Int, val session: String)

    override suspend fun login(
        username: String,
        password: CharArray,
        region: String,
    ): XiaomiStepResult = io {
        resetLocked()
        this.username = username.trim()
        this.region = region
        jar.set("sdkVersion", SDK_VERSION, ".xiaomi.com")
        jar.set("sdkVersion", SDK_VERSION, ".mi.com")
        jar.set("deviceId", deviceId, ".xiaomi.com")
        jar.set("deviceId", deviceId, ".mi.com")
        val passwordHash = try {
            XiaomiCrypto.md5Upper(String(password))
        } finally {
            password.fill('\u0000')
        }
        val early = loginStep1()
        if (early != null) return@io early
        val fields = linkedMapOf(
            "sid" to "xiaomiio",
            "hash" to passwordHash,
            "callback" to "https://sts.api.io.mi.com/sts",
            "qs" to "%3Fsid%3Dxiaomiio%26_json%3Dtrue",
            "user" to this.username.orEmpty(),
            "_sign" to (sign ?: return@io XiaomiStepResult.Failure(XiaomiFailure.API)),
            "_json" to "true",
        )
        postAuth2(fields)
    }

    override suspend fun submitCaptcha(code: String): XiaomiStepResult = io {
        val fields = pendingCaptchaFields
            ?: return@io XiaomiStepResult.Failure(XiaomiFailure.CAPTCHA)
        fields["captCode"] = code.trim()
        postAuth2(fields)
    }

    override suspend fun submitEmailCode(code: String): XiaomiStepResult = io {
        val identity = identitySession
            ?: return@io XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)
        val params = linkedMapOf(
            "_flag" to identity.flag.toString(),
            "ticket" to code.trim(),
            "trust" to "false",
            "_json" to "true",
        )
        val response = http.post(
            "$IDENTITY_VERIFY_EMAIL?${query(params)}",
            loginHeaders(),
            cookies = mapOf("identity_session" to identity.session),
        )
        val json = parseJson(response.body)
        if (response.code != 200 || json == null || json.optInt("code", -1) != 0) {
            return@io XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)
        }
        var nextUrl = json.optString("location").takeIf { it.isNotBlank() }
            ?: response.location?.takeIf { it.isNotBlank() }
            ?: return@io XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)

        var extension: String? = null
        var finalBody = ""
        var hops = 0
        while (hops < 6) {
            val hop = http.get(nextUrl, loginHeaders(), followRedirects = false)
            if (extension == null) {
                extension = hop.headers["extension-pragma"]
            }
            val location = hop.location
            if (hop.code in 301..308 && !location.isNullOrBlank()) {
                nextUrl = URI(nextUrl).resolve(location).toString()
                hops++
                continue
            }
            finalBody = hop.body
            if (hop.code != 200) return@io XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)
            break
        }
        if (finalBody.trim() != "ok") {
            return@io XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)
        }

        val newSecurity = extension?.let { parseJson(it)?.optString("ssecurity") }
            ?.takeIf { it.isNotBlank() }
            ?: return@io XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)
        ssecurity = newSecurity
        val token = jar.get("serviceToken")?.takeIf { it.isNotBlank() }
            ?: return@io XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)
        serviceToken = token
        installTokenCookies(token)
        userId = userId ?: jar.get("userId")
        identitySession = null
        listDevicesLocked()
    }

    override suspend fun listDevices(): XiaomiStepResult = io { listDevicesLocked() }

    override suspend fun fetchBeaconKey(device: XiaomiBleDevice): XiaomiStepResult = io {
        if (ssecurity.isNullOrBlank() || serviceToken.isNullOrBlank()) {
            return@io XiaomiStepResult.Failure(XiaomiFailure.INVALID_CREDENTIALS)
        }
        try {
            val data = JSONObject().put("did", device.did).put("pdid", 1).toString()
            val json = apiCall(device.region, "/v2/device/blt_get_beaconkey", data)
            val text = json.optJSONObject("result")?.optString("beaconkey").orEmpty()
            val key = hexToBytes(text)
            if (key == null || key.size != 16) {
                XiaomiStepResult.Failure(XiaomiFailure.API)
            } else {
                XiaomiStepResult.Key(key)
            }
        } catch (e: XiaomiApiException) {
            XiaomiStepResult.Failure(XiaomiFailure.API)
        }
    }

    override fun reset() {
        resetLocked()
    }

    private var sign: String? = null

    private fun loginStep1(): XiaomiStepResult? {
        val response = http.get(
            "$ACCOUNT_SERVICE_LOGIN?sid=xiaomiio&_json=true",
            loginHeaders(),
            cookies = mapOf("userId" to username.orEmpty()),
        )
        if (response.code != 200) return XiaomiStepResult.Failure(XiaomiFailure.NETWORK)
        val json = parseJson(response.body) ?: return XiaomiStepResult.Failure(XiaomiFailure.API)
        val newSign = json.optString("_sign")
        if (newSign.isNotBlank()) {
            sign = newSign
            return null
        }
        val newSecurity = json.optString("ssecurity")
        if (newSecurity.length > 4) {
            ssecurity = newSecurity
            userId = json.optString("userId").takeIf { it.isNotBlank() } ?: jar.get("userId")
            val location = json.optString("location")
            if (location.isNotBlank()) {
                http.get(location, loginHeaders(), followRedirects = true)
            }
            val token = jar.get("serviceToken")
            if (!token.isNullOrBlank()) {
                serviceToken = token
                installTokenCookies(token)
                return listDevicesLocked()
            }
        }
        return XiaomiStepResult.Failure(XiaomiFailure.INVALID_CREDENTIALS)
    }

    private fun postAuth2(fields: MutableMap<String, String>): XiaomiStepResult {
        val response = http.post("$ACCOUNT_SERVICE_LOGIN_AUTH2?${query(fields)}", loginHeaders())
        if (response.code != 200) return XiaomiStepResult.Failure(XiaomiFailure.NETWORK)
        val json = parseJson(response.body)
            ?: return XiaomiStepResult.Failure(XiaomiFailure.API)

        val captchaUrl = json.optString("captchaUrl").takeIf {
            it.isNotBlank() && !json.isNull("captchaUrl")
        }
        if (captchaUrl != null) {
            pendingCaptchaFields = fields
            return fetchCaptcha(captchaUrl)
        }

        val newSecurity = json.optString("ssecurity")
        if (newSecurity.length > 4) {
            pendingCaptchaFields = null
            return completeLogin(json)
        }

        val notificationUrl = json.optString("notificationUrl").takeIf { it.isNotBlank() }
        if (notificationUrl != null) return startEmailFlow(notificationUrl)

        return if (json.optInt("code", -1) == 87001) {
            XiaomiStepResult.Failure(XiaomiFailure.CAPTCHA)
        } else {
            XiaomiStepResult.Failure(XiaomiFailure.INVALID_CREDENTIALS)
        }
    }

    private fun fetchCaptcha(path: String): XiaomiStepResult {
        val url = if (path.startsWith("/")) "$ACCOUNT_ORIGIN$path" else path
        val response = http.get(url, loginHeaders())
        if (response.code != 200) return XiaomiStepResult.Failure(XiaomiFailure.NETWORK)
        return XiaomiStepResult.Captcha(response.bodyBytes)
    }

    private fun completeLogin(json: JSONObject): XiaomiStepResult {
        ssecurity = json.optString("ssecurity")
        userId = json.optString("userId").takeIf { it.isNotBlank() } ?: jar.get("userId")
        val location = json.optString("location")
        if (location.isNotBlank()) {
            http.get(location, loginHeaders(), followRedirects = true)
            val token = jar.get("serviceToken")?.takeIf { it.isNotBlank() }
                ?: return XiaomiStepResult.Failure(XiaomiFailure.API)
            serviceToken = token
            installTokenCookies(token)
        }
        return listDevicesLocked()
    }

    private fun startEmailFlow(notificationUrl: String): XiaomiStepResult {
        val listUrl = when {
            notificationUrl.contains("/fe/service/identity/authStart") ->
                notificationUrl.replace("/fe/service/identity/authStart", "/identity/list")
            notificationUrl.contains("/identity/authStart") ->
                notificationUrl.replace("/identity/authStart", "/identity/list")
            else -> {
                val context = rawQueryParam(notificationUrl, "context")
                    ?: return XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)
                "$IDENTITY_LIST?${query(linkedMapOf("sid" to "xiaomiio", "context" to context, "_locale" to "en_US"))}"
            }
        }
        val listResponse = http.get(listUrl, loginHeaders())
        val listJson = parseJson(listResponse.body)
        if (listJson == null) return XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)
        if (listJson.optInt("code", -1) != 2) {
            return XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)
        }
        val flag = listJson.optInt("flag", -1)
        if (flag != IDENTITY_FLAG_EMAIL) {
            return XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)
        }
        val session = jar.get("identity_session")?.takeIf { it.isNotBlank() }
            ?: return XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)
        identitySession = IdentitySession(flag, session)

        val prime = http.get(
            "$IDENTITY_VERIFY_EMAIL?${query(linkedMapOf("_flag" to flag.toString(), "_json" to "true"))}",
            loginHeaders(),
            cookies = mapOf("identity_session" to session),
        )
        val primeJson = parseJson(prime.body)
        if (prime.code != 200 || primeJson == null || primeJson.optInt("code", -1) != 0) {
            return XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)
        }

        val response = http.post(
            IDENTITY_SEND_EMAIL_TICKET,
            loginHeaders(),
            cookies = mapOf("identity_session" to session),
            body = formBody(linkedMapOf("retry" to "0", "icode" to "", "_json" to "true")),
        )
        val json = parseJson(response.body)
        if (response.code != 200 || json == null) {
            return XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)
        }
        if (json.has("captchaUrl")) return XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)
        if (json.optInt("code", -1) != 0) {
            return XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)
        }
        return XiaomiStepResult.EmailCode()
    }

    private fun listDevicesLocked(): XiaomiStepResult {
        if (ssecurity.isNullOrBlank() || serviceToken.isNullOrBlank()) {
            return XiaomiStepResult.Failure(XiaomiFailure.INVALID_CREDENTIALS)
        }
        val regions = listOf(region) + REGIONS.filter { it != region }
        val devices = linkedMapOf<String, XiaomiBleDevice>()
        var networkFailure = false
        var apiFailure = false
        for (current in regions) {
            try {
                homesFor(current).forEach { home ->
                    devicesFor(current, home).forEach { device ->
                        if (!device.did.contains("blt", ignoreCase = true)) return@forEach
                        devices.putIfAbsent(device.did, device)
                    }
                }
            } catch (e: XiaomiApiException) {
                apiFailure = true
            } catch (e: IOException) {
                networkFailure = true
            }
            if (devices.isNotEmpty()) break
        }
        return when {
            devices.isNotEmpty() -> XiaomiStepResult.Devices(devices.values.toList())
            networkFailure -> XiaomiStepResult.Failure(XiaomiFailure.NETWORK)
            apiFailure -> XiaomiStepResult.Failure(XiaomiFailure.API)
            else -> XiaomiStepResult.Failure(XiaomiFailure.NO_DEVICES)
        }
    }

    private data class HomeRef(val id: Long, val owner: String)

    private fun homesFor(region: String): List<HomeRef> {
        val homes = linkedMapOf<String, HomeRef>()
        val homeJson = apiCall(
            region,
            "/v2/homeroom/gethome",
            """{"fg":true,"fetch_share":true,"fetch_share_dev":true,"limit":300,"app_ver":7}""",
        )
        homeJson.optJSONObject("result")?.optJSONArray("homelist")?.let { list ->
            for (index in 0 until list.length()) {
                val item = list.optJSONObject(index) ?: continue
                val id = item.optLong("id")
                val owner = userId ?: item.optString("uid")
                homes["$id/$owner"] = HomeRef(id, owner)
            }
        }
        val countJson = apiCall(region, "/v2/user/get_device_cnt", """{"fetch_own":true,"fetch_share":true}""")
        countJson.optJSONObject("result")
            ?.optJSONObject("share")
            ?.optJSONArray("share_family")
            ?.let { list ->
                for (index in 0 until list.length()) {
                    val item = list.optJSONObject(index) ?: continue
                    val id = item.optLong("home_id")
                    val owner = item.optString("home_owner")
                    if (id != 0L) homes["$id/$owner"] = HomeRef(id, owner)
                }
            }
        return homes.values.toList()
    }

    private fun devicesFor(region: String, home: HomeRef): List<XiaomiBleDevice> {
        val data = JSONObject()
            .put("home_owner", numericOrString(home.owner))
            .put("home_id", home.id)
            .put("limit", 200)
            .put("get_split_device", true)
            .put("support_smart_home", true)
            .toString()
        val json = apiCall(region, "/v2/home/home_device_list", data)
        val list = json.optJSONObject("result")?.optJSONArray("device_info") ?: return emptyList()
        val devices = mutableListOf<XiaomiBleDevice>()
        for (index in 0 until list.length()) {
            val item = list.optJSONObject(index) ?: continue
            val did = item.optString("did")
            if (did.isBlank()) continue
            devices += XiaomiBleDevice(
                name = item.optString("name").ifBlank { item.optString("model") },
                model = item.optString("model"),
                mac = item.optString("mac"),
                did = did,
                region = region,
            )
        }
        return devices
    }

    private fun apiCall(region: String, path: String, data: String): JSONObject {
        val url = apiBase(region) + path
        val currentSecurity = ssecurity
            ?: throw XiaomiApiException("not logged in")
        val nonce = XiaomiCrypto.nonce(System.currentTimeMillis(), randomBytes(8))
        val signedNonce = XiaomiCrypto.signedNonce(currentSecurity, nonce)
        val encrypted = XiaomiCrypto.encryptedParams(
            url,
            signedNonce,
            nonce,
            linkedMapOf("data" to data),
            currentSecurity,
        )
        val response = http.post("$url?${query(encrypted)}", apiHeaders(), apiCookies())
        if (response.code != 200) throw XiaomiApiException("HTTP ${response.code}")
        val decrypted = XiaomiCrypto.decryptResponse(signedNonce, response.body.trim())
        return parseJson(decrypted) ?: throw XiaomiApiException("bad json")
    }

    private fun apiBase(region: String): String {
        val prefix = if (region == "cn") "" else "$region."
        return "https://${prefix}api.io.mi.com/app"
    }

    private fun apiHeaders(): Map<String, String> = linkedMapOf(
        "Accept-Encoding" to "identity",
        "User-Agent" to agent,
        "Content-Type" to "application/x-www-form-urlencoded",
        "x-xiaomi-protocal-flag-cli" to "PROTOCAL-HTTP2",
        "MIOT-ENCRYPT-ALGORITHM" to "ENCRYPT-RC4",
    )

    private fun loginHeaders(): Map<String, String> = linkedMapOf(
        "User-Agent" to agent,
        "Content-Type" to "application/x-www-form-urlencoded",
    )

    private fun apiCookies(): Map<String, String> = linkedMapOf(
        "userId" to userId.orEmpty(),
        "yetAnotherServiceToken" to serviceToken.orEmpty(),
        "serviceToken" to serviceToken.orEmpty(),
        "locale" to "en_GB",
        "timezone" to "GMT+02:00",
        "is_daylight" to "1",
        "dst_offset" to "3600000",
        "channel" to "MI_APP_STORE",
    )

    private fun installTokenCookies(token: String) {
        for (domain in listOf(".api.io.mi.com", ".io.mi.com", ".mi.com")) {
            jar.set("serviceToken", token, domain)
            jar.set("yetAnotherServiceToken", token, domain)
        }
    }

    private fun resetLocked() {
        jar.clear()
        username = null
        ssecurity = null
        userId = null
        serviceToken = null
        sign = null
        pendingCaptchaFields = null
        identitySession = null
    }

    private suspend fun io(block: () -> XiaomiStepResult): XiaomiStepResult =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IOException) {
                    XiaomiStepResult.Failure(XiaomiFailure.NETWORK)
                } catch (_: XiaomiApiException) {
                    XiaomiStepResult.Failure(XiaomiFailure.API)
                } catch (_: Exception) {
                    XiaomiStepResult.Failure(XiaomiFailure.UNKNOWN)
                }
            }
        }

    private fun buildAgent(): String {
        val agentId = (0 until 13).map { ('A'..'E').random() }.joinToString("")
        return "${randomLetters(18)}-$agentId APP/com.xiaomi.mihome APPV/10.5.201"
    }

    private fun randomLetters(count: Int): String =
        (0 until count).map { ('a'..'z').random() }.joinToString("")

    private fun randomBytes(count: Int): ByteArray = ByteArray(count).also(random::nextBytes)

    private fun query(values: Map<String, String>): String =
        values.entries.joinToString("&") { "${formEncode(it.key)}=${formEncode(it.value)}" }

    private fun formBody(values: Map<String, String>): String = query(values)

    private fun parseJson(text: String): JSONObject? = try {
        JSONObject(text.substringAfter("&&&START&&&", text).trim())
    } catch (e: Exception) {
        null
    }

    private fun rawQueryParam(url: String, name: String): String? = try {
        url.substringAfter('?', "").split('&').firstNotNullOfOrNull { part ->
            val separator = part.indexOf('=')
            if (separator <= 0) return@firstNotNullOfOrNull null
            val key = URLDecoder.decode(part.substring(0, separator), "UTF-8")
            if (key != name) return@firstNotNullOfOrNull null
            URLDecoder.decode(part.substring(separator + 1), "UTF-8")
        }
    } catch (e: Exception) {
        null
    }

    private fun numericOrString(value: String): Any =
        value.toLongOrNull() ?: value

    private fun hexToBytes(value: String): ByteArray? {
        val clean = value.trim()
        if (clean.length != 32 || clean.length % 2 != 0) return null
        val output = ByteArray(clean.length / 2)
        for (index in output.indices) {
            val high = Character.digit(clean[index * 2], 16)
            val low = Character.digit(clean[index * 2 + 1], 16)
            if (high < 0 || low < 0) return null
            output[index] = ((high shl 4) or low).toByte()
        }
        return output
    }

    private class XiaomiApiException(message: String) : Exception(message)

    private companion object {
        const val ACCOUNT_ORIGIN = "https://account.xiaomi.com"
        const val ACCOUNT_SERVICE_LOGIN = "$ACCOUNT_ORIGIN/pass/serviceLogin"
        const val ACCOUNT_SERVICE_LOGIN_AUTH2 = "$ACCOUNT_ORIGIN/pass/serviceLoginAuth2"
        const val IDENTITY_LIST = "$ACCOUNT_ORIGIN/identity/list"
        const val IDENTITY_SEND_EMAIL_TICKET = "$ACCOUNT_ORIGIN/identity/auth/sendEmailTicket"
        const val IDENTITY_VERIFY_EMAIL = "$ACCOUNT_ORIGIN/identity/auth/verifyEmail"
        const val IDENTITY_FLAG_EMAIL = 8
        const val SDK_VERSION = "accountsdk-18.8.15"
        val REGIONS = listOf("cn", "de", "us", "ru", "tw", "sg", "in", "i2")
    }
}
