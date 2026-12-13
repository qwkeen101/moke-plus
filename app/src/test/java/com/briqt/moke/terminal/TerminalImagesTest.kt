package com.briqt.moke.terminal

import com.briqt.moke.terminal.sftp.RemoteEntry
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalImagesTest {
    private val utc = TimeZone.getTimeZone("UTC")
    // 2026-12-13 08:09:10 UTC
    private val now = 1_797_149_350_000L

    @Test fun `file names sort by time and keep a known extension`() {
        assertEquals("moke-20261213-080910-ab12cd.png", TerminalImages.fileName(now, "image/png", "ab12cd", utc))
        assertEquals("moke-20261213-080910-x.jpg", TerminalImages.fileName(now, "image/jpeg", "x", utc))
        assertEquals("moke-20261213-080910-x.webp", TerminalImages.fileName(now, "IMAGE/WEBP; q=1", "x", utc))
        assertEquals("moke-20261213-080910-x.heic", TerminalImages.fileName(now, "image/heif", "x", utc))
        assertEquals("moke-20261213-080910-x.img", TerminalImages.fileName(now, null, "x", utc))
        assertEquals("moke-20261213-080910-x.img", TerminalImages.fileName(now, "application/octet-stream", "x", utc))
    }

    @Test fun `plain paths are inserted as is so CLI tools recognise them`() {
        val a = "/home/me/.cache/moke/images/moke-20261213-080910-ab12cd.png"
        val b = "/home/me/.cache/moke/images/moke-20261213-080911-ef34gh.jpg"
        assertEquals(a, TerminalImages.insertable(listOf(a)))
        assertEquals("$a $b", TerminalImages.insertable(listOf(a, b)))
    }

    @Test fun `paths with shell metacharacters are quoted`() {
        assertEquals("'/home/my user/x.png'", TerminalImages.insertable(listOf("/home/my user/x.png")))
        assertEquals("'/home/o'\\''neil/x.png'", TerminalImages.insertable(listOf("/home/o'neil/x.png")))
        assertEquals("'/srv/\$HOME/x.png'", TerminalImages.insertable(listOf("/srv/\$HOME/x.png")))
    }

    @Test fun `draft gets a separating space only when needed`() {
        assertEquals("/a.png", TerminalImages.appendToDraft("", "/a.png"))
        assertEquals("look /a.png", TerminalImages.appendToDraft("look", "/a.png"))
        assertEquals("look /a.png", TerminalImages.appendToDraft("look ", "/a.png"))
        assertEquals("line\n/a.png", TerminalImages.appendToDraft("line\n", "/a.png"))
        assertEquals("look", TerminalImages.appendToDraft("look", ""))
    }

    @Test fun `cleanup only removes old regular files moke uploaded`() {
        val day = 24 * 60 * 60L
        val nowSec = now / 1000
        fun entry(name: String, ageDays: Long, isDir: Boolean = false, isLink: Boolean = false) =
            RemoteEntry(name, "/d/$name", isDir, isLink, 1L, nowSec - ageDays * day, "")
        val old = entry("moke-20261201-000000-a.png", 8)
        val entries = listOf(
            old,
            entry("moke-20261210-000000-b.png", 3),
            entry("moke-20261206-000000-c.png", 7 - 1),
            entry("screenshot.png", 30),
            entry("moke-old-dir", 30, isDir = true),
            entry("moke-old-link", 30, isLink = true),
            RemoteEntry("moke-unknown-mtime.png", "/d/x", false, false, 1L, 0L, ""),
        )
        assertEquals(listOf(old), TerminalImages.expired(entries, now))
    }
}
