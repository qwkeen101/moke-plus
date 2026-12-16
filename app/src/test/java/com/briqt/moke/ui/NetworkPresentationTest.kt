package com.briqt.moke.ui

import com.briqt.moke.R
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.summary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkPresentationTest {
    private val saved = NetworkEntry(id = "tailnet", name = "Home", kind = NetworkKind.TAILSCALE, deviceName = "moke")

    @Test fun `hostnames and IPv4 keep their usual host port form`() {
        assertEquals("proxy.example:1080", proxyAddressLabel("proxy.example", 1080))
        assertEquals("192.0.2.1:443", proxyAddressLabel("192.0.2.1", 443))
    }

    @Test fun `bare IPv6 is bracketed for display`() {
        assertEquals("[::1]:1080", proxyAddressLabel("::1", 1080))
        assertEquals("[2001:db8::42]:443", proxyAddressLabel("2001:db8::42", 443))
        assertEquals("[::ffff:192.0.2.1]:8080", proxyAddressLabel("::ffff:192.0.2.1", 8080))
        assertEquals("[fe80::1%wlan0]:1080", proxyAddressLabel("fe80::1%wlan0", 1080))
    }

    @Test fun `already bracketed IPv6 never gains a second pair`() {
        assertEquals("[::1]:1080", proxyAddressLabel("[::1]", 1080))
        assertEquals("[2001:db8::42]:443", proxyAddressLabel("[2001:db8::42]", 443))
        assertEquals("[fe80::1%wlan0]:1080", proxyAddressLabel("[fe80::1%wlan0]", 1080))
    }

    @Test fun `proxies are grouped by category with uncategorized last`() {
        val a = NetworkEntry(id = "a", name = "a", kind = NetworkKind.PROXY, group = "Work").summary()
        val b = NetworkEntry(id = "b", name = "b", kind = NetworkKind.PROXY).summary()
        val c = NetworkEntry(id = "c", name = "c", kind = NetworkKind.PROXY, group = "airport").summary()
        val d = NetworkEntry(id = "d", name = "d", kind = NetworkKind.PROXY, group = " Work ").summary()
        assertEquals(listOf("airport" to listOf(c), "Work" to listOf(a, d), "" to listOf(b)), proxyGroups(listOf(a, b, c, d)))
        assertEquals(listOf(null to listOf(b)), proxyGroups(listOf(b)))
        assertEquals(emptyList<Pair<String?, List<NetworkSummary>>>(), proxyGroups(emptyList()))
        assertEquals(listOf("airport", "Work"), proxyGroupNames(listOf(a, b, c, d)))
    }

    @Test fun `latency sorting puts fast nodes first and failures last`() {
        val results = mapOf(
            "slow" to com.briqt.moke.net.NodeLatency.Ok(900),
            "fast" to com.briqt.moke.net.NodeLatency.Ok(40),
            "timeout" to com.briqt.moke.net.NodeLatency.Timeout,
            "down" to com.briqt.moke.net.NodeLatency.Failed("PROXY_UNREACHABLE"),
        )
        val order = sortedByLatency(listOf("untested", "down", "timeout", "slow", "fast")) { results[it] }
        assertEquals(listOf("fast", "slow", "timeout", "down", "untested"), order)
    }

    @Test fun `a new tailnet must be saved before either login method`() {
        assertTrue(tailnetLoginRequiresSave(null, saved))
    }

    @Test fun `unchanged saved configuration only needs login`() {
        assertFalse(tailnetLoginRequiresSave(saved, saved.copy()))
    }

    @Test fun `each persisted tailnet field changes the login save wording`() {
        assertTrue(tailnetLoginRequiresSave(saved, saved.copy(name = "Work")))
        assertTrue(tailnetLoginRequiresSave(saved, saved.copy(controlUrl = "https://control.example")))
        assertTrue(tailnetLoginRequiresSave(saved, saved.copy(deviceName = "moke-new")))
    }

    @Test fun `irrelevant proxy fields and revisions do not change tailnet login wording`() {
        assertFalse(tailnetLoginRequiresSave(saved, saved.copy(revision = 2, proxyHost = "proxy.example", password = "unused")))
        // Auth keys and login-method choices are deliberately absent from NetworkEntry and this comparison.
    }

    @Test fun `running without business leases means connected not in use`() {
        assertEquals(R.string.net_state_connected, tailnetPhaseLabelRes(TailnetPhase.ACTIVE, 0))
        assertEquals(R.string.net_state_active, tailnetPhaseLabelRes(TailnetPhase.ACTIVE, 1))
        assertEquals(R.string.net_state_active, tailnetPhaseLabelRes(TailnetPhase.ACTIVE, 3))
    }

    @Test fun `a lease count cannot replace another phase with active wording`() {
        val expected = mapOf(
            TailnetPhase.CHECKING to R.string.net_state_checking,
            TailnetPhase.NOT_LOGGED_IN to R.string.net_state_not_logged_in,
            TailnetPhase.CONNECTING to R.string.net_state_connecting,
            TailnetPhase.WAITING_BROWSER to R.string.net_state_waiting_browser,
            TailnetPhase.WAITING_APPROVAL to R.string.net_state_waiting_approval,
            TailnetPhase.EXPIRED to R.string.net_state_expired,
            TailnetPhase.LOGGED_IN to R.string.net_state_logged_in,
        )
        for ((phase, label) in expected) {
            assertEquals(label, tailnetPhaseLabelRes(phase, 0))
            assertEquals(label, tailnetPhaseLabelRes(phase, 2))
        }
    }

    @Test fun `traffic sizes use 1024 steps and short decimals`() {
        assertEquals("512 B", formatBytes(512))
        assertEquals("1 KB", formatBytes(1024))
        assertEquals("1.5 MB", formatBytes(1536L * 1024))
        assertEquals("3.5 GB", formatBytes(3584L * 1024 * 1024))
        assertEquals("120 GB", formatBytes(120L * 1024 * 1024 * 1024))
    }
}
