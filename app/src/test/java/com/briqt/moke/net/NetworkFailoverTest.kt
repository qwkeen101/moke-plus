package com.briqt.moke.net

import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.ProxyType
import com.briqt.moke.data.summary
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkFailoverTest {
    private val primaryEntry = NetworkEntry(id = "p", name = "SG 04", kind = NetworkKind.PROXY, proxyType = ProxyType.VLESS,
        proxyHost = "sg.example", proxyPort = 443)
    private val backupEntry = NetworkEntry(id = "b", name = "hy2-sg-v6", kind = NetworkKind.PROXY, proxyType = ProxyType.HYSTERIA2,
        proxyHost = "hy.example", proxyPort = 443)
    private val tailnetEntry = NetworkEntry(id = "t", name = "tailnet", kind = NetworkKind.TAILSCALE)
    private val primary = primaryEntry.summary()
    private val backup = backupEntry.summary()
    private val tailnet = tailnetEntry.summary()
    private val host = Host(id = "h", host = "server", username = "root", networkId = "p", backupNetworkId = "b").summary()

    @After fun reset() {
        NetworkFailover.clear()
        NetworkFailover.entries = emptyList()
    }

    @Test fun `backup applies only to the configured primary proxy`() {
        val all = listOf(primaryEntry, backupEntry, tailnetEntry)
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
        NetworkFailover.entries = listOf(primaryEntry, backupEntry)
        assertEquals(listOf(primary, backup), NetworkFailover.candidates(host, primary))
        NetworkFailover.record(primaryEntry, NodeLatency.Timeout)
        NetworkFailover.record(backupEntry, NodeLatency.Ok(120))
        assertEquals("without auto selection the order stays", listOf(primary, backup), NetworkFailover.candidates(host, primary))
        val auto = host.copy(preferFasterNetwork = true)
        assertEquals(listOf(backup, primary), NetworkFailover.candidates(auto, primary))
        assertEquals("a pinned backup has no fallback", listOf(backup), NetworkFailover.candidates(auto, backup))
    }

    @Test fun `auto selection measures nodes that have no fresh result`() {
        NetworkFailover.entries = listOf(primaryEntry, backupEntry)
        val measured = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val order = NetworkFailover.candidates(host.copy(preferFasterNetwork = true), primary) { e ->
            measured += e.id
            if (e.id == "p") NodeLatency.Ok(900) else NodeLatency.Ok(150)
        }
        assertEquals(listOf(backup, primary), order)
        assertEquals(setOf("p", "b"), measured.toSet())
    }

    @Test fun `results of an older revision do not count`() {
        val newer = primaryEntry.copy(revision = 2)
        NetworkFailover.entries = listOf(newer, backupEntry)
        NetworkFailover.record(primaryEntry, NodeLatency.Timeout)
        NetworkFailover.record(backupEntry, NodeLatency.Ok(100))
        assertNull(NetworkFailover.recent(newer.summary()))
        assertEquals(listOf(newer.summary(), backup),
            NetworkFailover.candidates(host.copy(preferFasterNetwork = true), newer.summary()))
    }

    @Test fun `no network means direct only`() {
        assertEquals(listOf<NetworkSummary?>(null), NetworkFailover.candidates(host, null))
    }

    @Test fun `only network-layer failures switch networks`() {
        assertTrue(NetworkException("PROXY_UNREACHABLE", primary, "x").worthFailover())
        assertTrue(NetworkException("TIMEOUT", primary, "x").worthFailover())
        assertTrue(IOException("ssh", NetworkException("PROXY_TLS", primary, "x")).worthFailover())
        assertFalse(NetworkException("TARGET_REFUSED", primary, "x").worthFailover())
        assertFalse(IOException("auth failed").worthFailover())
    }

    @Test fun `a stalled stream through a network also switches, but not without one`() {
        assertTrue(SocketTimeoutException("read").worthFailover(viaNetwork = true))
        assertTrue(SocketException("reset").worthFailover(viaNetwork = true))
        assertFalse("the target refused: the network worked", ConnectException("refused").worthFailover(viaNetwork = true))
        assertFalse("a direct connection has nothing to switch to", SocketTimeoutException("read").worthFailover())
    }
}
