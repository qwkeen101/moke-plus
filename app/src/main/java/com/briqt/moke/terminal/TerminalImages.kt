package com.briqt.moke.terminal

import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.terminal.sftp.RemoteEntry
import com.briqt.moke.terminal.sftp.RemotePath
import com.briqt.moke.terminal.sftp.SftpSession
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CancellationException

/** Progress of one session's image upload: [done] of [total] images are on the server. */
data class ImageUploadProgress(val done: Int, val total: Int)

/**
 * 终端里的图片：粘贴的截图、文本输入里选的照片都在手机上，要用它的程序（如 Claude Code）却在服务器上。
 * 先传到服务器上只有自己能读的目录，再把远端路径交给终端或输入框。
 */
object TerminalImages {
    /** 相对远端家目录；目录 0700，文件 0600。 */
    const val REMOTE_DIR = ".cache/moke/images"
    const val FILE_PREFIX = "moke-"
    /** 单张上限（十进制 50 MB，与 [RemotePath.formatSize] 的显示口径一致）。 */
    const val MAX_BYTES = 50_000_000L
    /** 「文本」输入里一次最多选几张。 */
    const val PICK_LIMIT = 9
    /** 上传时顺带清掉这么久以前、由 moke 传上去的旧图。 */
    const val KEEP_MS = 7L * 24 * 60 * 60 * 1000
    private const val DIR_MODE = 0b111_000_000 // 0700
    private const val FILE_MODE = 0b110_000_000 // 0600

    /** 单张超过 [MAX_BYTES]：本地复制时就停下，不上传。 */
    class TooLarge(val limit: Long) : IOException("image larger than $limit bytes")

    /** 连接或传输失败；[notice] 是连接期间的提示（如主机指纹），应和原因一起给用户看。 */
    class UploadFailed(val notice: String?, cause: Throwable) : IOException(cause.message, cause)

    fun extensionFor(mime: String?): String = when (mime?.substringBefore(';')?.trim()?.lowercase()) {
        "image/png" -> "png"
        "image/jpeg", "image/jpg" -> "jpg"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        "image/heic", "image/heif" -> "heic"
        "image/avif" -> "avif"
        "image/bmp" -> "bmp"
        else -> "img"
    }

    /** moke-yyyyMMdd-HHmmss-[suffix].ext：按时间排序，[suffix] 区分同一秒里的多张。 */
    fun fileName(nowMillis: Long, mime: String?, suffix: String, zone: TimeZone = TimeZone.getDefault()): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).apply { timeZone = zone }.format(Date(nowMillis))
        return "$FILE_PREFIX$stamp-$suffix.${extensionFor(mime)}"
    }

    private val SAFE_PATH = Regex("[A-Za-z0-9._/+@%=:,-]+")

    /**
     * 插入终端或输入框的文本：多个路径用空格隔开。只含安全字符的路径原样给出——
     * Claude Code 这类程序按「粘贴的是不是图片路径」识别附件，多余的引号会让它认不出来。
     */
    fun insertable(paths: List<String>): String =
        paths.joinToString(" ") { if (SAFE_PATH.matches(it)) it else RemotePath.shellQuote(it) }

    /** 追加到文本输入草稿末尾，需要时先补一个空格。 */
    fun appendToDraft(draft: String, text: String): String = when {
        text.isEmpty() -> draft
        draft.isEmpty() || draft.last().isWhitespace() -> draft + text
        else -> "$draft $text"
    }

    /** 该清理的旧图：只动 moke 自己传的普通文件（[RemoteEntry.mtime] 是秒）。 */
    fun expired(entries: List<RemoteEntry>, nowMillis: Long): List<RemoteEntry> = entries.filter {
        !it.isDir && !it.isLink && it.name.startsWith(FILE_PREFIX) && it.mtime > 0 && it.mtime * 1000 < nowMillis - KEEP_MS
    }

    /** 剪贴板里的图片：content Uri，且类型是图片（类型取不到时看剪贴板自己的描述）。 */
    fun clipImages(context: Context, clip: ClipData): List<Uri> {
        val describedAsImage = clip.description?.hasMimeType("image/*") == true
        return (0 until clip.itemCount).mapNotNull { i ->
            val uri = clip.getItemAt(i).uri ?: return@mapNotNull null
            if (uri.scheme != ContentResolver.SCHEME_CONTENT) return@mapNotNull null
            val type = runCatching { context.contentResolver.getType(uri) }.getOrNull()
            uri.takeIf { type?.startsWith("image/") == true || (type == null && describedAsImage) }
        }
    }

    /**
     * 把 [uris] 依次传到远端 [REMOTE_DIR]，返回远端绝对路径（与 [uris] 同序）。
     *
     * 阻塞调用，放在 IO 线程。剪贴板与照片选择器给的读取授权是临时的，所以先全部复制到本地缓存再连服务器。
     * [cancelled] 在两块数据之间检查：取消后删掉写了一半的远端文件，抛 [CancellationException]。
     */
    fun upload(
        context: Context,
        host: Host,
        jumpHost: Host?,
        network: NetworkEntry?,
        uris: List<Uri>,
        onProgress: (done: Int, total: Int) -> Unit,
        cancelled: () -> Boolean,
    ): List<String> {
        val app = context.applicationContext
        val staging = File(app.cacheDir, "terminal-images").apply { mkdirs() }
        val staged = mutableListOf<Pair<File, String?>>()
        try {
            for (uri in uris) {
                if (cancelled()) throw CancellationException()
                val mime = runCatching { app.contentResolver.getType(uri) }.getOrNull()
                val file = File(staging, UUID.randomUUID().toString())
                staged += file to mime
                stage(app, uri, file)
            }
            val sftp = SftpSession(host, jumpHost, app, network)
            try {
                return sftp.use { uploadStaged(it, staged, onProgress, cancelled) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw UploadFailed(sftp.consumeNotice(), e)
            }
        } finally {
            staged.forEach { it.first.delete() }
        }
    }

    private fun uploadStaged(
        sftp: SftpSession,
        staged: List<Pair<File, String?>>,
        onProgress: (done: Int, total: Int) -> Unit,
        cancelled: () -> Boolean,
    ): List<String> {
        val dir = RemotePath.join(sftp.homePath(), REMOTE_DIR)
        sftp.ensurePrivateDir(dir, DIR_MODE)
        val now = System.currentTimeMillis()
        // 清理只是顺手：失败（权限、并发删除）不影响这次上传。
        runCatching { expired(sftp.list(dir), now).forEach { runCatching { sftp.deleteEntry(it.path, false, false) } } }
        val paths = mutableListOf<String>()
        onProgress(0, staged.size)
        staged.forEachIndexed { index, (file, mime) ->
            if (cancelled()) throw CancellationException()
            val suffix = UUID.randomUUID().toString().take(6)
            val remote = RemotePath.join(dir, fileName(now, mime, suffix))
            val written = file.inputStream().use { input -> sftp.upload(input, remote, 0L, {}, cancelled) }
            if (cancelled() || written != file.length()) {
                runCatching { sftp.deleteEntry(remote, false, false) }
                if (cancelled()) throw CancellationException()
                throw IOException("incomplete upload: $written of ${file.length()} bytes")
            }
            runCatching { sftp.chmod(remote, FILE_MODE) }
            paths += remote
            onProgress(index + 1, staged.size)
        }
        return paths
    }

    private fun stage(context: Context, uri: Uri, target: File) {
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("cannot read $uri")
        input.use { src ->
            target.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = src.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_BYTES) throw TooLarge(MAX_BYTES)
                    out.write(buf, 0, n)
                }
            }
        }
    }
}
