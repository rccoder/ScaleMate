package app.scalemate.xiaomi

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.URLDecoder

class XiaomiCloudClientTest {
    private val security = "MDEyMzQ1Njc4OWFiY2RlZg=="
    private val serviceToken = "service-token"
    private val stsLocation = "https://sts.api.io.mi.com/sts?ticket=abc"

    @Test
    fun loginWithoutSecondFactorReadsDevices() = runBlocking {
        val (fake, client) = fakeClient()
        fake.loginResponses(
            step2 = JSONObject()
                .put("ssecurity", security)
                .put("userId", 1001)
                .put("location", stsLocation)
                .toString(),
        )
        fake.deviceResponses()

        val result = client.login("user", "secret".toCharArray(), "cn")

        val devices = (result as XiaomiStepResult.Devices).devices
        assertEquals(1, devices.size)
        assertEquals("blt.3.abc", devices.first().did)
        assertEquals("cn", devices.first().region)
        assertTrue(fake.paths().any { it.endsWith("/v2/homeroom/gethome") })
        assertTrue(fake.paths().any { it.endsWith("/v2/home/home_device_list") })
        val deviceData = fake.decryptedData("/v2/home/home_device_list")
        val request = JSONObject(deviceData)
        assertEquals(1L, request.optLong("home_id"))
        assertEquals(1001L, request.optLong("home_owner"))
    }

    @Test
    fun captchaCanBeRetriedAndKeepsLoginFields() = runBlocking {
        val (fake, client) = fakeClient()
        fake.loginResponses(
            step2 = JSONObject()
                .put("captchaUrl", "/pass/getCode?icode=1")
                .toString(),
        )

        val first = client.login("user", "secret".toCharArray(), "cn")
        assertTrue(first is XiaomiStepResult.Captcha)
        assertTrue(fake.paths().any { it.contains("/pass/getCode") })

        fake.deviceResponses()
        fake.replaceNextAuth2(
            JSONObject()
                .put("ssecurity", security)
                .put("userId", 1001)
                .put("location", stsLocation)
                .toString(),
        )
        val second = client.submitCaptcha("ab12")
        assertTrue(second is XiaomiStepResult.Devices)
        val authCall = fake.calls.last { it.url.contains("serviceLoginAuth2") }
        assertTrue(authCall.url.contains("captCode=ab12"))
        assertTrue(authCall.url.contains("hash="))
    }

    @Test
    fun emailSecondFactorCompletesAndReadsDevices() = runBlocking {
        val (fake, client) = fakeClient()
        fake.loginResponses(
            step2 = JSONObject()
                .put(
                    "notificationUrl",
                    "https://account.xiaomi.com/identity/authStart?context=ctx-1",
                )
                .toString(),
        )

        val first = client.login("user", "secret".toCharArray(), "cn")
        assertTrue(first is XiaomiStepResult.EmailCode)
        assertTrue(fake.paths().any { it.endsWith("/identity/list") })
        assertTrue(fake.paths().any { it.endsWith("/identity/auth/verifyEmail") })
        assertTrue(fake.paths().any { it.endsWith("/identity/auth/sendEmailTicket") })

        fake.deviceResponses()
        val second = client.submitEmailCode("123456")
        assertTrue(second is XiaomiStepResult.Devices)
        val verify = fake.calls.last {
            it.method == "POST" && it.url.contains("/identity/auth/verifyEmail")
        }
        assertTrue(verify.url.contains("ticket=123456"))
        assertTrue(verify.url.contains("_flag=8"))
        assertTrue(verify.cookies["identity_session"] == "session-1")
    }

    @Test
    fun fetchBeaconKeyReturnsSixteenBytes() = runBlocking {
        val (fake, client) = fakeClient()
        fake.loginResponses(
            step2 = JSONObject()
                .put("ssecurity", security)
                .put("userId", 1001)
                .put("location", stsLocation)
                .toString(),
        )
        fake.deviceResponses()
        val devices = (client.login("user", "secret".toCharArray(), "cn") as XiaomiStepResult.Devices)
            .devices

        fake.beaconKeyResponse("00112233445566778899aabbccddeeff")
        val key = client.fetchBeaconKey(devices.first())

        assertEquals(16, (key as XiaomiStepResult.Key).key.size)
        val data = fake.decryptedData("/v2/device/blt_get_beaconkey")
        assertEquals("blt.3.abc", JSONObject(data).optString("did"))
    }

    @Test
    fun wrongPasswordIsReportedWithoutDetails() = runBlocking {
        val (fake, client) = fakeClient()
        fake.loginResponses(
            step2 = JSONObject().put("code", 70016).put("desc", "bad password").toString(),
        )

        val result = client.login("user", "wrong".toCharArray(), "cn")

        assertEquals(
            XiaomiFailure.INVALID_CREDENTIALS,
            (result as XiaomiStepResult.Failure).kind,
        )
        assertTrue(fake.calls.none { it.url.contains("wrong") })
    }

    private fun fakeClient(): Pair<FakeXiaomiHttp, XiaomiCloudClient> {
        val jar = XiaomiCookieJar()
        val fake = FakeXiaomiHttp(jar, security, stsLocation, serviceToken)
        return fake to XiaomiCloudClient(jar) { fake }
    }

    private class FakeXiaomiHttp(
        private val jar: XiaomiCookieJar,
        private val security: String,
        private val stsLocation: String,
        private val serviceToken: String,
    ) : XiaomiHttp {
        val calls = mutableListOf<Call>()
        private var step2Body: String = ""
        private var nextAuth2: String? = null

        fun loginResponses(step2: String) {
            step2Body = step2
        }

        fun replaceNextAuth2(body: String) {
            nextAuth2 = body
        }

        fun deviceResponses() {
            device = true
        }

        fun beaconKeyResponse(key: String) {
            beaconKey = key
        }

        fun paths(): List<String> = calls.map { URI(it.url).path }

        fun decryptedData(suffix: String): String {
            val call = calls.last { it.url.contains(suffix) }
            val query = query(call.url)
            val signed = XiaomiCrypto.signedNonce(query.getValue("ssecurity"), query.getValue("_nonce"))
            return XiaomiCrypto.decryptResponse(signed, query.getValue("data"))
        }

        private var device = false
        private var beaconKey: String? = null

        override fun get(
            url: String,
            headers: Map<String, String>,
            cookies: Map<String, String>,
            followRedirects: Boolean,
        ): XiaomiHttpResponse = respond(Call("GET", url, headers, cookies, null))

        override fun post(
            url: String,
            headers: Map<String, String>,
            cookies: Map<String, String>,
            body: String?,
            followRedirects: Boolean,
        ): XiaomiHttpResponse = respond(Call("POST", url, headers, cookies, body))

        private fun respond(call: Call): XiaomiHttpResponse {
            calls += call
            val path = URI(call.url).path
            val response = when {
                path.endsWith("/pass/serviceLogin") -> json(
                    "&&&START&&&" + JSONObject().put("_sign", "sign-value").toString(),
                )
                path.endsWith("/pass/serviceLoginAuth2") -> {
                    val body = nextAuth2 ?: step2Body
                    nextAuth2 = null
                    json(body)
                }
                path.contains("/pass/getCode") -> XiaomiHttpResponse(
                    code = 200,
                    body = "png",
                    bodyBytes = byteArrayOf(1, 2, 3, 4),
                    location = null,
                    headers = emptyMap(),
                    setCookies = emptyList(),
                )
                call.url.startsWith(stsLocation) || path == "/sts" -> XiaomiHttpResponse(
                    code = 200,
                    body = "ok",
                    bodyBytes = "ok".toByteArray(),
                    location = null,
                    headers = emptyMap(),
                    setCookies = listOf("serviceToken=$serviceToken; domain=.sts.api.io.mi.com"),
                )
                path.endsWith("/identity/list") -> json(
                    JSONObject().put("code", 2).put("flag", 8).toString(),
                    listOf("identity_session=session-1; domain=account.xiaomi.com"),
                )
                path.endsWith("/identity/auth/sendEmailTicket") -> json("{\"code\":0}")
                path.endsWith("/identity/auth/verifyEmail") -> if (call.method == "GET") {
                    json("{\"code\":0}")
                } else {
                    json(
                        JSONObject()
                            .put("code", 0)
                            .put(
                                "location",
                                "https://account.xiaomi.com/pass/serviceLoginAuth2/end?ticket=end",
                            )
                            .toString(),
                    )
                }
                path.endsWith("/serviceLoginAuth2/end") -> XiaomiHttpResponse(
                    code = 302,
                    body = "",
                    bodyBytes = ByteArray(0),
                    location = stsLocation,
                    headers = mapOf("extension-pragma" to JSONObject().put("ssecurity", security).toString()),
                    setCookies = emptyList(),
                )
                path.endsWith("/v2/homeroom/gethome") -> encrypted(call, """{"result":{"homelist":[{"id":1}]}}""")
                path.endsWith("/v2/user/get_device_cnt") -> encrypted(
                    call,
                    """{"result":{"share":{"share_family":[]}}}""",
                )
                path.endsWith("/v2/home/home_device_list") -> encrypted(
                    call,
                    if (device) {
                        """{"result":{"device_info":[{"did":"blt.3.abc","name":"S400","model":"MJTZC01YM","mac":"AA:BB"}]}}"""
                    } else {
                        """{"result":{"device_info":[]}}"""
                    },
                )
                path.endsWith("/v2/device/blt_get_beaconkey") -> encrypted(
                    call,
                    """{"result":{"beaconkey":"${beaconKey.orEmpty()}"}}""",
                )
                else -> XiaomiHttpResponse(
                    code = 404,
                    body = "",
                    bodyBytes = ByteArray(0),
                    location = null,
                    headers = emptyMap(),
                    setCookies = emptyList(),
                )
            }
            jar.store(call.url, response)
            return response
        }

        private fun encrypted(call: Call, plain: String): XiaomiHttpResponse {
            val query = query(call.url)
            val signed = XiaomiCrypto.signedNonce(query.getValue("ssecurity"), query.getValue("_nonce"))
            val payload = XiaomiCrypto.encryptRc4(signed, plain)
            return XiaomiHttpResponse(
                code = 200,
                body = payload,
                bodyBytes = payload.toByteArray(),
                location = null,
                headers = emptyMap(),
                setCookies = emptyList(),
            )
        }

        private fun json(body: String, setCookies: List<String> = emptyList()) = XiaomiHttpResponse(
            code = 200,
            body = body,
            bodyBytes = body.toByteArray(),
            location = null,
            headers = emptyMap(),
            setCookies = setCookies,
        )

        private fun query(url: String): Map<String, String> =
            URI(url).rawQuery.orEmpty().split('&').mapNotNull { part ->
                val index = part.indexOf('=')
                if (index <= 0) null else {
                    URLDecoder.decode(part.substring(0, index), "UTF-8") to
                        URLDecoder.decode(part.substring(index + 1), "UTF-8")
                }
            }.toMap()
    }

    private data class Call(
        val method: String,
        val url: String,
        val headers: Map<String, String>,
        val cookies: Map<String, String>,
        val body: String?,
    )
}
