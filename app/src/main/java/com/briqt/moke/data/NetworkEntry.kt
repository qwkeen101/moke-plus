package com.briqt.moke.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** 一个可被主机选用的「网络」：一个 tailnet，或一个外部代理。 */
enum class NetworkKind { TAILSCALE, PROXY }

enum class ProxyType {
    SOCKS5, SOCKS4, HTTP, HTTPS, VLESS, HYSTERIA2, TROJAN;

    /** VLESS / Hysteria2 / Trojan 节点：由 netbridge 的节点客户端拨号，参数在 [NetworkEntry.node]。 */
    val isNode: Boolean get() = this == VLESS || this == HYSTERIA2 || this == TROJAN

    /**
     * 能否转发 UDP（mosh 需要）。SOCKS5 还要看服务器是否真的允许 UDP ASSOCIATE；
     * 节点协议自带 UDP（VLESS 的 XUDP、Trojan 的 UDP 命令、Hysteria2 的 QUIC 数据报），同样要服务器允许。
     */
    val carriesUdp: Boolean get() = this == SOCKS5 || isNode

    /** netbridge 配置里的 type。 */
    val wireName: String get() = when (this) {
        SOCKS5 -> "socks5"
        SOCKS4 -> "socks4a"
        HTTP -> "http"
        HTTPS -> "https"
        VLESS -> "vless"
        HYSTERIA2 -> "hysteria2"
        TROJAN -> "trojan"
    }

    companion object {
        /** 节点链接 / 订阅解析结果里的 type。 */
        fun fromWire(name: String): ProxyType? = entries.firstOrNull { it.isNode && it.wireName == name }
    }
}

/**
 * VLESS / Hysteria2 / Trojan 的协议参数。地址用 [NetworkEntry.proxyHost]/[NetworkEntry.proxyPort]，
 * Trojan / Hysteria2 的密码用 [NetworkEntry.password]。JSON 键与 netbridge（nodenet.Config）一致，
 * 解析链接 / 订阅的结果可以直接读进来。
 */
data class NodeSettings(
    // VLESS
    val uuid: String = "",
    val flow: String = "",
    // TLS（Hysteria2 总是 TLS；Reality 也算 TLS）
    val tls: Boolean = false,
    val sni: String = "",
    val insecure: Boolean = false,
    val alpn: List<String> = emptyList(),
    /** uTLS 指纹：chrome、firefox、safari…；空 = Go 标准 TLS（Reality 默认 chrome）。 */
    val fingerprint: String = "",
    val realityPublicKey: String = "",
    val realityShortId: String = "",
    // 传输（VLESS / Trojan）：tcp、ws、grpc、httpupgrade、http（HTTP/2）
    val transport: String = "",
    val path: String = "",
    val transportHost: String = "",
    val serviceName: String = "",
    // Hysteria2
    val obfs: String = "",
    val obfsPassword: String = "",
    /** 端口跳跃："20000-30000,443"；空 = 只用 [NetworkEntry.proxyPort]。 */
    val ports: String = "",
    /** 跳跃间隔（秒）；0 = 默认 30 秒。 */
    val hopInterval: Int = 0,
    /** 证书指纹：证书或其公钥的 SHA-256（十六进制）。 */
    val pinSha256: String = "",
    val upMbps: Int = 0,
    val downMbps: Int = 0,
) {
    val reality: Boolean get() = realityPublicKey.isNotBlank()

    fun toJson(): JSONObject = JSONObject().also { putInto(it) }

    /** 只写非默认值，便于直接拼进 netbridge 配置。 */
    fun putInto(o: JSONObject): JSONObject = o.apply {
        fun s(key: String, value: String) { if (value.isNotEmpty()) put(key, value) }
        fun i(key: String, value: Int) { if (value != 0) put(key, value) }
        s("uuid", uuid)
        s("flow", flow)
        if (tls) put("tls", true)
        s("sni", sni)
        if (insecure) put("insecure", true)
        if (alpn.isNotEmpty()) put("alpn", JSONArray(alpn))
        s("fingerprint", fingerprint)
        s("realityPublicKey", realityPublicKey)
        s("realityShortId", realityShortId)
        s("transport", transport)
        s("path", path)
        s("transportHost", transportHost)
        s("serviceName", serviceName)
        s("obfs", obfs)
        s("obfsPassword", obfsPassword)
        s("ports", ports)
        i("hopInterval", hopInterval)
        s("pinSHA256", pinSha256)
        i("upMbps", upMbps)
        i("downMbps", downMbps)
    }

    companion object {
        fun fromJson(o: JSONObject?): NodeSettings {
            if (o == null) return NodeSettings()
            val alpn = o.optJSONArray("alpn")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).trim().ifEmpty { null } } }
                ?: o.optString("alpn").split(',').map { it.trim() }.filter { it.isNotEmpty() }
            return NodeSettings(
                uuid = o.optString("uuid"),
                flow = o.optString("flow"),
                tls = o.optBoolean("tls"),
                sni = o.optString("sni"),
                insecure = o.optBoolean("insecure"),
                alpn = alpn,
                fingerprint = o.optString("fingerprint"),
                realityPublicKey = o.optString("realityPublicKey"),
                realityShortId = o.optString("realityShortId"),
                transport = o.optString("transport"),
                path = o.optString("path"),
                transportHost = o.optString("transportHost"),
                serviceName = o.optString("serviceName"),
                obfs = o.optString("obfs"),
                obfsPassword = o.optString("obfsPassword"),
                ports = o.optString("ports"),
                hopInterval = o.optInt("hopInterval"),
                pinSha256 = o.optString("pinSHA256"),
                upMbps = o.optInt("upMbps"),
                downMbps = o.optInt("downMbps"),
            )
        }
    }
}

/**
 * 网络条目。凭据（代理口令、节点 UUID / 密码）随条目一起加密存储；tailnet 的认证密钥**不在这里**——
 * 它只在首次注册时在内存里用一次，节点状态由 netbridge 经加密的状态存储保存。
 *
 * [revision]：代理配置每次改动加一，运行时据此让新连接用新实例、旧连接留在旧实例上。
 * tailnet 显式切换身份时也递增，用于持久化的 tmux 目标身份；不改变 tailnet 运行时实例 id。
 */
data class NetworkEntry(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val kind: NetworkKind = NetworkKind.PROXY,
    val revision: Int = 1,
    // Tailscale
    val controlUrl: String = OFFICIAL_CONTROL_URL,
    val deviceName: String = "",
    // 代理
    val proxyType: ProxyType = ProxyType.SOCKS5,
    val proxyHost: String = "",
    val proxyPort: Int = 1080,
    val username: String = "",
    val password: String = "",
    /** 仅 HTTPS 代理：在系统信任锚之外额外信任的证书（PEM）。 */
    val extraCaPem: String = "",
    /** 仅节点类型（[ProxyType.isNode]）。 */
    val node: NodeSettings = NodeSettings(),
    /** 代理的分类，列表按它分组；空 = 未分类。 */
    val group: String = "",
    /** 来自哪个订阅；空 = 独立代理。[subscriptionKey] 是它在订阅里的身份，更新订阅时据此对上。 */
    val subscriptionId: String = "",
    val subscriptionKey: String = "",
    /** 最近一次更新订阅时它已不在订阅里：保留，只做标记。 */
    val stale: Boolean = false,
) {
    override fun toString(): String = "NetworkEntry(id=$id)"

    val isOfficialControl: Boolean get() = kind == NetworkKind.TAILSCALE && controlUrl == OFFICIAL_CONTROL_URL
    val isNode: Boolean get() = kind == NetworkKind.PROXY && proxyType.isNode

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("kind", kind.name)
        put("revision", revision)
        put("controlUrl", controlUrl)
        put("deviceName", deviceName)
        put("proxyType", proxyType.name)
        put("proxyHost", proxyHost)
        put("proxyPort", proxyPort)
        put("username", username)
        put("password", password)
        put("extraCaPem", extraCaPem)
        if (node != NodeSettings()) put("node", node.toJson())
        if (group.isNotEmpty()) put("group", group)
        if (subscriptionId.isNotEmpty()) put("subscriptionId", subscriptionId)
        if (subscriptionKey.isNotEmpty()) put("subscriptionKey", subscriptionKey)
        if (stale) put("stale", true)
    }

    companion object {
        const val OFFICIAL_CONTROL_URL = "https://controlplane.tailscale.com"

        fun fromJson(o: JSONObject) = NetworkEntry(
            id = o.optString("id", UUID.randomUUID().toString()),
            name = o.optString("name", ""),
            kind = runCatching { NetworkKind.valueOf(o.optString("kind")) }.getOrDefault(NetworkKind.PROXY),
            revision = o.optInt("revision", 1).coerceAtLeast(1),
            controlUrl = o.optString("controlUrl", OFFICIAL_CONTROL_URL),
            deviceName = o.optString("deviceName", ""),
            proxyType = runCatching { ProxyType.valueOf(o.optString("proxyType")) }.getOrDefault(ProxyType.SOCKS5),
            proxyHost = o.optString("proxyHost", ""),
            proxyPort = o.optInt("proxyPort", 1080),
            username = o.optString("username", ""),
            password = o.optString("password", ""),
            extraCaPem = o.optString("extraCaPem", ""),
            node = NodeSettings.fromJson(o.optJSONObject("node")),
            group = o.optString("group", ""),
            subscriptionId = o.optString("subscriptionId", ""),
            subscriptionKey = o.optString("subscriptionKey", ""),
            stale = o.optBoolean("stale", false),
        )
    }
}

/** netbridge（nodenet）的节点配置；[id] 是运行实例 id，测速时可以是任意合法 id。 */
internal fun NetworkEntry.nodeConfig(id: String): JSONObject {
    require(isNode) { "not a node" }
    return nodeProxyConfig(id, proxyType, proxyHost, proxyPort, password, node)
}

/** 节点（[ProxyType.isNode]）交给 netbridge 的配置；VLESS 不带 password（用 node 里的 UUID）。 */
internal fun nodeProxyConfig(id: String, type: ProxyType, host: String, port: Int, password: String, node: NodeSettings): JSONObject {
    require(type.isNode) { "not a node" }
    val o = JSONObject().put("id", id).put("type", type.wireName).put("host", host).put("port", port)
    if (type != ProxyType.VLESS && password.isNotEmpty()) o.put("password", password)
    return node.putInto(o)
}

/** netbridge 的 ParseNodes 结果里的一个节点（只读连接参数；名称、分类等由调用方决定）。 */
internal fun parsedNode(o: JSONObject): NetworkEntry? {
    val type = ProxyType.fromWire(o.optString("type")) ?: return null
    val host = o.optString("host").trim()
    val port = o.optInt("port")
    if (host.isEmpty() || port !in 1..65535) return null
    return NetworkEntry(
        name = o.optString("name").trim(),
        kind = NetworkKind.PROXY,
        proxyType = type,
        proxyHost = host,
        proxyPort = port,
        password = if (type == ProxyType.VLESS) "" else o.optString("password"),
        node = NodeSettings.fromJson(o),
    )
}
