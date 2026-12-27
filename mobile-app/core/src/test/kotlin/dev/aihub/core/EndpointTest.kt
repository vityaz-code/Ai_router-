package dev.aihub.core

import java.net.InetAddress
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointTest {
    @Test
    fun `accepts VPN addresses`() {
        val accepted = mapOf(
            "http://100.101.102.103:8080" to "http://100.101.102.103:8080", // Tailscale
            " 10.8.0.1:8080/ " to "http://10.8.0.1:8080", // WireGuard, схема не указана
            "http://[fd7a:115c:a1e0::1]:8080" to "http://[fd7a:115c:a1e0::1]:8080",
            "https://hub.tail1234.ts.net" to "https://hub.tail1234.ts.net",
            "http://127.0.0.1:8080" to "http://127.0.0.1:8080",
        )
        accepted.forEach { (text, url) -> assertEquals(url, Endpoint.parse(text).toString()) }
        assertTrue(Endpoint.parse("http://127.0.0.1:8080").isLoopback)
        assertTrue(Endpoint.parse("localhost:8080").isLoopback)
    }

    @Test
    fun `rejects public http and malformed addresses`() {
        val rejected = listOf(
            "", "http://", "ftp://10.0.0.1", "http://8.8.8.8:8080", "http://100.128.0.1", "http://172.32.0.1",
            "http://0x08080808:8080", "http://[2001:db8::1]:8080", "http://user:pass@10.0.0.1",
            "http://10.0.0.1/v1", "http://10.0.0.1?token=x",
        )
        rejected.forEach { text ->
            val endpoint = runCatching { Endpoint.parse(text) }.getOrNull()
            // Необычную запись адреса HttpUrl считает именем: тогда её ловит проверка DNS.
            if (endpoint != null) assertThrows(text, InsecureEndpoint::class.java) {
                endpoint.dns { listOf(InetAddress.getByName("8.8.8.8")) }.lookup(endpoint.url.host)
            }
        }
    }

    @Test
    fun `http name must resolve inside the private network`() {
        val public = Dns { listOf(InetAddress.getByName("10.0.0.1"), InetAddress.getByName("8.8.8.8")) }
        val private = Dns { listOf(InetAddress.getByName("100.64.0.1")) }
        val http = Endpoint.parse("http://hub:8080")
        assertThrows(InsecureEndpoint::class.java) { http.dns(public).lookup("hub") }
        assertEquals(1, http.dns(private).lookup("hub").size)
        assertEquals(2, Endpoint.parse("https://hub.example").dns(public).lookup("hub.example").size)
    }
}
