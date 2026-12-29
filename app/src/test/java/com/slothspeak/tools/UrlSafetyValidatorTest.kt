package com.slothspeak.tools

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.SocketFactory
import kotlin.concurrent.thread

class UrlSafetyValidatorTest {

    @Test
    fun isSafeExternalHttpsUrl_allowsPublicHttpsUrls() {
        assertTrue(UrlSafetyValidator.isSafeExternalHttpsUrl("https://example.com"))
        assertTrue(UrlSafetyValidator.isSafeExternalHttpsUrl("https://api.github.com/repos/owner/repo?q=1"))
        assertTrue(UrlSafetyValidator.isSafeExternalHttpsUrl("https://93.184.216.34/image.png"))
        assertTrue(UrlSafetyValidator.isSafeExternalHttpsUrl("https://1.1.1.1"))
        assertTrue(UrlSafetyValidator.isSafeExternalHttpsUrl("https://[2606:4700:4700::1111]/"))
    }

    @Test
    fun isSafeExternalHttpsUrl_rejectsNonHttpsSchemesAndMalformed() {
        assertFalse(UrlSafetyValidator.isSafeExternalHttpsUrl(""))
        assertFalse(UrlSafetyValidator.isSafeExternalHttpsUrl("   "))
        assertFalse(UrlSafetyValidator.isSafeExternalHttpsUrl("http://example.com"))
        assertFalse(UrlSafetyValidator.isSafeExternalHttpsUrl("javascript:alert(1)"))
        assertFalse(UrlSafetyValidator.isSafeExternalHttpsUrl("file:///etc/passwd"))
        assertFalse(UrlSafetyValidator.isSafeExternalHttpsUrl("data:image/png;base64,AAAA"))
        assertFalse(UrlSafetyValidator.isSafeExternalHttpsUrl("mailto:user@example.com"))
        assertFalse(UrlSafetyValidator.isSafeExternalHttpsUrl("https://example.com/with spaces"))
    }

    @Test
    fun isSafeExternalHttpsUrl_rejectsLocalAndInternalHostnames() {
        assertFalse(UrlSafetyValidator.isSafeExternalHttpsUrl("https://localhost/api"))
        assertFalse(UrlSafetyValidator.isSafeExternalHttpsUrl("https://LOCALHOST:8080/"))
        assertFalse(UrlSafetyValidator.isSafeExternalHttpsUrl("https://localhost./"))
        assertFalse(UrlSafetyValidator.isSafeExternalHttpsUrl("https://sub.localhost/"))
        assertFalse(UrlSafetyValidator.isSafeExternalHttpsUrl("https://printer.local/"))
        assertFalse(UrlSafetyValidator.isSafeExternalHttpsUrl("https://metadata.google.internal/"))
    }

    @Test
    fun isSafeExternalHttpsUrl_rejectsPrivateLoopbackCgnatLinkLocalMulticastAndIpv6MappedIps() {
        val blockedUrls = listOf(
            "https://0.0.0.0/",
            "https://127.0.0.1/",
            "https://127.1.2.3:8443/",
            "https://10.0.0.1/",
            "https://172.16.0.1/",
            "https://172.31.255.254/",
            "https://192.0.0.1/",
            "https://192.168.1.1/",
            "https://100.64.0.1/",
            "https://100.127.255.254/",
            "https://169.254.169.254/latest/meta-data/",
            "https://198.18.0.1/",
            "https://224.0.0.1/",
            "https://240.0.0.1/",
            "https://255.255.255.255/",
            "https://[::]/",
            "https://[::1]/",
            "https://[fc00::1]/",
            "https://[fd12:3456:789a::1]/",
            "https://[fe80::1]/",
            "https://[ff02::1]/",
            "https://[::ffff:127.0.0.1]/",
            "https://[::ffff:169.254.169.254]/",
            "https://[::ffff:10.0.0.1]/",
            "https://[::ffff:7f00:1]/",
            "https://0x7f000001/",
            "https://2130706433/",
            "https://0177.0.0.1/",
            "https://127.1/"
        )
        for (url in blockedUrls) {
            assertFalse("Expected blocked URL: $url", UrlSafetyValidator.isSafeExternalHttpsUrl(url))
        }
    }

    @Test
    fun isSafeClickUrl_alignsWithHttpHttpsMailtoAllowlist() {
        assertTrue(UrlSafetyValidator.isSafeClickUrl("https://example.com"))
        assertTrue(UrlSafetyValidator.isSafeClickUrl("HTTP://EXAMPLE.COM/path"))
        assertTrue(UrlSafetyValidator.isSafeClickUrl("mailto:user@example.com"))

        assertFalse(UrlSafetyValidator.isSafeClickUrl("javascript:alert(1)"))
        assertFalse(UrlSafetyValidator.isSafeClickUrl("data:text/html,<script>"))
        assertFalse(UrlSafetyValidator.isSafeClickUrl("file:///etc/passwd"))
        assertFalse(UrlSafetyValidator.isSafeClickUrl("intent://scan/#Intent;end"))
        assertFalse(UrlSafetyValidator.isSafeClickUrl("mailto:   "))
        assertFalse(UrlSafetyValidator.isSafeClickUrl("no-scheme"))
    }

    @Test
    fun isBlockedAddress_blocksAllPrivateRangesIncludingIpv4Mapped16ByteAddresses() {
        val blocked16ByteMappedLoopback = InetAddress.getByAddress(
            byteArrayOf(
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1,
                127, 0, 0, 1
            )
        )
        val blocked16ByteMappedMetadata = InetAddress.getByAddress(
            byteArrayOf(
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1,
                169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()
            )
        )
        val publicIpv4 = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
        val publicIpv6 = InetAddress.getByName("2606:4700:4700::1111")

        assertTrue(UrlSafetyValidator.isBlockedAddress(blocked16ByteMappedLoopback))
        assertTrue(UrlSafetyValidator.isBlockedAddress(blocked16ByteMappedMetadata))
        assertFalse(UrlSafetyValidator.isBlockedAddress(publicIpv4))
        assertFalse(UrlSafetyValidator.isBlockedAddress(publicIpv6))
    }

    @Test
    fun createSsrfSafeDns_allowsPublicAndBlocksMixedOrPrivateAnswers() {
        val publicAddr = InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34))
        val privateAddr = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        val allowedDns = UrlSafetyValidator.createSsrfSafeDns(object : Dns {
            override fun lookup(hostname: String) = listOf(publicAddr)
        })
        assertEquals(listOf(publicAddr), allowedDns.lookup("example.com"))

        val mixedDns = UrlSafetyValidator.createSsrfSafeDns(object : Dns {
            override fun lookup(hostname: String) = listOf(publicAddr, privateAddr)
        })
        try {
            mixedDns.lookup("rebind.example.com")
            fail("Expected IOException for mixed public+private DNS answer")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("Blocked private or non-public address"))
        }

        val emptyDns = UrlSafetyValidator.createSsrfSafeDns(object : Dns {
            override fun lookup(hostname: String) = emptyList<InetAddress>()
        })
        try {
            emptyDns.lookup("empty.example.com")
            fail("Expected IOException for empty DNS answer")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("Blocked private or non-public address"))
        }
    }

    @Test
    fun createSsrfSafeOkHttpClient_stripsSensitiveHeadersAndBlocksUnsafeRedirects() {
        val capturedHeaders = CopyOnWriteArrayList<String>()
        val publicIp = InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34))

        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val serverThread = thread(start = true) {
                while (!server.isClosed) {
                    val client = try {
                        server.accept()
                    } catch (_: IOException) {
                        break
                    }
                    client.use { sock ->
                        val lines = mutableListOf<String>()
                        val reader = sock.getInputStream().bufferedReader()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            lines += line
                        }
                        capturedHeaders += lines
                        val requestLine = lines.firstOrNull().orEmpty()
                        val body = if (requestLine.contains("/redirect-unsafe")) {
                            "HTTP/1.1 302 Found\r\nLocation: http://169.254.169.254/latest/meta-data/\r\nContent-Length: 0\r\n\r\n"
                        } else {
                            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK"
                        }
                        sock.getOutputStream().write(body.toByteArray())
                        sock.getOutputStream().flush()
                    }
                }
            }

            try {
                // SocketFactory that connects to the local test server while reporting publicIp as socket.inetAddress.
                val fakePublicSocketFactory = object : SocketFactory() {
                    override fun createSocket(): Socket = SpoofedAddressSocket(server.localPort, publicIp)
                    override fun createSocket(host: String?, port: Int): Socket = createSocket()
                    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = createSocket()
                    override fun createSocket(host: InetAddress?, port: Int): Socket = createSocket()
                    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = createSocket()
                }

                val publicDns = object : Dns {
                    override fun lookup(hostname: String) = listOf(publicIp)
                }

                val client = UrlSafetyValidator.createSsrfSafeOkHttpClient(
                    baseBuilder = OkHttpClient.Builder().socketFactory(fakePublicSocketFactory),
                    dns = publicDns,
                    allowHttpForTest = true
                )

                val okRequest = Request.Builder()
                    .url("http://public.example/ok")
                    .header("Authorization", "Bearer secret-token")
                    .header("Cookie", "session=abc")
                    .build()

                client.newCall(okRequest).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("OK", resp.body?.string())
                }

                assertTrue(capturedHeaders.none { it.startsWith("Authorization:", ignoreCase = true) })
                assertTrue(capturedHeaders.none { it.startsWith("Cookie:", ignoreCase = true) })

                val redirectRequest = Request.Builder()
                    .url("http://public.example/redirect-unsafe")
                    .build()
                try {
                    client.newCall(redirectRequest).execute().close()
                    fail("Expected redirect to 169.254.169.254 to be blocked")
                } catch (expected: IOException) {
                    assertTrue(expected.message.orEmpty().contains("Blocked"))
                }

                // Default production client rejects http:// immediately.
                val strictClient = UrlSafetyValidator.createSsrfSafeOkHttpClient(
                    dns = publicDns,
                    allowHttpForTest = false
                )
                try {
                    strictClient.newCall(Request.Builder().url("http://public.example/ok").build()).execute().close()
                    fail("Expected http:// to be rejected when allowHttpForTest=false")
                } catch (expected: IOException) {
                    assertTrue(expected.message.orEmpty().contains("non-HTTPS"))
                }
            } finally {
                server.close()
                serverThread.join(2000)
            }
        }
    }

    private class SpoofedAddressSocket(
        private val targetPort: Int,
        private val reportedAddress: InetAddress
    ) : Socket() {
        private val delegate = Socket()

        override fun connect(endpoint: SocketAddress) {
            delegate.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), targetPort))
        }

        override fun connect(endpoint: SocketAddress, timeout: Int) {
            delegate.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), targetPort), timeout)
        }

        override fun getInetAddress(): InetAddress = reportedAddress
        override fun getInputStream(): InputStream = delegate.getInputStream()
        override fun getOutputStream(): OutputStream = delegate.getOutputStream()
        override fun close() = delegate.close()
        override fun isClosed(): Boolean = delegate.isClosed
        override fun setSoTimeout(timeout: Int) {
            delegate.soTimeout = timeout
        }
        override fun getSoTimeout(): Int = delegate.soTimeout
    }
}
