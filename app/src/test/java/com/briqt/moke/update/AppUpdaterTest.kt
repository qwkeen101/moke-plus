package com.briqt.moke.update

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun `parseOne selects preferred https apk asset and ignores non-apk or http assets`() {
        val json = JSONObject(
            """
            {
              "tag_name": "v0.2.6",
              "html_url": "https://github.com/qwkeen101/moke-plus/releases/tag/v0.2.6",
              "prerelease": false,
              "draft": false,
              "assets": [
                {"name": "checksums.txt", "browser_download_url": "https://example.com/checksums.txt", "size": 120},
                {"name": "moke-plus-insecure.apk", "browser_download_url": "http://example.com/insecure.apk", "size": 1000},
                {"name": "other.apk", "browser_download_url": "https://example.com/other.apk", "size": 2000},
                {"name": "moke-plus-v0.2.6.apk", "browser_download_url": "https://example.com/moke-plus-v0.2.6.apk", "size": 33554432}
              ]
            }
            """.trimIndent(),
        )
        val entry = UpdateChecker.parseOne(json)
        assertEquals("v0.2.6", entry.tag)
        assertEquals("moke-plus-v0.2.6.apk", entry.apkName)
        assertEquals("https://example.com/moke-plus-v0.2.6.apk", entry.apkUrl)
        assertEquals(33554432L, entry.apkSize)
    }

    @Test
    fun `pickLatest via Rust semver preserves apk download metadata`() {
        val older = ReleaseEntry(
            tag = "v0.2.10",
            url = "https://github.com/qwkeen101/moke-plus/releases/tag/v0.2.10",
            prerelease = false,
            draft = false,
            apkUrl = "https://example.com/moke-plus-v0.2.10.apk",
            apkName = "moke-plus-v0.2.10.apk",
            apkSize = 10_000L,
        )
        val newer = ReleaseEntry(
            tag = "v0.2.11",
            url = "https://github.com/qwkeen101/moke-plus/releases/tag/v0.2.11",
            prerelease = false,
            draft = false,
            apkUrl = "https://example.com/moke-plus-v0.2.11.apk",
            apkName = "moke-plus-v0.2.11.apk",
            apkSize = 35_000_000L,
        )
        val picked = UpdateChecker.pickLatest(listOf(older, newer), includePrerelease = false)
        assertEquals("v0.2.11", picked?.tag)
        assertEquals("https://example.com/moke-plus-v0.2.11.apk", picked?.apkUrl)
        assertEquals("moke-plus-v0.2.11.apk", picked?.apkName)
        assertEquals(35_000_000L, picked?.apkSize)
    }

    @Test
    fun `remote placeholder dns preserves original hostname without resolving`() {
        val addr = AppUpdater.RemotePlaceholderDns.lookup("api.github.com").single()
        val socketAddr = InetSocketAddress(addr, 443)
        assertEquals("api.github.com", socketAddr.hostString)
    }

    @Test
    fun `downloadApk follows redirect verifies zip header and reports progress`() {
        val payload = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(64 * 1024) { (it % 251).toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/latest.apk") { ex ->
            ex.responseHeaders.add("Location", "/files/moke-plus-v0.2.6.apk")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/files/moke-plus-v0.2.6.apk") { ex ->
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        server.start()
        val tempDir = Files.createTempDirectory("moke-updater-test").toFile()
        try {
            val progress = mutableListOf<Pair<Long, Long>>()
            val file = runBlocking {
                AppUpdater.downloadApk(
                    apkUrl = "http://127.0.0.1:${server.address.port}/latest.apk",
                    tag = "v0.2.6",
                    destDir = tempDir,
                    expectedSize = payload.size.toLong(),
                    allowHttpForTest = true,
                    onProgress = { d, t -> progress += d to t },
                )
            }
            assertTrue(file.isFile)
            assertEquals("moke-plus-v0.2.6.apk", file.name)
            assertEquals(payload.size.toLong(), file.length())
            assertTrue(progress.isNotEmpty())
            assertEquals(payload.size.toLong() to payload.size.toLong(), progress.last())
        } finally {
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `downloadApk rejects non-apk content and cleans up part file`() {
        val html = "<html>403 forbidden</html>".toByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/bad.apk") { ex ->
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        server.start()
        val tempDir = Files.createTempDirectory("moke-updater-bad").toFile()
        try {
            try {
                runBlocking {
                    AppUpdater.downloadApk(
                        apkUrl = "http://127.0.0.1:${server.address.port}/bad.apk",
                        tag = "v0.2.6",
                        destDir = tempDir,
                        allowHttpForTest = true,
                    )
                }
                fail("expected IOException for non-APK payload")
            } catch (_: IOException) {
                // expected
            }
            assertFalse(File(tempDir, "moke-plus-v0.2.6.apk").exists())
            assertFalse(File(tempDir, "moke-plus-v0.2.6.apk.part").exists())
        } finally {
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `downloadApk enforces https by default`() {
        val tempDir = Files.createTempDirectory("moke-updater-https").toFile()
        try {
            try {
                runBlocking {
                    AppUpdater.downloadApk(
                        apkUrl = "http://example.com/moke-plus.apk",
                        tag = "v0.2.6",
                        destDir = tempDir,
                    )
                }
                fail("expected HTTPS enforcement")
            } catch (_: IOException) {
                // expected
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
