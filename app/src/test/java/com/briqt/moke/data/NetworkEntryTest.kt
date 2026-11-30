package com.briqt.moke.data

import com.briqt.moke.terminal.KnownHosts
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkEntryTest {
    @Test fun `json round trip keeps every field`() {
        val e = NetworkEntry(id = "n1", name = "公司", kind = NetworkKind.PROXY, revision = 3, proxyType = ProxyType.HTTPS,
            proxyHost = "proxy.example", proxyPort = 8443, username = "u", password = "p", extraCaPem = "-----BEGIN CERTIFICATE-----")
        assertEquals(e, NetworkEntry.fromJson(JSONObject(e.toJson().toString())))
        val t = NetworkEntry(id = "t1", name = "家里", kind = NetworkKind.TAILSCALE, controlUrl = "https://hs.example", deviceName = "moke-phone")
        assertEquals(t, NetworkEntry.fromJson(t.toJson()))
    }

    @Test fun `unknown enum values and bad revision fall back safely`() {
        val e = NetworkEntry.fromJson(JSONObject("""{"id":"x","kind":"WIREGUARD","proxyType":"SOCKS6","revision":0}"""))
        assertEquals(NetworkKind.PROXY, e.kind)
        assertEquals(ProxyType.SOCKS5, e.proxyType)
        assertEquals(1, e.revision)
        assertEquals(NetworkEntry.OFFICIAL_CONTROL_URL, e.controlUrl)
    }

    @Test fun `socks5 and the node protocols carry udp`() {
        assertEquals(listOf(ProxyType.SOCKS5, ProxyType.VLESS, ProxyType.HYSTERIA2, ProxyType.TROJAN), ProxyType.entries.filter { it.carriesUdp })
        assertEquals(listOf(ProxyType.VLESS, ProxyType.HYSTERIA2, ProxyType.TROJAN), ProxyType.entries.filter { it.isNode })
    }

    private val vless = NetworkEntry(id = "v1", name = "香港 01", kind = NetworkKind.PROXY, revision = 2, proxyType = ProxyType.VLESS,
        proxyHost = "203.0.113.7", proxyPort = 443, group = "HK", subscriptionId = "s1", subscriptionKey = "香港 01", stale = true,
        node = NodeSettings(uuid = "b831381d-6324-4d53-ad4f-8cda48b30811", flow = "xtls-rprx-vision", tls = true, sni = "www.microsoft.com",
            alpn = listOf("h2", "http/1.1"), fingerprint = "chrome", realityPublicKey = "jNXHt1yRo0vDuchQlIP6Z0ZvjT3KtzVI-T4E7RoLJS0",
            realityShortId = "6ba8", transport = "tcp"))

    @Test fun `node settings and subscription fields survive json`() {
        assertEquals(vless, NetworkEntry.fromJson(JSONObject(vless.toJson().toString())))
        val hy2 = NetworkEntry(id = "h1", name = "hy", proxyType = ProxyType.HYSTERIA2, proxyHost = "hy.example", proxyPort = 443, password = "pw",
            node = NodeSettings(tls = true, obfs = "salamander", obfsPassword = "o", ports = "20000-30000", hopInterval = 15,
                pinSha256 = "ab".repeat(32), upMbps = 50, downMbps = 200, insecure = true))
        assertEquals(hy2, NetworkEntry.fromJson(hy2.toJson()))
    }

    @Test fun `plain proxies keep their compact json`() {
        val o = NetworkEntry(id = "p", proxyType = ProxyType.SOCKS5).toJson()
        for (key in listOf("node", "group", "subscriptionId", "subscriptionKey", "stale")) assertTrue(key, !o.has(key))
    }

    @Test fun `bridge config uses nodenet keys and never sends a vless password`() {
        val o = vless.copy(password = "leftover").nodeConfig("v1.r2")
        assertEquals("v1.r2", o.getString("id"))
        assertEquals("vless", o.getString("type"))
        assertEquals("203.0.113.7", o.getString("host"))
        assertEquals(443, o.getInt("port"))
        assertTrue(!o.has("password"))
        assertEquals("b831381d-6324-4d53-ad4f-8cda48b30811", o.getString("uuid"))
        assertEquals("6ba8", o.getString("realityShortId"))
        assertEquals(2, o.getJSONArray("alpn").length())
        for (key in listOf("name", "group", "subscriptionId", "stale")) assertTrue(key, !o.has(key))
        val trojan = NetworkEntry(proxyType = ProxyType.TROJAN, proxyHost = "t.example", proxyPort = 443, password = "pw",
            node = NodeSettings(tls = true, transport = "grpc", serviceName = "svc")).nodeConfig("t.r1")
        assertEquals("pw", trojan.getString("password"))
        assertEquals("svc", trojan.getString("serviceName"))
        val hy2 = NetworkEntry(proxyType = ProxyType.HYSTERIA2, proxyHost = "h.example", proxyPort = 443, password = "pw",
            node = NodeSettings(tls = true, pinSha256 = "cd".repeat(32))).nodeConfig("h.r1")
        assertEquals("cd".repeat(32), hy2.getString("pinSHA256"))
    }

    @Test fun `parsed nodes read the bridge output and reject other protocols`() {
        val p = parsedNode(JSONObject("""{"name":"T","type":"trojan","host":"t.example","port":443,"password":"pw","tls":true,"sni":"s.example","alpn":["h2"]}"""))!!
        assertEquals(ProxyType.TROJAN, p.proxyType)
        assertEquals("pw", p.password)
        assertEquals(NodeSettings(tls = true, sni = "s.example", alpn = listOf("h2")), p.node)
        assertNull(parsedNode(JSONObject("""{"type":"vmess","host":"v.example","port":443}""")))
        assertNull(parsedNode(JSONObject("""{"type":"socks5","host":"s.example","port":1080}""")))
        assertNull(parsedNode(JSONObject("""{"type":"vless","host":"","port":443}""")))
        assertNull(parsedNode(JSONObject("""{"type":"vless","host":"v.example","port":0}""")))
    }

    @Test fun `node changes bump the proxy revision`() {
        assertTrue(proxyConnectionChanged(vless, vless.copy(node = vless.node.copy(sni = "www.apple.com"))))
        assertTrue(!proxyConnectionChanged(vless, vless.copy(name = "renamed", group = "Other", stale = false)))
    }

    @Test fun `encode never falls back to plaintext and decode keeps unreadable apart`() {
        val list = listOf(NetworkEntry(id = "n1", password = "secret"))
        assertNull(encodeNetworks(list) { throw IllegalStateException("keystore gone") })
        val enc = encodeNetworks(list) { "ENC:" + it.reversed() }!!
        assertTrue(!enc.contains("secret"))
        val back = decodeHosts(enc) { it.removePrefix("ENC:").reversed() }
        assertEquals(list, parseNetworks(back.json))
        assertTrue(decodeHosts(enc) { throw IllegalStateException() }.unreadable)
    }

    @Test fun `host network id survives json and old records default to direct`() {
        val h = Host(id = "a", networkId = "n1")
        assertEquals("n1", Host.fromJson(h.toJson()).networkId)
        assertEquals("", Host.fromJson(JSONObject("""{"id":"old"}""")).networkId)
    }

    @Test fun `fingerprints are namespaced per network but direct keys stay unchanged`() {
        assertEquals("example.com:22", KnownHosts.idOf("example.com", 22))
        assertEquals("example.com:22", KnownHosts.idOf("example.com", 22, null))
        assertEquals("example.com:22", KnownHosts.idOf("example.com", 22, ""))
        assertEquals("n1/example.com:22", KnownHosts.idOf("example.com", 22, "n1"))
    }
}
