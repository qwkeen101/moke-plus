package com.briqt.moke.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class HostBackupNetworkTest {
    @Test fun `backup network and auto selection survive JSON`() {
        val h = Host(id = "h", host = "a.example", username = "u", networkId = "p", backupNetworkId = "b", preferFasterNetwork = true)
        assertEquals(h, Host.fromJson(h.toJson()))
    }

    @Test fun `older records have no backup`() {
        val json = Host(id = "h", host = "a.example", username = "u").toJson().apply {
            remove("backupNetworkId")
            remove("preferFasterNetwork")
        }
        val h = Host.fromJson(json)
        assertEquals("", h.backupNetworkId)
        assertFalse(h.preferFasterNetwork)
    }
}
