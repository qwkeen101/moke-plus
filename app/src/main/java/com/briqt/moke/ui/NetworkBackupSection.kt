package com.briqt.moke.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.Subscription
import com.briqt.moke.data.SubscriptionUsage
import com.briqt.moke.net.NodeLatency
import com.briqt.moke.ui.theme.MokeShapes
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date

/**
 * 主机编辑页「网络」下面的备用网络（主网络是代理 / 节点时才出现）：
 * 选备用、主用 ① / 备用 ② 两行各带测速、交换按钮、「自动走延迟低的」，以及节点所属订阅的到期与流量。
 * 选了跳板机时调用方不显示它（第一跳用跳板机自己的网络与备用）。
 */
@Composable
internal fun NetworkBackupSection(
    primary: NetworkSummary,
    backupId: String,
    networks: List<NetworkSummary>,
    preferFaster: Boolean,
    latency: Map<String, NodeLatency>,
    subscriptions: List<Subscription>,
    useMosh: Boolean,
    enabled: Boolean,
    onBackup: (String) -> Unit,
    onSwap: () -> Unit,
    onPreferFaster: (Boolean) -> Unit,
    onTestLatency: (List<NetworkSummary>) -> Unit,
) {
    val candidates = networks.filter { it.kind == NetworkKind.PROXY && it.id != primary.id }
    val backup = candidates.firstOrNull { it.id == backupId }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (candidates.isNotEmpty() || backupId.isNotEmpty()) {
            val options = listOf(DropdownOption("", stringResource(R.string.host_backup_none), stringResource(R.string.host_backup_none_desc))) +
                candidates.sortedWith(compareBy({ it.group.isBlank() }, { it.group.lowercase() }, { it.name.lowercase() })).map {
                    DropdownOption(it.id, it.name, networkSubtitle(it))
                }
            RichDropdown(
                label = stringResource(R.string.host_backup_network), options = options, selectedId = backupId,
                onSelect = onBackup, enabled = enabled,
                missingTitle = stringResource(R.string.host_backup_missing),
                supportingText = if (backup == null) stringResource(R.string.host_backup_hint) else null,
            )
        }
        if (backup != null) {
            // 打开时把两边各测一次（只测还没结果的节点），用户一眼能看出哪条通。
            LaunchedEffect(primary.id, primary.revision, backup.id, backup.revision) {
                onTestLatency(listOf(primary, backup).filter { it.isNode && latency[it.id] == null })
            }
            Surface(color = MaterialTheme.colorScheme.surface, shape = MokeShapes.card, modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        RankedNetworkRow(1, primary, latency[primary.id], enabled) { onTestLatency(listOf(primary)) }
                        RankedNetworkRow(2, backup, latency[backup.id], enabled) { onTestLatency(listOf(backup)) }
                    }
                    IconButton(onClick = onSwap, enabled = enabled) {
                        Icon(Icons.Filled.SwapVert, contentDescription = stringResource(R.string.host_backup_swap))
                    }
                }
            }
            FormSwitch(
                label = stringResource(R.string.host_prefer_faster), checked = preferFaster, onChange = onPreferFaster,
                enabled = enabled, hint = stringResource(R.string.host_prefer_faster_hint),
            )
            if (preferFaster && (!primary.isNode || !backup.isNode)) InfoNote(stringResource(R.string.host_prefer_faster_nodes_only))
            if (useMosh && primary.proxyType.carriesUdp && !backup.proxyType.carriesUdp) {
                InfoNote(stringResource(R.string.host_backup_no_udp, backup.name))
            }
        }
        listOfNotNull(primary, backup)
            .mapNotNull { e -> subscriptions.firstOrNull { it.id == e.subscriptionId && e.subscriptionId.isNotEmpty() } }
            .distinctBy { it.id }
            .forEach { SubscriptionUsageRow(it) }
    }
}

/** 一行：序号徽标（① 主用实心、② 备用描边）、名称、测速按钮（节点才有）。 */
@Composable
private fun RankedNetworkRow(rank: Int, entry: NetworkSummary, latency: NodeLatency?, enabled: Boolean, onTest: () -> Unit) {
    val first = rank == 1
    Row(modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        val color = if (first) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
        Box(
            modifier = Modifier.size(22.dp).then(
                if (first) Modifier.background(color, CircleShape) else Modifier.border(1.5.dp, color, CircleShape),
            ),
            contentAlignment = Alignment.Center,
        ) {
            Text(rank.toString(), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                color = if (first) MaterialTheme.colorScheme.surface else color)
        }
        Text(
            entry.name, color = color, fontWeight = if (first) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 12.dp),
        )
        if (entry.isNode) LatencyButton(latency, onTest, enabled = enabled)
    }
}

/** 「订阅到期　12月6日到期 · 剩余 120 GB」；订阅没给流量与到期时间时不显示。 */
@Composable
internal fun SubscriptionUsageRow(subscription: Subscription) {
    val usage = subscription.usage ?: return
    val text = subscriptionUsageText(usage)
    val expired = usage.expired(System.currentTimeMillis())
    Row(modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Filled.CreditCard, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(modifier = Modifier.padding(start = 12.dp)) {
            Text(stringResource(R.string.subscription_usage_title), fontWeight = FontWeight.SemiBold)
            Text(subscription.name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(
            text, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End, maxLines = 2, overflow = TextOverflow.Ellipsis,
            color = if (expired) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).padding(start = 12.dp),
        )
    }
}

/** 「12月6日到期 · 剩余 120.5 GB」；没有总流量时说已用多少。 */
@Composable
internal fun subscriptionUsageText(usage: SubscriptionUsage): String {
    val parts = mutableListOf<String>()
    parts += when {
        usage.expireAt <= 0L -> stringResource(R.string.subscription_no_expiry)
        usage.expired(System.currentTimeMillis()) -> stringResource(R.string.subscription_expired_on, shortDate(usage.expireAt))
        else -> stringResource(R.string.subscription_expires_on, shortDate(usage.expireAt))
    }
    val remaining = usage.remaining
    if (remaining != null) {
        parts += stringResource(R.string.subscription_traffic_left, formatBytes(remaining))
    } else if (usage.used > 0L) {
        parts += stringResource(R.string.subscription_traffic_used, formatBytes(usage.used))
    }
    return parts.joinToString(" · ")
}

/** 按界面语言的短日期：今年内「12月6日」/「Dec 6」，否则带年份。 */
@Composable
internal fun shortDate(millis: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    val year = { m: Long -> Calendar.getInstance().apply { timeInMillis = m }.get(Calendar.YEAR) }
    val skeleton = if (year(millis) == year(System.currentTimeMillis())) "MMMd" else "yMMMd"
    val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, skeleton)
    return SimpleDateFormat(pattern, locale).format(Date(millis))
}
