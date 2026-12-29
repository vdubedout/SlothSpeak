package com.slothspeak.tools

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Fail-closed SSRF, scheme, and private-network validator for untrusted external URLs.
 *
 * Shared by [OpenGraphFetcher], [com.slothspeak.tools.plugins.BraveSearchPlugin], and
 * external media/link loading so private LAN endpoints, loopback interfaces, link-local
 * cloud metadata (`169.254.169.254`), and unsafe URI schemes are consistently rejected.
 */
object UrlSafetyValidator {

    private val ALLOWED_CLICK_SCHEMES = setOf("http", "https", "mailto")
    private val SENSITIVE_HEADERS = listOf("Authorization", "Cookie", "Proxy-Authorization")

    /**
     * Returns `true` only if [rawUrl] is an external `https://` URL with a valid non-blank host
     * that is not a local/internal hostname or a private/non-public IP literal.
     *
     * Does not perform DNS resolution; use [createSsrfSafeDns] / [createSsrfSafeOkHttpClient]
     * when making network requests so DNS answers pointing to private IPs are also blocked.
     */
    fun isSafeExternalHttpsUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.isISOControl() }) {
            return false
        }
        val url = trimmed.toHttpUrlOrNull() ?: return false
        if (url.scheme != "https") return false
        return isSafeExternalHost(url.host)
    }

    /**
     * Validates a user-clickable URI against the allowed external click schemes
     * (`http`, `https`, `mailto`).
     */
    fun isSafeClickUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isISOControl() }) return false
        val colonIdx = trimmed.indexOf(':')
        if (colonIdx <= 0) return false
        val scheme = trimmed.substring(0, colonIdx).lowercase()
        if (scheme !in ALLOWED_CLICK_SCHEMES) return false

        return when (scheme) {
            "http", "https" -> {
                if (trimmed.any { it.isWhitespace() }) return false
                val url = trimmed.toHttpUrlOrNull() ?: return false
                url.host.isNotBlank()
            }
            "mailto" -> trimmed.substring(colonIdx + 1).trim().isNotEmpty()
            else -> false
        }
    }

    /**
     * Returns `true` if [address] is a non-public, loopback, link-local, site-local, multicast,
     * CGNAT, ULA, benchmarking, reserved, or IPv4-mapped private address that must be blocked
     * for outbound untrusted requests.
     */
    fun isBlockedAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) {
            return true
        }
        val bytes = address.address
        return when (bytes.size) {
            4 -> isBlockedIpv4(bytes)
            16 -> isBlockedIpv6(bytes)
            else -> true
        }
    }

    /**
     * Wraps [delegate] so resolution fails closed if it returns no addresses or if ANY
     * returned [InetAddress] is blocked by [isBlockedAddress].
     */
    fun createSsrfSafeDns(delegate: Dns = Dns.SYSTEM): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val addresses = delegate.lookup(hostname)
            if (addresses.isEmpty()) {
                throw IOException("Blocked private or non-public address for $hostname")
            }
            for (address in addresses) {
                if (isBlockedAddress(address)) {
                    throw IOException("Blocked private or non-public address for $hostname")
                }
            }
            return addresses
        }
    }

    /**
     * Builds an [OkHttpClient] hardened against SSRF and secret leakage:
     * - enforces [createSsrfSafeDns] on every lookup,
     * - validates the initial URL, every redirect target, and the connected socket address,
     * - strips `Authorization`, `Cookie`, and `Proxy-Authorization` headers, and
     * - configures bounded connect, read, write, and call timeouts.
     */
    fun createSsrfSafeOkHttpClient(
        baseBuilder: OkHttpClient.Builder = OkHttpClient.Builder(),
        dns: Dns = Dns.SYSTEM,
        allowHttpForTest: Boolean = false
    ): OkHttpClient {
        return baseBuilder
            .dns(createSsrfSafeDns(dns))
            .followRedirects(true)
            .followSslRedirects(allowHttpForTest)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val request = chain.request()
                validateTargetUrl(request.url, allowHttpForTest)
                chain.proceed(stripSensitiveHeaders(request))
            }
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                validateTargetUrl(request.url, allowHttpForTest)
                val connectedAddress = chain.connection()?.socket()?.inetAddress
                if (connectedAddress != null && isBlockedAddress(connectedAddress)) {
                    throw IOException("Blocked private or non-public address for ${request.url.host}")
                }
                val response = chain.proceed(stripSensitiveHeaders(request))
                if (response.isRedirect) {
                    val location = response.header("Location")
                    if (location != null) {
                        val target = request.url.resolve(location)
                        if (target == null) {
                            response.close()
                            throw IOException("Blocked invalid redirect target: $location")
                        }
                        try {
                            validateTargetUrl(target, allowHttpForTest)
                        } catch (e: IOException) {
                            response.close()
                            throw e
                        }
                    }
                }
                response
            }
            .build()
    }

    private fun validateTargetUrl(url: HttpUrl, allowHttp: Boolean) {
        val schemeAllowed = url.scheme == "https" || (allowHttp && url.scheme == "http")
        if (!schemeAllowed) {
            throw IOException("Blocked non-HTTPS URL scheme: ${url.scheme}")
        }
        if (!isSafeExternalHost(url.host)) {
            throw IOException("Blocked unsafe or private host: ${url.host}")
        }
    }

    private fun stripSensitiveHeaders(request: Request): Request {
        var builder: Request.Builder? = null
        for (header in SENSITIVE_HEADERS) {
            if (request.header(header) != null) {
                if (builder == null) builder = request.newBuilder()
                builder.removeHeader(header)
            }
        }
        return builder?.build() ?: request
    }

    internal fun isSafeExternalHost(rawHost: String): Boolean {
        val host = rawHost.trim().trimEnd('.').removePrefix("[").removeSuffix("]").lowercase()
        if (host.isEmpty()) return false
        if (host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".internal")
        ) {
            return false
        }
        val literal = parseIpLiteralOrNull(host)
        if (literal != null && isBlockedAddress(literal)) {
            return false
        }
        return true
    }

    /**
     * Parses [host] as a numeric IPv4 (including decimal/octal/hex/short `inet_aton` forms)
     * or IPv6 literal without ever issuing a DNS query.
     * Returns `null` if [host] is a domain name or malformed literal.
     */
    private fun parseIpLiteralOrNull(host: String): InetAddress? {
        parseIpv4AtonOrNull(host)?.let { return it }
        if (':' in host && host.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
            return try {
                // Strings containing ':' are parsed numerically by InetAddress without DNS.
                InetAddress.getByName(host)
            } catch (_: UnknownHostException) {
                null
            }
        }
        return null
    }

    private fun parseIpv4AtonOrNull(host: String): InetAddress? {
        val parts = host.split('.')
        if (parts.size !in 1..4) return null

        val values = LongArray(parts.size)
        for (i in parts.indices) {
            val part = parts[i]
            if (part.isEmpty()) return null
            val parsed = when {
                part.startsWith("0x", ignoreCase = true) -> {
                    val hex = part.substring(2)
                    if (hex.isEmpty() || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                    hex.toLongOrNull(16)
                }
                part.length > 1 && part.startsWith('0') -> {
                    if (!part.all { it in '0'..'7' }) return null
                    part.toLongOrNull(8)
                }
                else -> {
                    if (!part.all { it in '0'..'9' }) return null
                    part.toLongOrNull(10)
                }
            } ?: return null
            if (parsed < 0) return null
            values[i] = parsed
        }

        val addr32: Long = when (values.size) {
            1 -> {
                if (values[0] > 0xFFFFFFFFL) return null
                values[0]
            }
            2 -> {
                if (values[0] > 0xFFL || values[1] > 0xFFFFFFL) return null
                (values[0] shl 24) or values[1]
            }
            3 -> {
                if (values[0] > 0xFFL || values[1] > 0xFFL || values[2] > 0xFFFFL) return null
                (values[0] shl 24) or (values[1] shl 16) or values[2]
            }
            4 -> {
                if (values.any { it > 0xFFL }) return null
                (values[0] shl 24) or (values[1] shl 16) or (values[2] shl 8) or values[3]
            }
            else -> return null
        }

        val bytes = byteArrayOf(
            ((addr32 ushr 24) and 0xFF).toByte(),
            ((addr32 ushr 16) and 0xFF).toByte(),
            ((addr32 ushr 8) and 0xFF).toByte(),
            (addr32 and 0xFF).toByte()
        )
        return try {
            InetAddress.getByAddress(bytes)
        } catch (_: UnknownHostException) {
            null
        }
    }

    private fun isBlockedIpv4(bytes: ByteArray): Boolean {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF

        return when {
            b0 == 0 -> true // 0.0.0.0/8 ("this network")
            b0 == 10 -> true // 10.0.0.0/8 (RFC1918)
            b0 == 100 && b1 in 64..127 -> true // 100.64.0.0/10 (CGNAT)
            b0 == 127 -> true // 127.0.0.0/8 (loopback)
            b0 == 169 && b1 == 254 -> true // 169.254.0.0/16 (link-local / cloud metadata)
            b0 == 172 && b1 in 16..31 -> true // 172.16.0.0/12 (RFC1918)
            b0 == 192 && b1 == 0 && b2 == 0 -> true // 192.0.0.0/24 (IETF protocol assignments)
            b0 == 192 && b1 == 168 -> true // 192.168.0.0/16 (RFC1918)
            b0 == 198 && (b1 == 18 || b1 == 19) -> true // 198.18.0.0/15 (benchmarking)
            b0 in 224..239 -> true // 224.0.0.0/4 (multicast)
            b0 >= 240 -> true // 240.0.0.0/4 (reserved / broadcast)
            else -> false
        }
    }

    private fun isBlockedIpv6(bytes: ByteArray): Boolean {
        // ::/128 (unspecified)
        var allZero = true
        for (b in bytes) {
            if (b.toInt() != 0) {
                allZero = false
                break
            }
        }
        if (allZero) return true

        // ::1/128 (loopback)
        var firstFifteenZero = true
        for (i in 0 until 15) {
            if (bytes[i].toInt() != 0) {
                firstFifteenZero = false
                break
            }
        }
        if (firstFifteenZero && bytes[15].toInt() == 1) return true

        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF

        // fc00::/7 (Unique Local Addresses)
        if ((b0 and 0xFE) == 0xFC) return true

        // fe80::/10 (Link-local)
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true

        // ff00::/8 (Multicast)
        if (b0 == 0xFF) return true

        // IPv4-mapped IPv6 ::ffff:0:0/96
        var ipv4MappedPrefix = true
        for (i in 0 until 10) {
            if (bytes[i].toInt() != 0) {
                ipv4MappedPrefix = false
                break
            }
        }
        if (ipv4MappedPrefix &&
            (bytes[10].toInt() and 0xFF) == 0xFF &&
            (bytes[11].toInt() and 0xFF) == 0xFF
        ) {
            return isBlockedIpv4(bytes.copyOfRange(12, 16))
        }

        return false
    }
}
