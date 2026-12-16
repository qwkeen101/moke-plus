package com.briqt.moke.ui

import com.briqt.moke.R
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.net.NodeLatency
import com.briqt.moke.net.sortKey
import java.util.Locale

internal data class HostKeyTargetLabel(val address: String, val networkName: String?)

/** 订阅流量：1024 进位，100 以下保留一位小数（「120 GB」「3.5 GB」「512 B」）。 */
internal fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "${bytes.coerceAtLeast(0L)} B"
    val units = listOf("KB", "MB", "GB", "TB", "PB", "EB")
    var value = bytes / 1024.0
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    val number = if (value >= 100 || value == Math.floor(value)) String.format(Locale.ROOT, "%.0f", value)
        else String.format(Locale.ROOT, "%.1f", value).removeSuffix(".0")
    return number + " " + units[unit]
}

/** Namespaced trust keys stay internal; users compare the real target and selected network name. */
internal fun hostKeyTargetLabel(target: String, networks: List<NetworkSummary>): HostKeyTargetLabel {
    val network = networks.firstOrNull { target.startsWith(it.id + "/") }
    return if (network == null) HostKeyTargetLabel(target, null)
    else HostKeyTargetLabel(target.removePrefix(network.id + "/"), network.name)
}

/** Display only: the stored address and dial parameters stay unchanged. */
internal fun proxyAddressLabel(host: String, port: Int): String {
    val displayHost = if (':' in host && !(host.startsWith('[') && host.endsWith(']'))) "[$host]" else host
    return "$displayHost:$port"
}

/**
 * 代理列表按分类分组：没有任何分类时只有一组（键为 null，不显示组名）；
 * 否则按分类名排序，未分类的（键为 ""）放最后。组内保持保存顺序。
 */
internal fun proxyGroups(proxies: List<NetworkSummary>): List<Pair<String?, List<NetworkSummary>>> {
    if (proxies.all { it.group.isBlank() }) return if (proxies.isEmpty()) emptyList() else listOf(null to proxies)
    val groups = proxies.groupBy { it.group.trim() }
    val named = groups.keys.filter { it.isNotEmpty() }.sortedWith(String.CASE_INSENSITIVE_ORDER)
    return named.map { it to groups.getValue(it) } + listOfNotNull(groups[""]?.let { "" to it })
}

/** 按延迟排序：快的在前，超时、不可达、未测的依次在后；同类保持原顺序。 */
internal fun <T> sortedByLatency(items: List<T>, latency: (T) -> NodeLatency?): List<T> =
    items.sortedBy { latency(it).sortKey() }

/** 代理列表里已在用的分类，供编辑时选。 */
internal fun proxyGroupNames(entries: List<NetworkSummary>): List<String> =
    entries.map { it.group.trim() }.filter { it.isNotEmpty() }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)

/** Auth keys and login-method choices are transient, not persisted network configuration. */
internal fun tailnetLoginRequiresSave(saved: NetworkEntry?, draft: NetworkEntry): Boolean =
    saved == null || saved.name != draft.name || saved.controlUrl != draft.controlUrl || saved.deviceName != draft.deviceName

internal fun tailnetPhaseLabelRes(phase: TailnetPhase, leases: Int): Int = when (phase) {
    TailnetPhase.CHECKING -> R.string.net_state_checking
    TailnetPhase.NOT_LOGGED_IN -> R.string.net_state_not_logged_in
    TailnetPhase.CONNECTING -> R.string.net_state_connecting
    TailnetPhase.WAITING_BROWSER -> R.string.net_state_waiting_browser
    TailnetPhase.WAITING_APPROVAL -> R.string.net_state_waiting_approval
    TailnetPhase.EXPIRED -> R.string.net_state_expired
    TailnetPhase.LOGGED_IN -> R.string.net_state_logged_in
    TailnetPhase.ACTIVE -> if (leases > 0) R.string.net_state_active else R.string.net_state_connected
}
