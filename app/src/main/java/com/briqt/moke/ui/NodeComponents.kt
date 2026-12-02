package com.briqt.moke.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.net.NodeLatency
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.extra
import com.briqt.moke.ui.theme.mokeSwitchColors
import java.text.DateFormat
import java.util.Date

/** VLESS / Trojan 的安全层；Hysteria2 总是 TLS，不用它。 */
internal enum class NodeSecurity { NONE, TLS, REALITY }

/** 节点传输（VLESS / Trojan），取值与 netbridge 一致。 */
internal object NodeTransport {
    const val TCP = "tcp"
    const val WS = "ws"
    const val GRPC = "grpc"
    const val HTTP_UPGRADE = "httpupgrade"
    const val HTTP2 = "http"
    val all = listOf(TCP, WS, GRPC, HTTP_UPGRADE, HTTP2)
}

internal const val FLOW_VISION = "xtls-rprx-vision"
internal const val OBFS_SALAMANDER = "salamander"

/** 编辑页里可选的 uTLS 指纹；空 = 默认（标准 TLS，Reality 下为 chrome）。 */
internal val NODE_FINGERPRINTS = listOf("chrome", "firefox", "safari", "edge", "ios", "android", "random")

/** 已保存的节点按其参数；原本不是节点的条目（新建，或从 SOCKS 等改过来）默认 TLS。 */
internal fun nodeSecurityOf(e: NetworkEntry): NodeSecurity = when {
    e.node.reality -> NodeSecurity.REALITY
    e.node.tls -> NodeSecurity.TLS
    !e.proxyType.isNode -> NodeSecurity.TLS
    else -> NodeSecurity.NONE
}

internal fun transportLabel(t: String): String = when (t) {
    NodeTransport.TCP -> "TCP"
    NodeTransport.WS -> "WebSocket"
    NodeTransport.GRPC -> "gRPC"
    NodeTransport.HTTP_UPGRADE -> "HTTPUpgrade"
    NodeTransport.HTTP2 -> "HTTP/2"
    else -> t
}

@Composable
internal fun latencyText(latency: NodeLatency?): String = when (latency) {
    null -> stringResource(R.string.latency_test)
    NodeLatency.Testing -> stringResource(R.string.latency_testing)
    is NodeLatency.Ok -> stringResource(R.string.latency_ms, latency.millis)
    NodeLatency.Timeout -> stringResource(R.string.latency_timeout)
    is NodeLatency.Failed -> stringResource(R.string.latency_unreachable)
}

@Composable
internal fun latencyColor(latency: NodeLatency?): Color = when (latency) {
    is NodeLatency.Ok -> if (latency.millis < 800) MaterialTheme.extra.ok else MaterialTheme.colorScheme.onSurface
    NodeLatency.Timeout, is NodeLatency.Failed -> MaterialTheme.colorScheme.error
    NodeLatency.Testing, null -> MaterialTheme.colorScheme.primary
}

/** 一个节点的测速按钮：没测过显示测速图标（读屏读「测速」），测完显示毫秒数 / 超时 / 不可达；点它重测。 */
@Composable
internal fun LatencyButton(latency: NodeLatency?, onTest: () -> Unit, enabled: Boolean = true) {
    val testing = latency == NodeLatency.Testing
    val label = latencyText(latency)
    TextButton(
        onClick = onTest,
        enabled = enabled && !testing,
        contentPadding = PaddingValues(horizontal = 8.dp),
        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics { contentDescription = label },
    ) {
        when {
            testing -> CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            latency == null -> Icon(Icons.Filled.Speed, contentDescription = null, modifier = Modifier.size(20.dp),
                tint = if (enabled) latencyColor(null) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
            else -> Text(label, color = latencyColor(latency), fontFamily = if (latency is NodeLatency.Ok) MokeMono else null,
                style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** 「全部测速」与「按延迟排序」。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LatencyToolbar(
    testing: Boolean,
    sortByLatency: Boolean,
    onSort: (Boolean) -> Unit,
    onTestAll: () -> Unit,
    enabled: Boolean = true,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FilledTonalButton(onClick = onTestAll, enabled = enabled && !testing, modifier = Modifier.sizeIn(minHeight = 40.dp)) {
            if (testing) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.latency_testing), modifier = Modifier.padding(start = 8.dp))
            } else {
                Text(stringResource(R.string.latency_test_all))
            }
        }
        FilterChip(selected = sortByLatency, onClick = { onSort(!sortByLatency) }, enabled = enabled,
            label = { Text(stringResource(R.string.latency_sort)) })
    }
}

/** 表单里的开关行（整行可点）。 */
@Composable
internal fun FormSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true, hint: String? = null) {
    Row(
        modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled, colors = mokeSwitchColors())
    }
}

/** 列表里的小分组名。 */
@Composable
internal fun GroupLabel(text: String) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp, top = 4.dp))
}

@Composable
internal fun shortDateTime(millis: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale).format(Date(millis))
}
