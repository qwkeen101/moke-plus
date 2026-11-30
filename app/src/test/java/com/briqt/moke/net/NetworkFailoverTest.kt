package com.briqt.moke.net

import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.ProxyType
import java.io.IOException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkFailoverTest {
    private val primary = NetworkEntry(id = "p", name = "SG 04", kind = NetworkKind.PROXY, proxyType = ProxyType.VLESS,
        proxyHost = "sg.example", proxyPort = 443)
    private val backup = NetworkEntry(id = "b", name = "hy2-sg-v6", kind = NetworkKind.PROXY, proxyType = ProxyType.HYSTERIA2,
        proxyHost = "hy.example", proxyPort = 443)
    private val tailnet = NetworkEntry(id = "t", name = "tailnet", kind = NetworkKind.TAILSCALE)
    private val host = Host(id = "h", host = "server", username = "root", networkId = "p", backupNetworkId = "b")

    @After fun reset() {
        NetworkFailover.clear()
        NetworkFailover.entries = emptyList()
    }

    @Test fun `backup applies only to the configured primary proxy`() {
        val all = listOf(primary, backup, tailnet)
        assertEquals(backup, backupFor(host, primary, all))
        assertNull("a pinned backup has no backup of its own", backupFor(host, backup, all))
        assertNull(backupFor(host.copy(backupNetworkId = ""), primary, all))
        assertNull(backupFor(host.copy(backupNetworkId = "p"), primary, all))
        assertNull("a deleted backup is ignored", backupFor(host.copy(backupNetworkId = "gone"), primary, all))
        assertNull("a tailnet cannot be a backup", backupFor(host.copy(backupNetworkId = "t"), primary, all))
        assertNull("a tailnet primary has no backup", backupFor(host.copy(networkId = "t"), tailnet, all))
    }

    @Test fun `the backup is clearly faster only with a real gain`() {
        assertTrue(backupClearlyFaster(NodeLatency.Timeout, NodeLatency.Ok(300)))
        assertTrue(backupClearlyFaster(NodeLatency.Failed("PROXY_UNREACHABLE"), NodeLatency.Ok(300)))
        assertTrue(backupClearlyFaster(NodeLatency.Ok(500), NodeLatency.Ok(200)))
        assertFalse("less than 100 ms", backupClearlyFaster(NodeLatency.Ok(250), NodeLatency.Ok(200)))
        assertFalse("only 15 % faster", backupClearlyFaster(NodeLatency.Ok(1000), NodeLatency.Ok(850)))
        assertFalse("untested primary keeps the order", backupClearlyFaster(null, NodeLatency.Ok(100)))
        assertFalse(backupClearlyFaster(NodeLatency.Ok(500), NodeLatency.Timeout))
        assertFalse(backupClearlyFaster(NodeLatency.Timeout, null))
    }

    @Test fun `candidates keep the configured order unless auto selection finds a faster backup`() {
        NetworkFailover.entries = listOf(primary, backup)
        assertEquals(listOf(primary, backup), NetworkFailover.candidates(host, primary))
        NetworkFailover.record(primary, NodeLatency.Timeout)
        NetworkFailover.record(backup, NodeLatency.Ok(120))
        assertEquals("without auto selection the order stays", listOf(primary, backup), NetworkFailover.candidates(host, primary))
        val auto = host.copy(preferFasterNetwork = true)
        assertEquals(listOf(backup, primary), NetworkFailover.candidates(auto, primary))
        assertEquals("a pinned backup has no fallback", listOf(backup), NetworkFailover.candidates(auto, backup))
    }

    @Test fun `auto selection measures nodes that have no fresh result`() {
        NetworkFailover.entries = listOf(primary, backup)
        val measured = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val order = NetworkFailover.candidates(host.copy(preferFasterNetwork = true), primary) { e ->
            measured += e.id
            if (e.id == "p") NodeLatency.Ok(900) else NodeLatency.Ok(150)
        }
        assertEquals(listOf(backup, primary), order)
        assertEquals(setOf("p", "b"), measured.toSet())
    }

    @Test fun `results of an older revision do not count`() {
        NetworkFailover.entries = listOf(primary.copy(revision = 2), backup)
        NetworkFailover.record(primary, NodeLatency.Timeout)
        NetworkFailover.record(backup, NodeLatency.Ok(100))
        assertNull(NetworkFailover.recent(primary.copy(revision = 2)))
        assertEquals(listOf(primary.copy(revision = 2), backup),
            NetworkFailover.candidates(host.copy(preferFasterNetwork = true), primary.copy(revision = 2)))
    }

    @Test fun `no network means direct only`() {
        assertEquals(listOf<NetworkEntry?>(null), NetworkFailover.candidates(host, null))
    }

    @Test fun `only network-layer failures switch networks`() {
        assertTrue(NetworkException("PROXY_UNREACHABLE", primary, "x").worthFailover())
        assertTrue(NetworkException("TIMEOUT", primary, "x").worthFailover())
        assertTrue(IOException("ssh", NetworkException("PROXY_TLS", primary, "x")).worthFailover())
        assertFalse(NetworkException("TARGET_REFUSED", primary, "x").worthFailover())
        assertFalse(IOException("auth failed").worthFailover())
    }
}
