package com.briqt.moke.net

import com.briqt.moke.data.SubscriptionUsage
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class SubscriptionFetcherTest {
    private fun withServer(
        handler: (userAgent: String?) -> Pair<Int, String>,
        block: (url: String, seenUserAgents: List<String?>) -> Unit,
    ) {
        val seen = CopyOnWriteArrayList<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/sub") { exchange ->
            val ua = exchange.requestHeaders.getFirst("User-Agent")
            seen += ua
            val (code, body) = handler(ua)
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}/sub", seen)
        } finally {
            server.stop(0)
        }
    }

    @Test fun `retries fallback user-agents on HTTP 403 until one succeeds`() {
        withServer({ ua ->
            if (ua?.startsWith("v2rayNG/") == true) 200 to "vless://ok" else 403 to "forbidden"
        }) { url, seen ->
            assertEquals("vless://ok", SubscriptionFetcher.fetch(url))
            assertEquals(SubscriptionFetcher.USER_AGENTS.take(3), seen)
        }
    }

    @Test fun `uses only the first user-agent when accepted`() {
        withServer({ _ -> 200 to "proxies: []" }) { url, seen ->
            assertEquals("proxies: []", SubscriptionFetcher.fetch(url))
            assertEquals(listOf(SubscriptionFetcher.USER_AGENTS.first()), seen)
        }
    }

    @Test fun `does not retry non-403 HTTP errors`() {
        withServer({ _ -> 404 to "not found" }) { url, seen ->
            try {
                SubscriptionFetcher.fetch(url)
                fail("expected HTTP 404")
            } catch (e: SubscriptionException) {
                assertEquals(SubscriptionFailure.HTTP, e.reason)
                assertEquals(404, e.httpCode)
            }
            assertEquals(1, seen.size)
        }
    }

    @Test fun `throws HTTP 403 when all user-agents are rejected`() {
        withServer({ _ -> 403 to "forbidden" }) { url, seen ->
            try {
                SubscriptionFetcher.fetch(url)
                fail("expected HTTP 403")
            } catch (e: SubscriptionException) {
                assertEquals(SubscriptionFailure.HTTP, e.reason)
                assertEquals(403, e.httpCode)
            }
            assertEquals(SubscriptionFetcher.USER_AGENTS, seen)
        }
    }

    @Test fun `reads traffic and expiry from subscription-userinfo`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/sub") { exchange ->
            exchange.responseHeaders.add("Subscription-Userinfo", "upload=1; download=2; total=10; expire=1796515200")
            val bytes = "vless://ok".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val fetched = SubscriptionFetcher.fetchWithUsage("http://127.0.0.1:${server.address.port}/sub")
            assertEquals("vless://ok", fetched.text)
            assertEquals(SubscriptionUsage(1, 2, 10, 1796515200_000L), fetched.usage)
        } finally {
            server.stop(0)
        }
    }
}
