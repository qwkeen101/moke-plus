package com.briqt.moke.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 节点订阅。地址里通常带着访问令牌，所以与网络条目一样加密存储、不进日志。
 * 订阅只是节点的来源：节点本身是普通的代理条目（[NetworkEntry.subscriptionId] 指回这里）。
 */
data class Subscription(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val url: String = "",
    /** 从这个订阅新保存的节点默认归入的分类。 */
    val defaultGroup: String = "",
    /** 最近一次成功获取的时间（epoch 毫秒）；0 = 从未。 */
    val updatedAt: Long = 0L,
    /** 最近一次获取时服务端给的流量与到期时间；null = 没给。 */
    val usage: SubscriptionUsage? = null,
    /** 每隔几小时自动更新一次（只刷新已保存的节点，同手动「更新」）；0 = 不自动更新。 */
    val autoUpdateHours: Int = 0,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("url", url)
        .put("defaultGroup", defaultGroup)
        .put("updatedAt", updatedAt)
        .put("autoUpdateHours", autoUpdateHours)
        .apply { usage?.let { put("usage", it.toJson()) } }

    companion object {
        /** 自动更新间隔上限（小时）：30 天。 */
        const val MAX_AUTO_UPDATE_HOURS = 720
        /** 新建订阅默认每 24 小时自动更新；已有的订阅（旧数据没有这个字段）默认不自动更新。 */
        const val DEFAULT_AUTO_UPDATE_HOURS = 24
        /** 自动更新失败后，至少隔这么久再试（App 回到前台也不提前）。 */
        const val AUTO_UPDATE_RETRY_MS = 15 * 60_000L

        fun fromJson(o: JSONObject) = Subscription(
            id = o.optString("id", UUID.randomUUID().toString()),
            name = o.optString("name"),
            url = o.optString("url"),
            defaultGroup = o.optString("defaultGroup"),
            updatedAt = o.optLong("updatedAt", 0L),
            usage = o.optJSONObject("usage")?.let(SubscriptionUsage::fromJson),
            autoUpdateHours = o.optInt("autoUpdateHours", 0).coerceIn(0, MAX_AUTO_UPDATE_HOURS),
        )
    }
}

/**
 * 自动更新到点了吗：开了自动更新，从没成功获取过或距上次成功获取已满 [Subscription.autoUpdateHours] 小时，
 * 且距上次自动尝试（[lastAttemptAt]，0 = 没试过）至少 [retryMillis]。
 * 手机时钟被调回过去（上次获取时间在未来）也算到点，免得一直不更新。
 */
internal fun Subscription.autoUpdateDue(
    nowMillis: Long,
    lastAttemptAt: Long = 0L,
    retryMillis: Long = Subscription.AUTO_UPDATE_RETRY_MS,
): Boolean {
    if (autoUpdateHours <= 0 || url.isBlank()) return false
    if (lastAttemptAt > 0 && nowMillis >= lastAttemptAt && nowMillis - lastAttemptAt < retryMillis) return false
    return updatedAt <= 0 || nowMillis < updatedAt || nowMillis - updatedAt >= autoUpdateHours * 3_600_000L
}

/** 编辑页里填的自动更新间隔：留空或 0 = 不自动更新；1 到 [Subscription.MAX_AUTO_UPDATE_HOURS] 的整数小时；其余为 null（无效）。 */
internal fun parseAutoUpdateHours(text: String): Int? {
    val t = text.trim()
    if (t.isEmpty()) return 0
    if (t.length > 6 || !t.all { it in '0'..'9' }) return null
    return t.toInt().takeIf { it in 0..Subscription.MAX_AUTO_UPDATE_HOURS }
}

/**
 * 订阅的流量与到期时间，来自订阅服务常见的 subscription-userinfo 响应头：
 * upload=…; download=…; total=…; expire=…（流量是字节数，expire 是 Unix 秒；缺省或 0 = 长期有效）。
 */
data class SubscriptionUsage(
    val upload: Long = 0L,
    val download: Long = 0L,
    /** 总流量（字节）；0 = 不限或没给。 */
    val total: Long = 0L,
    /** 到期时间（epoch 毫秒）；0 = 长期有效或没给。 */
    val expireAt: Long = 0L,
) {
    /** 已用流量（上传 + 下载，饱和相加）。 */
    val used: Long get() = if (upload > Long.MAX_VALUE - download) Long.MAX_VALUE else upload + download

    /** 剩余流量；没有总量时为 null。 */
    val remaining: Long? get() = if (total > 0) (total - used).coerceAtLeast(0L) else null

    fun expired(nowMillis: Long): Boolean = expireAt in 1..nowMillis

    fun toJson(): JSONObject = JSONObject()
        .put("upload", upload)
        .put("download", download)
        .put("total", total)
        .put("expireAt", expireAt)

    companion object {
        private val KEYS = setOf("upload", "download", "total", "expire")

        /** 大于它的 expire 按毫秒理解（个别面板直接给毫秒）。 */
        private const val MILLIS_THRESHOLD = 100_000_000_000L

        fun fromJson(o: JSONObject) = SubscriptionUsage(
            upload = o.optLong("upload").coerceAtLeast(0L),
            download = o.optLong("download").coerceAtLeast(0L),
            total = o.optLong("total").coerceAtLeast(0L),
            expireAt = o.optLong("expireAt").coerceAtLeast(0L),
        )

        /** 解析响应头的值；一个认识的字段都没有时返回 null。数值可以带小数（有的面板这样给）。 */
        fun parse(header: String?): SubscriptionUsage? {
            if (header.isNullOrBlank() || header.length > 1024) return null
            val values = HashMap<String, Long>()
            for (part in header.split(';', ',')) {
                val pair = part.split('=', limit = 2)
                if (pair.size != 2) continue
                val key = pair[0].trim().lowercase()
                if (key !in KEYS) continue
                val number = pair[1].trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 } ?: continue
                values[key] = number.toLong()
            }
            if (values.isEmpty()) return null
            val expire = values["expire"] ?: 0L
            return SubscriptionUsage(
                upload = values["upload"] ?: 0L,
                download = values["download"] ?: 0L,
                total = values["total"] ?: 0L,
                expireAt = when {
                    expire <= 0L -> 0L
                    expire > MILLIS_THRESHOLD -> expire
                    else -> expire * 1000L
                },
            )
        }
    }
}

/** 订阅里的一个节点：[key] 是它在这个订阅里的身份（名称；重名时加序号），[entry] 只带连接参数和原名。 */
data class SubscriptionNode(val key: String, val entry: NetworkEntry)

/** 一次合并的结果：[items] 是新的完整网络列表。 */
data class SubscriptionMerge(
    val items: List<NetworkEntry>,
    val added: Int = 0,
    val updated: Int = 0,
    val stale: Int = 0,
)

internal fun parseSubscriptions(json: String): List<Subscription> = runCatching {
    val arr = JSONArray(json)
    (0 until arr.length()).map { Subscription.fromJson(arr.getJSONObject(it)) }
}.getOrDefault(emptyList())

internal fun encodeSubscriptions(list: List<Subscription>, encrypt: (String) -> String): String? {
    val arr = JSONArray()
    list.forEach { arr.put(it.toJson()) }
    return runCatching { encrypt(arr.toString()) }.getOrNull()
}

/** netbridge ParseNodes 的结果 → 带身份的节点列表；读不懂的条目计入跳过数。 */
internal fun subscriptionNodes(json: String): Pair<List<SubscriptionNode>, Int> {
    val o = JSONObject(json)
    val arr = o.optJSONArray("nodes") ?: JSONArray()
    var skipped = o.optInt("skipped")
    val entries = (0 until arr.length()).mapNotNull { i ->
        arr.optJSONObject(i)?.let(::parsedNode).also { if (it == null) skipped++ }
    }
    return keyedNodes(entries) to skipped
}

internal fun endpointKey(e: NetworkEntry): String = endpointKey(e.proxyType, e.proxyHost, e.proxyPort)
internal fun endpointKey(e: NetworkSummary): String = endpointKey(e.proxyType, e.proxyHost, e.proxyPort)
private fun endpointKey(type: ProxyType, host: String, port: Int): String = "${type.wireName}|${host.lowercase()}|$port"

/** 名称是订阅里最稳定的身份；没有名称时用「协议|地址|端口」，重名的按出现顺序加序号。 */
internal fun keyedNodes(entries: List<NetworkEntry>): List<SubscriptionNode> {
    val seen = HashMap<String, Int>()
    return entries.map { e ->
        val base = e.name.trim().ifEmpty { endpointKey(e) }
        val n = (seen[base] ?: 0) + 1
        seen[base] = n
        SubscriptionNode(if (n == 1) base else "$base#$n", e)
    }
}

/** 同类网络里不重名（不分大小写）：重名时加「 (2)」「 (3)」…。 */
internal fun uniqueNetworkName(base: String, taken: MutableSet<String>): String {
    val stem = base.trim().ifEmpty { "node" }
    var name = stem
    var n = 2
    while (name.lowercase() in taken) name = "$stem ($n)".also { n++ }
    taken += name.lowercase()
    return name
}

/** 用订阅里的新参数刷新一个已保存的节点；名称、分类等用户自己的设置不动。 */
private fun refreshed(old: NetworkEntry, node: SubscriptionNode): NetworkEntry {
    val next = old.copy(
        proxyType = node.entry.proxyType,
        proxyHost = node.entry.proxyHost,
        proxyPort = node.entry.proxyPort,
        username = "",
        password = node.entry.password,
        extraCaPem = "",
        node = node.entry.node,
        subscriptionKey = node.key,
        stale = false,
    )
    return if (proxyConnectionChanged(old, next) && old.revision < Int.MAX_VALUE) next.copy(revision = old.revision + 1) else next
}

/**
 * 在存储事务里把订阅结果合并进网络列表：
 * - 已保存的、属于这个订阅的节点：在订阅里找得到就刷新连接参数，找不到就标记 [NetworkEntry.stale]（不删除）；
 * - [addKeys] 里的、尚未保存的节点：新建为代理，分类取订阅的默认分类，名称在代理里唯一；
 * - 其余节点（没勾选的）一律不进来。
 */
internal fun mergeSubscription(
    current: List<NetworkEntry>,
    subscription: Subscription,
    nodes: List<SubscriptionNode>,
    addKeys: Set<String> = emptySet(),
): SubscriptionMerge {
    val byKey = nodes.associateBy { it.key }
    val byEndpoint = nodes.groupBy { endpointKey(it.entry) }
    val owned = current.filter { it.kind == NetworkKind.PROXY && it.subscriptionId == subscription.id }
    val used = HashSet<String>()
    val matches = HashMap<String, SubscriptionNode>()
    // Exact keys first, so an endpoint fallback can never steal another entry's node.
    for (e in owned) byKey[e.subscriptionKey]?.let { if (used.add(it.key)) matches[e.id] = it }
    for (e in owned) if (e.id !in matches) {
        byEndpoint[endpointKey(e)]?.firstOrNull { it.key !in used }?.let { used += it.key; matches[e.id] = it }
    }
    var updated = 0
    var stale = 0
    val next = current.map { e ->
        if (e.kind != NetworkKind.PROXY || e.subscriptionId != subscription.id) return@map e
        val node = matches[e.id]
        if (node == null) {
            stale++
            e.copy(stale = true)
        } else {
            refreshed(e, node).also { if (it.revision != e.revision) updated++ }
        }
    }.toMutableList()
    val taken = current.filter { it.kind == NetworkKind.PROXY }.map { it.name.trim().lowercase() }.toMutableSet()
    var added = 0
    for (node in nodes) {
        if (node.key !in addKeys || node.key in used) continue
        used += node.key
        added++
        next += node.entry.copy(
            id = UUID.randomUUID().toString(),
            name = uniqueNetworkName(node.entry.name.ifBlank { node.entry.proxyHost }, taken),
            kind = NetworkKind.PROXY,
            revision = 1,
            group = subscription.defaultGroup.trim(),
            subscriptionId = subscription.id,
            subscriptionKey = node.key,
            stale = false,
        )
    }
    return SubscriptionMerge(next, added, updated, stale)
}

/** 删除订阅时它的节点留下来，变成独立代理。 */
internal fun detachSubscription(current: List<NetworkEntry>, subscriptionId: String): List<NetworkEntry> =
    current.map { e ->
        if (e.subscriptionId == subscriptionId) e.copy(subscriptionId = "", subscriptionKey = "", stale = false) else e
    }

/** 订阅里哪些节点已经保存过（按身份对上，与合并时的规则一致）。 */
internal fun savedSubscriptionKeys(current: List<NetworkSummary>, subscriptionId: String, nodes: List<SubscriptionNode>): Set<String> {
    val owned = current.filter { it.kind == NetworkKind.PROXY && it.subscriptionId == subscriptionId }
    val keys = owned.map { it.subscriptionKey }.toMutableSet()
    val result = nodes.filter { it.key in keys }.map { it.key }.toMutableSet()
    val endpoints = owned.filter { e -> nodes.none { it.key == e.subscriptionKey } }.map { endpointKey(it) }.toMutableList()
    for (node in nodes) if (node.key !in result && endpoints.remove(endpointKey(node.entry))) result += node.key
    return result
}

internal fun prepareSubscriptionEdit(
    current: List<Subscription>,
    entry: Subscription,
    editing: Boolean,
): StoreResult<ListEdit<Subscription>> {
    val old = current.firstOrNull { it.id == entry.id }
    if (editing && old == null) return StoreResult.Failed(StoreFailure.MISSING)
    if (!editing && old != null) return StoreResult.Failed(StoreFailure.CONFLICT)
    val name = entry.name.trim()
    if (entry.id.isBlank() || name.isEmpty() || entry.url.isBlank()) return StoreResult.Failed(StoreFailure.INVALID)
    if (current.any { it.id != entry.id && it.name.trim().equals(name, ignoreCase = true) }) {
        return StoreResult.Failed(StoreFailure.DUPLICATE_NAME)
    }
    val saved = entry.copy(name = name, url = entry.url.trim(), defaultGroup = entry.defaultGroup.trim(),
        autoUpdateHours = entry.autoUpdateHours.coerceIn(0, Subscription.MAX_AUTO_UPDATE_HOURS))
    return StoreResult.Saved(ListEdit(if (old == null) current + saved else current.map { if (it.id == saved.id) saved else it }, saved))
}
