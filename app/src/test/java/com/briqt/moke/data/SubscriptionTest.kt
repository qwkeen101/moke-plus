package com.briqt.moke.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionTest {
    private val sub = Subscription(id = "s1", name = "Airport", url = "https://sub.example/token", defaultGroup = "Airport")

    private fun node(name: String, host: String, port: Int = 443, type: ProxyType = ProxyType.TROJAN, password: String = "pw") =
        NetworkEntry(name = name, kind = NetworkKind.PROXY, proxyType = type, proxyHost = host, proxyPort = port, password = password,
            node = NodeSettings(tls = true))

    private fun saved(id: String, key: String, entry: NetworkEntry, revision: Int = 1) =
        entry.copy(id = id, revision = revision, subscriptionId = sub.id, subscriptionKey = key)

    @Test fun `keys are names with occurrence numbers, or the endpoint when unnamed`() {
        val keys = keyedNodes(listOf(node("HK", "a.example"), node("HK", "b.example"), node("", "c.example", 8443), node("JP", "d.example"))).map { it.key }
        assertEquals(listOf("HK", "HK#2", "trojan|c.example|8443", "JP"), keys)
    }

    @Test fun `only checked nodes are added, in the default category with unique names`() {
        val local = NetworkEntry(id = "x", name = "HK", kind = NetworkKind.PROXY)
        val nodes = keyedNodes(listOf(node("HK", "a.example"), node("JP", "b.example"), node("US", "c.example")))
        val merge = mergeSubscription(listOf(local), sub, nodes, addKeys = setOf("HK", "US"))
        assertEquals(2, merge.added)
        val added = merge.items.filter { it.subscriptionId == sub.id }
        assertEquals(listOf("HK (2)", "US"), added.map { it.name })
        assertEquals(listOf("HK", "US"), added.map { it.subscriptionKey })
        assertTrue(added.all { it.group == "Airport" && it.revision == 1 && !it.stale && it.id != "x" })
        assertFalse(merge.items.any { it.proxyHost == "b.example" })
    }

    @Test fun `update refreshes saved nodes, marks missing ones and never adds`() {
        val kept = saved("1", "HK", node("HK", "old.example"), revision = 4).copy(name = "My HK", group = "Mine")
        val gone = saved("2", "SG", node("SG", "sg.example"))
        val unchanged = saved("3", "JP", node("JP", "jp.example"))
        val standalone = NetworkEntry(id = "4", name = "office", kind = NetworkKind.PROXY, proxyHost = "proxy.example")
        val nodes = keyedNodes(listOf(node("HK", "new.example"), node("JP", "jp.example"), node("US", "us.example")))
        val merge = mergeSubscription(listOf(kept, gone, unchanged, standalone), sub, nodes)
        assertEquals(0, merge.added)
        assertEquals(1, merge.updated)
        assertEquals(1, merge.stale)
        val byId = merge.items.associateBy { it.id }
        assertEquals(4, merge.items.size)
        assertEquals("new.example", byId.getValue("1").proxyHost)
        assertEquals(5, byId.getValue("1").revision)
        assertEquals("My HK", byId.getValue("1").name)
        assertEquals("Mine", byId.getValue("1").group)
        assertTrue(byId.getValue("2").stale)
        assertEquals("sg.example", byId.getValue("2").proxyHost)
        assertEquals(1, byId.getValue("3").revision)
        assertEquals(standalone, byId.getValue("4"))
    }

    @Test fun `a stale node that comes back is unmarked`() {
        val back = saved("1", "HK", node("HK", "a.example")).copy(stale = true)
        val merge = mergeSubscription(listOf(back), sub, keyedNodes(listOf(node("HK", "a.example"))))
        assertFalse(merge.items.single().stale)
        assertEquals(0, merge.stale)
    }

    @Test fun `a renamed node is matched by its endpoint without stealing another entry's node`() {
        val renamed = saved("1", "HK old name", node("HK old name", "a.example"))
        val exact = saved("2", "HK", node("HK", "a.example", password = "other"))
        val nodes = keyedNodes(listOf(node("HK", "a.example", password = "other"), node("HK new name", "a.example")))
        val merge = mergeSubscription(listOf(renamed, exact), sub, nodes)
        val byId = merge.items.associateBy { it.id }
        assertEquals("HK new name", byId.getValue("1").subscriptionKey)
        assertEquals("HK", byId.getValue("2").subscriptionKey)
        assertEquals(0, merge.stale)
        assertEquals(setOf("HK", "HK new name"), savedSubscriptionKeys(listOf(renamed, exact).map { it.summary() }, sub.id, nodes))
    }

    @Test fun `deleting a subscription keeps its nodes as standalone proxies`() {
        val owned = saved("1", "HK", node("HK", "a.example")).copy(stale = true)
        val other = owned.copy(id = "2", subscriptionId = "s2")
        val result = detachSubscription(listOf(owned, other), sub.id)
        assertEquals(owned.copy(subscriptionId = "", subscriptionKey = "", stale = false), result[0])
        assertEquals(other, result[1])
    }

    @Test fun `subscription names are unique and urls required`() {
        val existing = listOf(sub)
        val dup = prepareSubscriptionEdit(existing, Subscription(id = "s2", name = " airport ", url = "https://x.example"), editing = false)
        assertEquals(StoreResult.Failed(StoreFailure.DUPLICATE_NAME), dup)
        val noUrl = prepareSubscriptionEdit(existing, Subscription(id = "s2", name = "Other", url = " "), editing = false)
        assertEquals(StoreResult.Failed(StoreFailure.INVALID), noUrl)
        val ok = prepareSubscriptionEdit(existing, sub.copy(name = " Airport 2 ", defaultGroup = " G "), editing = true)
        val edited = (ok as StoreResult.Saved<ListEdit<Subscription>>).value.saved
        assertEquals("Airport 2", edited.name)
        assertEquals("G", edited.defaultGroup)
    }

    @Test fun `subscriptions survive json and bridge results count unreadable nodes as skipped`() {
        val s = sub.copy(updatedAt = 1234L)
        assertEquals(listOf(s), parseSubscriptions(org.json.JSONArray().put(s.toJson()).toString()))
        val (nodes, skipped) = subscriptionNodes("""{"nodes":[{"name":"A","type":"vless","host":"a.example","port":443,"uuid":"u"},{"type":"vless","host":"","port":1}],"skipped":2}""")
        assertEquals(listOf("A"), nodes.map { it.key })
        assertEquals(3, skipped)
    }

    @Test fun `unique names never collide case-insensitively`() {
        val taken = mutableSetOf("hk", "hk (2)")
        assertEquals("HK (3)", uniqueNetworkName("HK", taken))
        assertEquals("node", uniqueNetworkName(" ", taken))
        assertTrue("hk (3)" in taken)
    }

    @Test fun `subscription-userinfo is parsed into traffic and expiry`() {
        val u = SubscriptionUsage.parse("upload=1073741824; download=2147483648; total=10737418240; expire=1796515200")!!
        assertEquals(3221225472L, u.used)
        assertEquals(7516192768L, u.remaining)
        assertEquals(1796515200_000L, u.expireAt)
        assertFalse(u.expired(1_700_000_000_000L))
        assertTrue(u.expired(1_800_000_000_000L))
    }

    @Test fun `subscription-userinfo tolerates decimals, missing fields and noise`() {
        assertEquals(SubscriptionUsage(upload = 12, total = 100), SubscriptionUsage.parse("upload=12.7, total=100, foo=bar, expire=0"))
        assertEquals(1796515200_000L, SubscriptionUsage.parse("expire=1796515200000")!!.expireAt)
        assertNull(SubscriptionUsage.parse("foo=bar"))
        assertNull(SubscriptionUsage.parse(""))
        assertNull(SubscriptionUsage.parse(null))
        assertNull(SubscriptionUsage(total = 0).remaining)
        assertEquals(0L, SubscriptionUsage(upload = 80, download = 40, total = 100).remaining)
    }

    @Test fun `usage survives the subscription JSON round trip`() {
        val withUsage = sub.copy(usage = SubscriptionUsage(1, 2, 3, 4_000))
        assertEquals(withUsage, Subscription.fromJson(withUsage.toJson()))
        assertNull(Subscription.fromJson(sub.toJson()).usage)
    }

    @Test fun `auto-update interval survives JSON, defaults to off and is clamped`() {
        val on = sub.copy(autoUpdateHours = 6)
        assertEquals(on, Subscription.fromJson(on.toJson()))
        assertEquals(0, Subscription.fromJson(sub.toJson().apply { remove("autoUpdateHours") }).autoUpdateHours)
        assertEquals(Subscription.MAX_AUTO_UPDATE_HOURS, Subscription.fromJson(sub.toJson().put("autoUpdateHours", 99_999)).autoUpdateHours)
        assertEquals(0, Subscription.fromJson(sub.toJson().put("autoUpdateHours", -3)).autoUpdateHours)
    }

    @Test fun `auto-update is due only when on and the interval has passed`() {
        val hour = 3_600_000L
        val now = 1_800_000_000_000L
        val daily = sub.copy(autoUpdateHours = 24, updatedAt = now - 23 * hour)
        assertFalse(daily.autoUpdateDue(now))
        assertTrue(daily.copy(updatedAt = now - 24 * hour).autoUpdateDue(now))
        assertTrue(daily.copy(updatedAt = 0L).autoUpdateDue(now))
        assertFalse(daily.copy(updatedAt = 0L, autoUpdateHours = 0).autoUpdateDue(now))
        assertFalse(daily.copy(updatedAt = 0L, url = " ").autoUpdateDue(now))
        // 手机时钟被调回过去：上次获取时间在未来，也算到点。
        assertTrue(daily.copy(updatedAt = now + hour).autoUpdateDue(now))
    }

    @Test fun `a failed auto-update waits before retrying`() {
        val now = 1_800_000_000_000L
        val due = sub.copy(autoUpdateHours = 1, updatedAt = 0L)
        val retry = Subscription.AUTO_UPDATE_RETRY_MS
        assertFalse(due.autoUpdateDue(now, lastAttemptAt = now - retry + 1))
        assertTrue(due.autoUpdateDue(now, lastAttemptAt = now - retry))
        assertTrue(due.autoUpdateDue(now, lastAttemptAt = 0L))
        // 尝试时间在未来（时钟被调回）不挡住更新。
        assertTrue(due.autoUpdateDue(now, lastAttemptAt = now + 60_000L))
    }

    @Test fun `auto-update hours typed in the editor`() {
        assertEquals(0, parseAutoUpdateHours(""))
        assertEquals(0, parseAutoUpdateHours("  "))
        assertEquals(0, parseAutoUpdateHours("0"))
        assertEquals(6, parseAutoUpdateHours(" 6 "))
        assertEquals(24, parseAutoUpdateHours("024"))
        assertEquals(Subscription.MAX_AUTO_UPDATE_HOURS, parseAutoUpdateHours(Subscription.MAX_AUTO_UPDATE_HOURS.toString()))
        assertNull(parseAutoUpdateHours((Subscription.MAX_AUTO_UPDATE_HOURS + 1).toString()))
        assertNull(parseAutoUpdateHours("1.5"))
        assertNull(parseAutoUpdateHours("-1"))
        assertNull(parseAutoUpdateHours("abc"))
        assertNull(parseAutoUpdateHours("99999999999"))
    }

    @Test fun `saving clamps the auto-update interval`() {
        val saved = prepareSubscriptionEdit(emptyList(), sub.copy(autoUpdateHours = 10_000), editing = false)
        assertEquals(Subscription.MAX_AUTO_UPDATE_HOURS, (saved as StoreResult.Saved<ListEdit<Subscription>>).value.saved.autoUpdateHours)
    }
}
