package app.scalemate.xiaomi

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

internal data class XiaomiHttpResponse(
    val code: Int,
    val body: String,
    val bodyBytes: ByteArray,
    val location: String?,
    val headers: Map<String, String>,
    val setCookies: List<String>,
)

internal interface XiaomiHttp {
    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        cookies: Map<String, String> = emptyMap(),
        followRedirects: Boolean = true,
    ): XiaomiHttpResponse

    fun post(
        url: String,
        headers: Map<String, String> = emptyMap(),
        cookies: Map<String, String> = emptyMap(),
        body: String? = null,
        followRedirects: Boolean = false,
    ): XiaomiHttpResponse
}

internal class UrlConnectionXiaomiHttp(
    private val cookieJar: XiaomiCookieJar,
    private val timeoutMillis: Int = 15_000,
) : XiaomiHttp {
    override fun get(
        url: String,
        headers: Map<String, String>,
        cookies: Map<String, String>,
        followRedirects: Boolean,
    ): XiaomiHttpResponse = execute("GET", url, headers, cookies, null, followRedirects)

    override fun post(
        url: String,
        headers: Map<String, String>,
        cookies: Map<String, String>,
        body: String?,
        followRedirects: Boolean,
    ): XiaomiHttpResponse = execute("POST", url, headers, cookies, body, followRedirects)

    private fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        cookies: Map<String, String>,
        body: String?,
        followRedirects: Boolean,
    ): XiaomiHttpResponse {
        var currentUrl = url
        var currentMethod = method
        var currentBody = body
        var hops = 0
        while (true) {
            val connection = URI(currentUrl).toURL().openConnection() as HttpURLConnection
            connection.requestMethod = currentMethod
            connection.instanceFollowRedirects = false
            connection.connectTimeout = timeoutMillis
            connection.readTimeout = timeoutMillis
            connection.setRequestProperty("Accept-Encoding", "identity")
            headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            val cookieHeader = buildCookieHeader(currentUrl, cookies)
            if (cookieHeader.isNotEmpty()) connection.setRequestProperty("Cookie", cookieHeader)
            if (currentMethod == "POST") {
                connection.doOutput = true
                val bytes = (currentBody ?: "").toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val response = read(connection)
            cookieJar.store(currentUrl, response)
            val location = response.location
            if (followRedirects && response.code in 301..308 && !location.isNullOrBlank() && hops < 6) {
                hops++
                currentUrl = URI(currentUrl).resolve(location).toString()
                if (response.code == 303) {
                    currentMethod = "GET"
                    currentBody = null
                }
                continue
            }
            return response
        }
    }

    private fun read(connection: HttpURLConnection): XiaomiHttpResponse {
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val bytes = stream?.use { input ->
            ByteArrayOutputStream().also { output -> input.copyTo(output) }.toByteArray()
        } ?: ByteArray(0)
        val headers = linkedMapOf<String, String>()
        connection.headerFields.forEach { (key, values) ->
            if (key != null && values.isNotEmpty()) headers[key.lowercase()] = values.first()
        }
        val setCookies = connection.headerFields.entries
            .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
            .flatMap { it.value }
        val location = connection.getHeaderField("Location")
        connection.disconnect()
        return XiaomiHttpResponse(
            code = code,
            body = String(bytes, Charsets.UTF_8),
            bodyBytes = bytes,
            location = location,
            headers = headers,
            setCookies = setCookies,
        )
    }

    private fun buildCookieHeader(url: String, explicit: Map<String, String>): String {
        val host = URI(url).host.orEmpty()
        val values = linkedMapOf<String, String>()
        cookieJar.cookiesFor(host).forEach { values[it.first] = it.second }
        explicit.forEach { (key, value) -> values[key] = value }
        return values.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }
}

internal class XiaomiCookieJar {
    private data class Stored(val name: String, val value: String, val domain: String)

    private val cookies = mutableListOf<Stored>()

    fun set(name: String, value: String, domain: String) {
        cookies.removeAll { it.name == name && it.domain == domain }
        cookies += Stored(name, value, domain)
    }

    fun get(name: String): String? = cookies.lastOrNull { it.name == name }?.value

    fun clear() {
        cookies.clear()
    }

    fun cookiesFor(host: String): List<Pair<String, String>> =
        cookies.filter { matches(host, it.domain) }.map { it.name to it.value }

    fun store(url: String, response: XiaomiHttpResponse) {
        val host = URI(url).host.orEmpty()
        response.setCookies.forEach { raw ->
            val parts = raw.split(';')
            val pair = parts.firstOrNull()?.trim().orEmpty()
            val separator = pair.indexOf('=')
            if (separator <= 0) return@forEach
            val name = pair.substring(0, separator).trim()
            val value = pair.substring(separator + 1).trim()
            val domain = parts.drop(1)
                .map { it.trim() }
                .firstOrNull { it.startsWith("domain=", ignoreCase = true) }
                ?.substringAfter('=')
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: host
            set(name, value, domain)
        }
    }

    private fun matches(host: String, domain: String): Boolean {
        val normalized = domain.removePrefix(".").lowercase()
        val target = host.lowercase()
        return target == normalized || target.endsWith(".$normalized")
    }
}

internal fun formEncode(value: String): String = URLEncoder.encode(value, "UTF-8")
