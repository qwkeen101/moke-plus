package com.briqt.moke.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.net.NetworkManager
import com.briqt.moke.net.NetworkSocket
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** 应用内 APK 下载状态（由 ViewModel 持有，切页不中断）。 */
sealed interface UpdateDownloadState {
    data object Idle : UpdateDownloadState
    data class Downloading(val tag: String, val downloaded: Long, val total: Long) : UpdateDownloadState
    data class Ready(val tag: String, val file: File) : UpdateDownloadState
    data class Failed(val tag: String, val message: String) : UpdateDownloadState
}

enum class InstallLaunch { STARTED, NEED_PERMISSION, FAILED }

/**
 * 应用内更新下载与安装：
 * - 支持直连或通过已保存的代理网络（经 [NetworkSocket]，域名交由代理远端解析，避免本机 DNS 污染）；
 * - 仅接受 HTTPS 下载（禁止重定向降级到 HTTP），流式落盘到 `cacheDir/updates/` 并校验 ZIP/APK 魔数；
 * - 下载完成后经 `FileProvider` 直接拉起 Android 系统安装器覆盖升级。
 */
object AppUpdater {
    private const val MAX_REDIRECTS = 10
    private const val MAX_APK_BYTES = 256L * 1024 * 1024
    private const val UPDATES_DIR = "updates"
    private val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

    /** 构造更新检查/下载用 OkHttpClient；传入代理时域名不查本机 DNS，全部交给代理节点解析。 */
    internal fun httpClient(
        networks: NetworkManager?,
        proxy: NetworkSummary?,
        readTimeoutSec: Long = 30L,
        allowRedirects: Boolean = true,
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .followRedirects(allowRedirects)
            .followSslRedirects(false)
        if (networks != null && proxy != null) {
            builder
                .proxy(Proxy.NO_PROXY)
                .dns(RemotePlaceholderDns)
                .socketFactory(RemoteDnsSocketFactory(networks, proxy))
        }
        return builder.build()
    }

    /** 占位 DNS：只把原始域名装进 InetAddress，不触发本机 DNS 查询。 */
    internal object RemotePlaceholderDns : Dns {
        private val PLACEHOLDER_IPV4 = byteArrayOf(198.toByte(), 18, 0, 1)
        override fun lookup(hostname: String): List<InetAddress> =
            listOf(InetAddress.getByAddress(hostname, PLACEHOLDER_IPV4))
    }

    private class RemoteDnsNetworkSocket(manager: NetworkManager, network: NetworkSummary) : NetworkSocket(manager, network, {}) {
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            val target = endpoint as? InetSocketAddress
            val remapped = if (target != null) InetSocketAddress.createUnresolved(target.hostString, target.port) else endpoint
            super.connect(remapped, timeout)
        }
    }

    private class RemoteDnsSocketFactory(
        private val manager: NetworkManager,
        private val network: NetworkSummary,
    ) : SocketFactory() {
        override fun createSocket(): Socket = RemoteDnsNetworkSocket(manager, network)
        override fun createSocket(host: String, port: Int): Socket =
            createSocket().apply { connect(InetSocketAddress.createUnresolved(host, port)) }
        override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket = createSocket(host, port)
        override fun createSocket(host: InetAddress, port: Int): Socket =
            createSocket().apply { connect(InetSocketAddress.createUnresolved(host.hostName, port)) }
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            createSocket(address, port)
    }

    fun updatesDir(context: Context): File = File(context.cacheDir, UPDATES_DIR)

    /** 应用启动时顺手清理历史缓存安装包，释放空间。 */
    fun cleanupCachedApks(context: Context) {
        val dir = updatesDir(context)
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { runCatching { it.delete() } }
    }

    /** 下载 APK 到 [destDir]；[allowHttpForTest] 仅供本地单元测试使用。 */
    suspend fun downloadApk(
        apkUrl: String,
        tag: String,
        destDir: File,
        expectedSize: Long = 0L,
        networks: NetworkManager? = null,
        proxy: NetworkSummary? = null,
        allowHttpForTest: Boolean = false,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): File {
        var target = apkUrl.trim().toHttpUrlOrNull() ?: throw IOException("invalid download URL")
        if (!allowHttpForTest && !target.isHttps) throw IOException("HTTPS required for APK download")
        if (!destDir.exists() && !destDir.mkdirs()) throw IOException("cannot create updates directory")
        destDir.listFiles()?.forEach { runCatching { it.delete() } }

        val safeTag = tag.replace(Regex("[^0-9A-Za-z._-]"), "_").ifBlank { "update" }
        val finalFile = File(destDir, "moke-plus-$safeTag.apk")
        val partFile = File(destDir, "moke-plus-$safeTag.apk.part")
        val client = httpClient(networks, proxy, readTimeoutSec = 45L, allowRedirects = false)

        try {
            repeat(MAX_REDIRECTS + 1) {
                currentCoroutineContext().ensureActive()
                val req = Request.Builder()
                    .url(target)
                    .header("User-Agent", "moke-plus")
                    .header("Accept", "application/octet-stream, */*")
                    .get()
                    .build()
                val call = client.newCall(req)
                val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) call.cancel()
                }
                val response = try {
                    call.execute()
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    throw e
                } finally {
                    cancelHandle?.dispose()
                }
                if (response.isRedirect) {
                    val loc = response.use { it.header("Location") }
                        ?: throw IOException("HTTP ${response.code}")
                    val next = target.resolve(loc) ?: throw IOException("invalid redirect URL")
                    if (target.isHttps && !next.isHttps) throw IOException("refused HTTPS downgrade")
                    target = next
                    return@repeat
                }
                val bodyCancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) call.cancel()
                }
                try {
                    response.use { r ->
                        if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                        val body = r.body
                        val contentLength = body.contentLength()
                        val total = when {
                            contentLength > 0L -> contentLength
                            expectedSize > 0L -> expectedSize
                            else -> -1L
                        }
                        if (total > MAX_APK_BYTES) throw IOException("APK exceeds size limit")

                        val buf = ByteArray(32 * 1024)
                        var downloaded = 0L
                        var lastEmit = 0L
                        onProgress(0L, total)
                        body.byteStream().use { input ->
                            FileOutputStream(partFile).use { output ->
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    downloaded += n
                                    if (downloaded > MAX_APK_BYTES) throw IOException("APK exceeds size limit")
                                    output.write(buf, 0, n)
                                    val now = System.nanoTime()
                                    if (now - lastEmit >= 100_000_000L || (total > 0L && downloaded >= total)) {
                                        lastEmit = now
                                        onProgress(downloaded, total)
                                    }
                                }
                                output.flush()
                            }
                        }
                        if (downloaded < 4L) throw IOException("downloaded file is empty")
                        if (expectedSize > 0L && downloaded != expectedSize) {
                            throw IOException("size mismatch ($downloaded != $expectedSize)")
                        }
                        if (!hasZipMagic(partFile)) throw IOException("downloaded file is not a valid APK")
                        if (finalFile.exists()) finalFile.delete()
                        if (!partFile.renameTo(finalFile)) throw IOException("cannot finalize APK file")
                        onProgress(downloaded, downloaded)
                        return finalFile
                    }
                } finally {
                    bodyCancelHandle?.dispose()
                }
            }
            throw IOException("too many redirects")
        } catch (e: CancellationException) {
            runCatching { partFile.delete() }
            throw e
        } catch (t: Throwable) {
            runCatching { partFile.delete() }
            throw t
        }
    }

    private fun hasZipMagic(file: File): Boolean {
        val header = ByteArray(4)
        file.inputStream().use { inp ->
            if (inp.read(header) != 4) return false
        }
        return header.contentEquals(ZIP_MAGIC)
    }

    /** 拉起 Android 系统安装器；若尚未开启「安装未知应用」权限，自动跳转授权页。 */
    fun launchInstall(context: Context, apkFile: File): InstallLaunch {
        if (!apkFile.isFile) return InstallLaunch.FAILED
        if (!context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return if (runCatching { context.startActivity(permIntent) }.isSuccess) {
                InstallLaunch.NEED_PERMISSION
            } else {
                InstallLaunch.FAILED
            }
        }
        return runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            InstallLaunch.STARTED
        }.getOrDefault(InstallLaunch.FAILED)
    }
}
