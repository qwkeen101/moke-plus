package com.briqt.moke.ui

import com.briqt.moke.data.KeyEntry
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.ProxyType
import java.net.URI
import java.security.cert.CertificateFactory
import java.util.Base64

internal fun defaultPort(type: ProxyType): Int = when (type) {
    ProxyType.SOCKS5, ProxyType.SOCKS4 -> 1080
    ProxyType.HTTP -> 8080
    ProxyType.HTTPS, ProxyType.VLESS, ProxyType.HYSTERIA2, ProxyType.TROJAN -> 443
}

internal fun changedProxyPort(text: String, old: ProxyType, new: ProxyType): String =
    if (text == defaultPort(old).toString()) defaultPort(new).toString() else text

/** Local syntax checks only; saving a draft never performs DNS or connects to a server. */
internal object FormValidation {
    fun port(text: String, minimum: Int = 1): Int? {
        val value = text.trim()
        if (value.isEmpty() || value.any { it !in '0'..'9' }) return null
        return value.toIntOrNull()?.takeIf { it in minimum..65535 }
    }

    fun host(text: String): Boolean = text.trim().let { value ->
        value.isNotEmpty() && value.toByteArray(Charsets.UTF_8).size <= 253 &&
            value.none { it.isWhitespace() || it in "/\\@\u0000" }
    }

    fun proxyHost(text: String): Boolean = text.trim().let { value ->
        value.isNotEmpty() && value.toByteArray(Charsets.UTF_8).size <= 253 &&
            value.none { it in " /\\@\u0000\r\n" }
    }

    fun controlUrl(text: String): Boolean {
        val value = text.trim()
        if (value.toByteArray(Charsets.UTF_8).size > 4096) return false
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        return uri.scheme == "https" && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null &&
            (uri.port == -1 || uri.port in 1..65535) && !uri.rawAuthority.endsWith(":")
    }

    fun deviceName(text: String, default: String): Boolean = text.trim().ifEmpty { default }.let { value ->
        value.toByteArray(Charsets.UTF_8).size in 1..63 && value.none { it in "\u0000\r\n\t ./\\" }
    }

    fun authKey(text: String): Boolean = text.trim().let { value ->
        value.toByteArray(Charsets.UTF_8).size <= 4096 && value.none { it in "\u0000\r\n\t " }
    }

    fun proxyCredential(text: String, type: ProxyType, username: Boolean): Boolean =
        text.toByteArray(Charsets.UTF_8).size <= 255 && text.none { it in "\u0000\r\n" } &&
            !(username && type in listOf(ProxyType.HTTP, ProxyType.HTTPS) && ':' in text)

    fun extraCa(text: String): Boolean {
        if (text.isBlank()) return true
        val blocks = Regex("-----BEGIN CERTIFICATE-----([\\s\\S]*?)-----END CERTIFICATE-----").findAll(text).toList()
        if (blocks.isEmpty()) return false
        // Match Go's PEM acceptance without adding expiry, CA or trust-policy checks.
        return blocks.any { block ->
            runCatching {
                val der = Base64.getDecoder().decode(block.groupValues[1].filterNot(Char::isWhitespace))
                CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream())
            }.isSuccess
        }
    }

    fun duplicateName(name: String, id: String, kind: NetworkKind, entries: List<NetworkEntry>): Boolean =
        entries.any { it.id != id && it.kind == kind && it.name.trim().equals(name.trim(), ignoreCase = true) }

    fun duplicateKeyName(name: String, id: String, entries: List<KeyEntry>): Boolean =
        entries.any { it.id != id && it.name.trim().equals(name.trim(), ignoreCase = true) }

    // ---- VLESS / Hysteria2 / Trojan（与 netbridge 的 nodenet.Normalize 同一套规则，保存前先在本地拦下） ----

    /** VLESS 用户 ID：标准 UUID，或 Xray 允许的 1–30 字节字符串（服务端会映射成 UUID）。 */
    fun nodeUuid(text: String): Boolean = text.trim().let { value ->
        value.isNotEmpty() && value.none { it.isWhitespace() || it.isISOControl() } &&
            (UUID_PATTERN.matches(value) || value.toByteArray(Charsets.UTF_8).size <= 30)
    }

    fun nodePassword(text: String): Boolean =
        text.isNotEmpty() && text.toByteArray(Charsets.UTF_8).size <= 255 && text.none { it in "\u0000\r\n" }

    fun realityPublicKey(text: String): Boolean = REALITY_KEY.matches(text.trim())
    fun realityShortId(text: String): Boolean = SHORT_ID.matches(text.trim())

    /** SNI / 传输层 Host：主机名或 IP，不带端口。 */
    fun serverName(text: String): Boolean = text.trim().let { it.isEmpty() || (host(it) && it.count { c -> c == ':' } != 1) }

    fun alpn(text: String): Boolean = splitList(text).let { list -> list.size <= 8 && list.all { it.length <= 32 && it.none(Char::isWhitespace) } }

    /** 端口跳跃："20000-30000"、"443,8443"、"443,20000-30000"。 */
    fun hopPorts(text: String): Boolean {
        val value = text.trim()
        if (value.isEmpty()) return true
        val parts = value.split(',').map { it.trim() }
        return parts.size <= 16 && parts.all { part ->
            val bounds = part.split('-', ':').map { it.trim() }
            val numbers = bounds.map { port(it) }
            numbers.all { it != null } && (numbers.size == 1 || (numbers.size == 2 && numbers[0]!! <= numbers[1]!!))
        }
    }

    fun hopInterval(text: String): Boolean = text.trim().isEmpty() || text.trim().toIntOrNull()?.let { it in 5..3600 } == true

    /** 证书指纹：SHA-256 十六进制，可带冒号。 */
    fun certificatePin(text: String): Boolean = text.trim().isEmpty() || PIN.matches(text.trim().replace(":", ""))

    fun mbps(text: String): Boolean = text.trim().isEmpty() || text.trim().toIntOrNull()?.let { it in 0..100_000 } == true

    fun splitList(text: String): List<String> = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    private val UUID_PATTERN = Regex("^[0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12}$")
    private val REALITY_KEY = Regex("^[A-Za-z0-9_-]{43}$")
    private val SHORT_ID = Regex("^([0-9a-fA-F]{2}){0,8}$")
    private val PIN = Regex("^[0-9a-fA-F]{64}$")

    fun tmuxName(text: String): Boolean = text.trim().let { value ->
        value.isNotEmpty() && value.none { it == '.' || it == ':' || it.isISOControl() }
    }
}
