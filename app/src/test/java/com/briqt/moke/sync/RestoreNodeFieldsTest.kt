package com.briqt.moke.sync

import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.NodeSettings
import com.briqt.moke.data.ProxyType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** moke plus fields (nodes, subscription links, backup networks) must survive the Rust restore core. */
class RestoreNodeFieldsTest {
    private val node = NetworkEntry(id = "n1", name = "HK", kind = NetworkKind.PROXY, revision = 3, proxyType = ProxyType.VLESS,
        proxyHost = "v.example", proxyPort = 443, group = "Airport", subscriptionId = "s1", subscriptionKey = "HK", stale = true,
        node = NodeSettings(uuid = "b831381d-6324-4d53-ad4f-8cda48b30811", flow = "xtls-rprx-vision", tls = true, sni = "v.example",
            alpn = listOf("h2", "http/1.1"), fingerprint = "chrome", realityPublicKey = "pk", realityShortId = "ab",
            transport = "ws", path = "/ws", transportHost = "cdn.example", serviceName = "svc"))
    private val backup = NetworkEntry(id = "n2", name = "SG", kind = NetworkKind.PROXY, proxyType = ProxyType.HYSTERIA2,
        proxyHost = "hy.example", proxyPort = 8443, password = "pw",
        node = NodeSettings(insecure = true, obfs = "salamander", obfsPassword = "o", ports = "20000-30000", hopInterval = 30,
            pinSha256 = "ab".repeat(32), upMbps = 50, downMbps = 200))
    private val trojan = NetworkEntry(id = "n3", name = "JP", kind = NetworkKind.PROXY, proxyType = ProxyType.TROJAN,
        proxyHost = "t.example", proxyPort = 443, password = "pw", node = NodeSettings(tls = true))
    private val host = Host(id = "h", host = "server.example", username = "root", networkId = "n1", backupNetworkId = "n2",
        preferFasterNetwork = true)

    @Test fun `every node, subscription and backup field crosses into Rust and back`() {
        for (e in listOf(node, backup, trojan, NetworkEntry(id = "p", name = "plain"))) assertEquals(e, e.toCore().toApp())
        assertEquals(host, host.toCore().toApp())
        assertEquals("", nodeToCore(NodeSettings()))
        assertEquals(NodeSettings(), nodeFromCore("not json"))
    }

    @Test fun `restoring nodes keeps their settings, the local subscription link and the backup network`() {
        val local = LocalState(hosts = emptyList(), networks = listOf(node), knownHosts = emptyMap(), hostGroupOrder = emptyList(),
            hostCollapsedGroups = emptyList())
        // A backup made on another device: other ids, no subscription link, and the primary's path edited.
        val fileNode = node.copy(id = "f1", revision = 1, subscriptionId = "", subscriptionKey = "", stale = false,
            node = node.node.copy(path = "/new"))
        val bundle = SyncBundle(BundleMeta("0.2.12", "android", "a", ""), listOf(host.copy(networkId = "f1", backupNetworkId = "f2")),
            emptyList(), emptyList(), listOf(fileNode, backup.copy(id = "f2")), emptyMap(), emptyMap(), null)
        val plan = RestorePlanner.plan(bundle, local, RestoreCategory.entries.toSet(), RestoreMode.MERGE, "moke-this")

        val networks = plan.networks!!.result.associateBy { it.id }
        val restored = networks.getValue("n1")
        assertEquals(3, restored.revision)
        assertEquals("/new", restored.node.path)
        assertEquals(node.node.uuid, restored.node.uuid)
        assertEquals(Triple("s1", "HK", true), Triple(restored.subscriptionId, restored.subscriptionKey, restored.stale))
        assertEquals(backup.node, networks.getValue("f2").node)

        val h = plan.hosts!!.result.single()
        assertEquals("n1", h.networkId)
        assertEquals("f2", h.backupNetworkId)
        assertTrue(h.preferFasterNetwork)
        assertEquals(0, plan.danglingNetworkRefs)
    }

    @Test fun `writing back a changed node starts a new revision and keeps the subscription link`() {
        val planned = node.copy(subscriptionId = "", subscriptionKey = "", stale = false, node = node.node.copy(path = "/new"))
        val written = SyncController.reconcileNetworks(listOf(node), listOf(planned), emptySet()).single()
        assertEquals(4, written.revision)
        assertEquals("/new", written.node.path)
        assertEquals(Triple("s1", "HK", true), Triple(written.subscriptionId, written.subscriptionKey, written.stale))
    }

    @Test fun `a backup network that exists only in the file makes networks required`() {
        val local = LocalState(hosts = emptyList(), networks = listOf(node), knownHosts = emptyMap(), hostGroupOrder = emptyList(),
            hostCollapsedGroups = emptyList())
        val bundle = SyncBundle(BundleMeta("0.2.12", "android", "a", ""), listOf(host.copy(backupNetworkId = "f2")),
            emptyList(), emptyList(), listOf(node, backup.copy(id = "f2")), emptyMap(), emptyMap(), null)
        assertTrue(RestorePlanner.networksRequiredByHosts(bundle, local))
    }
}
