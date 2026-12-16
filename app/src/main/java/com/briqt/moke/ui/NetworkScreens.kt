package com.briqt.moke.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.data.ListState
import com.briqt.moke.data.MAX_TAILNET_ENTRIES
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.summary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.NodeSettings
import com.briqt.moke.data.ProxyType
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult
import com.briqt.moke.data.Subscription
import com.briqt.moke.data.uniqueNetworkName
import com.briqt.moke.net.NetworkManager
import com.briqt.moke.net.NodeLatency
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.ui.theme.extra
import com.briqt.moke.ui.theme.mokeFieldBorderColor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Compatibility alias; the data transaction owns the single limit.
const val MAX_TAILNETS = MAX_TAILNET_ENTRIES

/** 编辑页「粘贴链接 → 解析」的结果。 */
private sealed interface LinkOutcome {
    data class Filled(val name: String, val total: Int, val skipped: Int) : LinkOutcome
    data class Error(val message: String) : LinkOutcome
}

enum class TailnetPhase { CHECKING, NOT_LOGGED_IN, CONNECTING, WAITING_BROWSER, WAITING_APPROVAL, EXPIRED, LOGGED_IN, ACTIVE }

fun tailnetPhase(
    e: NetworkSummary,
    live: MokeViewModel.NetworkLive,
    flow: MokeViewModel.LoginFlow?,
    knownPersisted: Boolean = true,
): TailnetPhase {
    val st = live.status[e.id]
    return when {
        st?.state == "Running" && !st.expired -> TailnetPhase.ACTIVE
        st?.state == "NeedsMachineAuth" -> TailnetPhase.WAITING_APPROVAL
        flow != null && flow.url.isNotEmpty() -> TailnetPhase.WAITING_BROWSER
        flow != null && flow.busy -> TailnetPhase.CONNECTING
        st != null && (st.expired || (st.state == "NeedsLogin" && st.everLoggedIn)) -> TailnetPhase.EXPIRED
        st == null && e.id in live.expired -> TailnetPhase.EXPIRED
        live.loggedIn[e.id] == true -> TailnetPhase.LOGGED_IN
        live.loggedIn[e.id] == false || st?.state == "NeedsLogin" -> TailnetPhase.NOT_LOGGED_IN
        knownPersisted -> TailnetPhase.CHECKING
        else -> TailnetPhase.NOT_LOGGED_IN
    }
}

@Composable
fun tailnetPhaseLabel(p: TailnetPhase, leases: Int = 0): String {
    val label = stringResource(tailnetPhaseLabelRes(p, leases))
    return label + if (p == TailnetPhase.ACTIVE && leases > 0) {
        " · " + pluralStringResource(R.plurals.net_connections, leases, leases)
    } else ""
}

@Composable
fun tailnetPhaseColor(p: TailnetPhase): Color = when (p) {
    TailnetPhase.EXPIRED -> MaterialTheme.colorScheme.error
    // 进行中不新增颜色：正文墨色，配合转圈表达。
    TailnetPhase.CONNECTING, TailnetPhase.WAITING_BROWSER, TailnetPhase.WAITING_APPROVAL -> MaterialTheme.colorScheme.onSurface
    TailnetPhase.NOT_LOGGED_IN, TailnetPhase.CHECKING, TailnetPhase.LOGGED_IN -> MaterialTheme.colorScheme.onSurfaceVariant
    TailnetPhase.ACTIVE -> MaterialTheme.extra.ok
}

@Composable
fun networkSubtitle(e: NetworkSummary): String = when (e.kind) {
    NetworkKind.TAILSCALE -> if (e.isOfficialControl) {
        "Tailscale · " + stringResource(R.string.control_official)
    } else {
        stringResource(R.string.control_self_hosted) + " · " + (e.controlUrl.toUri().host ?: e.controlUrl)
    }
    NetworkKind.PROXY -> "${proxyTypeLabel(e.proxyType)} · ${proxyAddressLabel(e.proxyHost, e.proxyPort)}"
}

fun proxyTypeLabel(t: ProxyType): String = when (t) {
    ProxyType.SOCKS5 -> "SOCKS5"
    ProxyType.SOCKS4 -> "SOCKS4"
    ProxyType.HTTP -> "HTTP"
    ProxyType.HTTPS -> "HTTPS"
    ProxyType.VLESS -> "VLESS"
    ProxyType.HYSTERIA2 -> "Hysteria2"
    ProxyType.TROJAN -> "Trojan"
}

/** Authorization URLs go only to the browser, never to logs or the clipboard. */
fun openLoginPage(context: Context, url: String): Boolean {
    val uri = url.toUri()
    return try {
        CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, uri)
        true
    } catch (_: ActivityNotFoundException) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    } catch (_: SecurityException) {
        false
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SubPageTopBar(title: String, onBack: () -> Unit) {
    TopAppBar(
        title = { Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) },
        navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back)) } },
        expandedHeight = MokeDimens.topBarHeight,
        colors = mokeTopBarColors(),
    )
}

@Composable
fun NetworksScreen(
    networks: List<NetworkSummary>,
    live: MokeViewModel.NetworkLive,
    loginFlows: Map<String, MokeViewModel.LoginFlow>,
    onWatch: (Boolean) -> Unit,
    onAdd: (NetworkKind) -> Unit,
    onOpen: (NetworkSummary) -> Unit,
    onBack: () -> Unit,
    networkState: ListState<NetworkSummary> = ListState.Ready(networks),
    onRetry: () -> Unit = {},
    subscriptions: ListState<Subscription> = ListState.Ready(emptyList()),
    latency: Map<String, NodeLatency> = emptyMap(),
    onTestLatency: (List<NetworkSummary>) -> Unit = {},
    onAddSubscription: () -> Unit = {},
    onOpenSubscription: (Subscription) -> Unit = {},
    /** 自动更新失败的原因，按订阅 id。 */
    subscriptionAutoFailures: Map<String, String> = emptyMap(),
) {
    DisposableEffect(Unit) { onWatch(true); onDispose { onWatch(false) } }
    var sortByLatency by rememberSaveable { mutableStateOf(false) }
    val entries = (networkState as? ListState.Ready)?.items.orEmpty()
    val tailnets = entries.filter { it.kind == NetworkKind.TAILSCALE }
    val proxies = entries.filter { it.kind == NetworkKind.PROXY }
    Scaffold(topBar = { SubPageTopBar(stringResource(R.string.menu_network), onBack) }) { padding ->
        CenteredScrollColumn(
            contentPadding = padding,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (networkState) {
                ListState.Loading -> InfoNote(stringResource(R.string.networks_loading))
                ListState.Unreadable -> {
                    InfoNote(stringResource(R.string.networks_unreadable), error = true)
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
                }
                is ListState.Ready -> {
                    InfoNote(stringResource(R.string.network_usage_hint))
                    NetworkSectionHeader(stringResource(R.string.section_tailscale), stringResource(R.string.add_tailnet),
                        { onAdd(NetworkKind.TAILSCALE) }, tailnets.size < MAX_TAILNET_ENTRIES)
                    if (tailnets.size >= MAX_TAILNET_ENTRIES) EmptyHint(stringResource(R.string.tailnet_limit, MAX_TAILNET_ENTRIES))
                    if (tailnets.isEmpty()) EmptyHint(stringResource(R.string.tailscale_empty))
                    tailnets.forEach { e ->
                        val phase = tailnetPhase(e, live, loginFlows[e.id])
                        NetworkCard(e, tailnetPhaseLabel(phase, live.leases[e.id] ?: 0), tailnetPhaseColor(phase)) { onOpen(e) }
                    }
                    NetworkSectionHeader(stringResource(R.string.section_proxy), stringResource(R.string.add_proxy), { onAdd(NetworkKind.PROXY) })
                    if (proxies.isEmpty()) EmptyHint(stringResource(R.string.proxy_empty))
                    val nodes = proxies.filter { it.isNode }
                    if (nodes.isNotEmpty()) LatencyToolbar(
                        testing = nodes.any { latency[it.id] == NodeLatency.Testing },
                        sortByLatency = sortByLatency,
                        onSort = { sortByLatency = it },
                        onTestAll = { onTestLatency(nodes) },
                    )
                    val subscriptionList = (subscriptions as? ListState.Ready)?.items.orEmpty()
                    val subscriptionNames = subscriptionList.associate { it.id to it.name }
                    proxyGroups(proxies).forEach { (group, items) ->
                        if (group != null) GroupLabel(group.ifEmpty { stringResource(R.string.proxy_group_none) })
                        val ordered = if (sortByLatency) sortedByLatency(items) { latency[it.id] } else items
                        ordered.forEach { e ->
                            val leases = live.leases[e.id] ?: 0
                            NetworkCard(
                                e, if (leases > 0) activeLabel(leases) else null, MaterialTheme.extra.ok,
                                note = subscriptionNames[e.subscriptionId]?.let { stringResource(R.string.proxy_from_subscription, it) },
                                stale = e.stale,
                                latency = latency[e.id],
                                onTest = if (e.isNode) ({ onTestLatency(listOf(e)) }) else null,
                            ) { onOpen(e) }
                        }
                    }
                    NetworkSectionHeader(stringResource(R.string.section_subscriptions), stringResource(R.string.add_subscription), onAddSubscription,
                        subscriptions is ListState.Ready)
                    when (subscriptions) {
                        ListState.Loading -> Unit
                        ListState.Unreadable -> InfoNote(stringResource(R.string.subscriptions_unreadable), error = true)
                        is ListState.Ready -> {
                            if (subscriptionList.isEmpty()) EmptyHint(stringResource(R.string.subscription_empty))
                            subscriptionList.forEach { s ->
                                val owned = proxies.filter { it.subscriptionId == s.id }
                                SubscriptionCard(s, owned.size, owned.count { it.stale }, subscriptionAutoFailures[s.id]) { onOpenSubscription(s) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NetworkSectionHeader(title: String, addText: String, onAdd: () -> Unit, enabled: Boolean = true) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f).padding(start = 16.dp))
        TextButton(onClick = onAdd, enabled = enabled, contentPadding = PaddingValues(horizontal = 8.dp),
            modifier = Modifier.weight(1f, fill = false).sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
            Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(addText, modifier = Modifier.padding(start = 6.dp))
        }
    }
}

@Composable
private fun activeLabel(leases: Int): String = stringResource(R.string.net_state_active) +
    if (leases > 0) " · " + pluralStringResource(R.plurals.net_connections, leases, leases) else ""

@Composable
private fun EmptyHint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
}

@Composable
private fun NetworkCard(
    e: NetworkSummary,
    status: String?,
    statusColor: Color,
    note: String? = null,
    stale: Boolean = false,
    latency: NodeLatency? = null,
    onTest: (() -> Unit)? = null,
    onClick: () -> Unit,
) {

    Card(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick), shape = MokeShapes.card,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Row(modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(e.name, fontWeight = FontWeight.SemiBold)
                Text(networkSubtitle(e), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = if (e.kind == NetworkKind.PROXY) MokeMono else null)
                if (note != null) Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (status != null || stale) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (status != null) MokeBadge(status, statusColor)
                    if (stale) MokeBadge(stringResource(R.string.node_stale), MaterialTheme.colorScheme.error)
                }
            }
            if (onTest != null) LatencyButton(latency, onTest)
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp))
        }
    }
}

@Composable
private fun SubscriptionCard(s: Subscription, saved: Int, stale: Int, autoFailure: String?, onClick: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick), shape = MokeShapes.card,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(s.name, fontWeight = FontWeight.SemiBold)
                val updated = if (s.updatedAt > 0) stringResource(R.string.subscription_updated_at, shortDateTime(s.updatedAt))
                    else stringResource(R.string.subscription_never_updated)
                val auto = if (s.autoUpdateHours > 0) " · " + stringResource(R.string.subscription_auto_update_every, s.autoUpdateHours) else ""
                Text(stringResource(R.string.subscription_saved_nodes, saved) + " · " + updated + auto,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                s.usage?.let { usage ->
                    Text(subscriptionUsageText(usage), style = MaterialTheme.typography.bodySmall,
                        color = if (usage.expired(System.currentTimeMillis())) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                autoFailure?.let {
                    Text(stringResource(R.string.subscription_auto_update_failed, it), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }
                if (stale > 0) MokeBadge(stringResource(R.string.subscription_stale_count, stale), MaterialTheme.colorScheme.error)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp))
        }
    }
}

/** Save and login both await durable storage; only login stays on this page after success. */
@Composable
fun NetworkEditScreen(
    kind: NetworkKind,
    initial: NetworkEntry?,
    networks: List<NetworkSummary>,
    live: MokeViewModel.NetworkLive,
    loginFlows: Map<String, MokeViewModel.LoginFlow>,
    hostsUsing: (String) -> Int,
    moshHostsUsing: (String) -> Int,
    liveSessionsUsing: (String) -> Int,
    onWatch: (Boolean) -> Unit,
    onSave: suspend (NetworkEntry, Boolean) -> StoreResult<NetworkEntry>,
    onLogin: suspend (NetworkEntry, String, Boolean) -> StoreResult<NetworkEntry>,
    onReopenLogin: (String) -> Unit,
    onCancelLogin: (NetworkEntry) -> Unit,
    onLogout: suspend (NetworkEntry) -> StoreResult<Unit>,
    onDelete: suspend (NetworkEntry) -> StoreResult<Unit>,
    onClose: (savedId: String?) -> Unit,
    networkState: ListState<NetworkSummary> = ListState.Ready(networks),
    onRetryNetworks: () -> Unit = {},
    subscriptions: List<Subscription> = emptyList(),
    latency: Map<String, NodeLatency> = emptyMap(),
    onTestLatency: (String, NetworkEntry) -> Unit = { _, _ -> },
    onClearLatency: (String) -> Unit = {},
    onParseLink: suspend (String) -> MokeViewModel.NodeParse = { MokeViewModel.NodeParse.Failed("") },
) {
    DisposableEffect(Unit) { onWatch(true); onDispose { onWatch(false) } }
    val base = remember { initial ?: NetworkEntry(kind = kind) }
    val id = base.id
    val draftLatencyKey = "draft:$id"
    DisposableEffect(id) { onDispose { onClearLatency(draftLatencyKey) } }
    var savedEntry by remember(id) { mutableStateOf(initial) }
    var name by remember(id) { mutableStateOf(base.name) }
    var official by remember(id) { mutableStateOf(base.kind != NetworkKind.TAILSCALE || base.isOfficialControl) }
    var controlUrl by remember(id) { mutableStateOf(if (base.isOfficialControl) "" else base.controlUrl) }
    val defaultDeviceName = remember(id) { NetworkManager.defaultDeviceName() }
    var deviceName by remember(id) { mutableStateOf(base.deviceName.ifBlank { if (initial == null) defaultDeviceName else "" }) }
    var useAuthKey by remember(id) { mutableStateOf(false) }
    var authKey by remember(id) { mutableStateOf("") }
    var proxyType by remember(id) { mutableStateOf(base.proxyType) }
    var proxyHost by remember(id) { mutableStateOf(base.proxyHost) }
    var proxyPort by remember(id) { mutableStateOf(if (initial == null) defaultPort(base.proxyType).toString() else base.proxyPort.toString()) }
    var username by remember(id) { mutableStateOf(base.username) }
    var password by remember(id) { mutableStateOf(base.password) }
    var showPassword by remember(id) { mutableStateOf(false) }
    var extraCa by remember(id) { mutableStateOf(base.extraCaPem) }
    // VLESS / Hysteria2 / Trojan
    val node0 = base.node
    var group by remember(id) { mutableStateOf(base.group) }
    var uuid by remember(id) { mutableStateOf(node0.uuid) }
    var security by remember(id) { mutableStateOf(nodeSecurityOf(base)) }
    var vision by remember(id) { mutableStateOf(node0.flow.isNotEmpty()) }
    var sni by remember(id) { mutableStateOf(node0.sni) }
    var insecure by remember(id) { mutableStateOf(node0.insecure) }
    var alpn by remember(id) { mutableStateOf(node0.alpn.joinToString(",")) }
    var fingerprint by remember(id) { mutableStateOf(node0.fingerprint) }
    var realityKey by remember(id) { mutableStateOf(node0.realityPublicKey) }
    var shortId by remember(id) { mutableStateOf(node0.realityShortId) }
    var transport by remember(id) { mutableStateOf(node0.transport.ifEmpty { NodeTransport.TCP }) }
    var path by remember(id) { mutableStateOf(node0.path) }
    var transportHost by remember(id) { mutableStateOf(node0.transportHost) }
    var serviceName by remember(id) { mutableStateOf(node0.serviceName) }
    var obfs by remember(id) { mutableStateOf(node0.obfs.isNotEmpty() || node0.obfsPassword.isNotEmpty()) }
    var obfsPassword by remember(id) { mutableStateOf(node0.obfsPassword) }
    var hopPorts by remember(id) { mutableStateOf(node0.ports) }
    var hopInterval by remember(id) { mutableStateOf(node0.hopInterval.takeIf { it > 0 }?.toString().orEmpty()) }
    var pin by remember(id) { mutableStateOf(node0.pinSha256) }
    var upMbps by remember(id) { mutableStateOf(node0.upMbps.takeIf { it > 0 }?.toString().orEmpty()) }
    var downMbps by remember(id) { mutableStateOf(node0.downMbps.takeIf { it > 0 }?.toString().orEmpty()) }
    var link by remember(id) { mutableStateOf("") }
    var linkOutcome by remember(id) { mutableStateOf<LinkOutcome?>(null) }
    var parsing by remember(id) { mutableStateOf(false) }
    var confirmDelete by remember(id) { mutableStateOf(false) }
    var confirmLogout by remember(id) { mutableStateOf(false) }
    var submitted by remember(id) { mutableStateOf(false) }
    var authSubmitted by remember(id) { mutableStateOf(false) }
    var submitting by remember(id) { mutableStateOf(false) }
    var failure by remember(id) { mutableStateOf<StoreFailure?>(null) }
    var actionFailure by remember(id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val targets = remember(id) { List(23) { EditorTarget() } }
    val entries = (networkState as? ListState.Ready)?.items.orEmpty()
    val atLimit = savedEntry == null && kind == NetworkKind.TAILSCALE && entries.count { it.kind == NetworkKind.TAILSCALE } >= MAX_TAILNET_ENTRIES
    val nameError = when {
        name.isBlank() -> stringResource(R.string.form_name_required)
        FormValidation.duplicateName(name, id, kind, entries) -> stringResource(R.string.network_name_duplicate)
        else -> null
    }
    val urlError = if (kind == NetworkKind.TAILSCALE && !official && !FormValidation.controlUrl(controlUrl)) stringResource(R.string.control_url_invalid) else null
    val deviceError = if (kind == NetworkKind.TAILSCALE && !FormValidation.deviceName(deviceName, defaultDeviceName)) stringResource(R.string.device_name_invalid) else null
    val hostError = if (kind == NetworkKind.PROXY && !FormValidation.proxyHost(proxyHost)) stringResource(R.string.form_host_invalid) else null
    val portValue = FormValidation.port(proxyPort)
    val portError = if (kind == NetworkKind.PROXY && portValue == null) stringResource(R.string.form_port_invalid) else null
    val isNode = kind == NetworkKind.PROXY && proxyType.isNode
    val vless = isNode && proxyType == ProxyType.VLESS
    val hy2 = isNode && proxyType == ProxyType.HYSTERIA2
    val streamTls = isNode && !hy2 && security != NodeSecurity.NONE
    val reality = vless && security == NodeSecurity.REALITY
    val pathTransport = isNode && !hy2 && transport in listOf(NodeTransport.WS, NodeTransport.HTTP_UPGRADE, NodeTransport.HTTP2)
    val userError = if (kind == NetworkKind.PROXY && !isNode && !FormValidation.proxyCredential(username, proxyType, true)) stringResource(R.string.proxy_username_invalid) else null
    val passwordError = when {
        kind != NetworkKind.PROXY || proxyType == ProxyType.SOCKS4 || proxyType == ProxyType.VLESS -> null
        isNode -> if (FormValidation.nodePassword(password)) null else stringResource(R.string.node_password_invalid)
        else -> if (FormValidation.proxyCredential(password, proxyType, false)) null else stringResource(R.string.proxy_password_invalid)
    }
    val uuidError = if (vless && !FormValidation.nodeUuid(uuid)) stringResource(R.string.node_uuid_invalid) else null
    val realityKeyError = if (reality && !FormValidation.realityPublicKey(realityKey)) stringResource(R.string.node_reality_key_invalid) else null
    val shortIdError = if (reality && !FormValidation.realityShortId(shortId)) stringResource(R.string.node_short_id_invalid) else null
    val sniError = if ((streamTls || hy2) && !FormValidation.serverName(sni)) stringResource(R.string.node_sni_invalid) else null
    val obfsError = if (hy2 && obfs && !FormValidation.nodePassword(obfsPassword)) stringResource(R.string.node_obfs_password_invalid) else null
    val hopPortsError = if (hy2 && !FormValidation.hopPorts(hopPorts)) stringResource(R.string.node_ports_invalid) else null
    val hopIntervalError = if (hy2 && hopPorts.isNotBlank() && !FormValidation.hopInterval(hopInterval)) stringResource(R.string.node_hop_interval_invalid) else null
    val pinError = if (hy2 && !FormValidation.certificatePin(pin)) stringResource(R.string.node_pin_invalid) else null
    val upError = if (hy2 && !FormValidation.mbps(upMbps)) stringResource(R.string.node_mbps_invalid) else null
    val downError = if (hy2 && !FormValidation.mbps(downMbps)) stringResource(R.string.node_mbps_invalid) else null
    val alpnError = if ((streamTls || hy2) && !FormValidation.alpn(alpn)) stringResource(R.string.node_alpn_invalid) else null
    val transportHostError = if (pathTransport && !FormValidation.splitList(transportHost).all(FormValidation::serverName)) stringResource(R.string.node_transport_host_invalid) else null
    val caValid = remember(extraCa, proxyType, kind) { kind != NetworkKind.PROXY || proxyType != ProxyType.HTTPS || FormValidation.extraCa(extraCa) }
    val caError = if (!caValid) stringResource(R.string.extra_ca_invalid) else null
    val authError = if (authKey.isBlank() || !FormValidation.authKey(authKey)) stringResource(R.string.auth_key_invalid) else null
    // Positions are editor target indexes: 8 is the auth key and 9 the page notice, so node fields start at 10.
    val errors = listOf(nameError, urlError, deviceError, hostError, portError, userError, passwordError, caError, null, null,
        uuidError, realityKeyError, shortIdError, sniError, obfsError, hopPortsError, hopIntervalError, pinError, upError, downError,
        alpnError, transportHostError)
    fun rawDraft() = listOf(name, official, controlUrl, deviceName, proxyType, proxyHost, proxyPort, username, password, extraCa, authKey,
        group, uuid, security, vision, sni, insecure, alpn, fingerprint, realityKey, shortId, transport, path, transportHost, serviceName,
        obfs, obfsPassword, hopPorts, hopInterval, pin, upMbps, downMbps)
    fun nodeDraft(): NodeSettings = when (proxyType) {
        ProxyType.VLESS, ProxyType.TROJAN -> {
            val tlsOn = security != NodeSecurity.NONE
            val isReality = proxyType == ProxyType.VLESS && security == NodeSecurity.REALITY
            val withPath = transport in listOf(NodeTransport.WS, NodeTransport.HTTP_UPGRADE, NodeTransport.HTTP2)
            NodeSettings(
                uuid = if (proxyType == ProxyType.VLESS) uuid.trim() else "",
                flow = if (proxyType == ProxyType.VLESS && vision && tlsOn && transport == NodeTransport.TCP) FLOW_VISION else "",
                tls = tlsOn,
                sni = if (tlsOn) sni.trim() else "",
                insecure = tlsOn && !isReality && insecure,
                alpn = if (tlsOn) FormValidation.splitList(alpn) else emptyList(),
                fingerprint = if (tlsOn) fingerprint else "",
                realityPublicKey = if (isReality) realityKey.trim() else "",
                realityShortId = if (isReality) shortId.trim().lowercase() else "",
                transport = transport,
                path = if (withPath) path.trim() else "",
                transportHost = if (withPath) FormValidation.splitList(transportHost).joinToString(",") else "",
                serviceName = if (transport == NodeTransport.GRPC) serviceName.trim() else "",
            )
        }
        ProxyType.HYSTERIA2 -> NodeSettings(
            tls = true,
            sni = sni.trim(),
            insecure = insecure,
            alpn = FormValidation.splitList(alpn),
            obfs = if (obfs) OBFS_SALAMANDER else "",
            obfsPassword = if (obfs) obfsPassword else "",
            ports = hopPorts.trim().replace(" ", ""),
            hopInterval = if (hopPorts.isBlank()) 0 else hopInterval.trim().toIntOrNull() ?: 0,
            pinSha256 = pin.trim().replace(":", "").lowercase(),
            upMbps = upMbps.trim().toIntOrNull() ?: 0,
            downMbps = downMbps.trim().toIntOrNull() ?: 0,
        )
        else -> NodeSettings()
    }
    /** 把解析出的节点填进表单；用户已经填了名称就不改名称。 */
    fun applyParsed(p: NetworkEntry) {
        if (name.isBlank()) {
            val taken = entries.filter { it.kind == NetworkKind.PROXY && it.id != id }.map { it.name.trim().lowercase() }.toMutableSet()
            name = uniqueNetworkName(p.name.ifBlank { proxyAddressLabel(p.proxyHost, p.proxyPort) }, taken)
        }
        proxyType = p.proxyType
        proxyHost = p.proxyHost
        proxyPort = p.proxyPort.toString()
        username = ""
        password = p.password
        val n = p.node
        uuid = n.uuid
        security = when { n.reality -> NodeSecurity.REALITY; n.tls -> NodeSecurity.TLS; else -> NodeSecurity.NONE }
        vision = n.flow.isNotEmpty()
        sni = n.sni
        insecure = n.insecure
        alpn = n.alpn.joinToString(",")
        fingerprint = n.fingerprint
        realityKey = n.realityPublicKey
        shortId = n.realityShortId
        transport = n.transport.ifEmpty { NodeTransport.TCP }
        path = n.path
        transportHost = n.transportHost
        serviceName = n.serviceName
        obfs = n.obfs.isNotEmpty()
        obfsPassword = n.obfsPassword
        hopPorts = n.ports
        hopInterval = n.hopInterval.takeIf { it > 0 }?.toString().orEmpty()
        pin = n.pinSha256
        upMbps = n.upMbps.takeIf { it > 0 }?.toString().orEmpty()
        downMbps = n.downMbps.takeIf { it > 0 }?.toString().orEmpty()
    }
    var baseline by remember(id) { mutableStateOf(rawDraft()) }
    fun current(): NetworkEntry = when (kind) {
        NetworkKind.TAILSCALE -> (savedEntry ?: base).copy(name = name.trim(), kind = kind,
            controlUrl = if (official) NetworkEntry.OFFICIAL_CONTROL_URL else controlUrl.trim(), deviceName = deviceName.trim())
        NetworkKind.PROXY -> (savedEntry ?: base).copy(name = name.trim(), kind = kind, proxyType = proxyType,
            proxyHost = proxyHost.trim(), proxyPort = requireNotNull(portValue), username = if (proxyType.isNode) "" else username,
            password = if (proxyType == ProxyType.SOCKS4 || proxyType == ProxyType.VLESS) "" else password,
            extraCaPem = if (proxyType == ProxyType.HTTPS) extraCa.trim() else "",
            node = nodeDraft(), group = group.trim())
    }
    fun parseLink() {
        val text = link.trim()
        if (parsing || submitting || text.isEmpty()) return
        parsing = true
        linkOutcome = null
        scope.launch {
            try {
                linkOutcome = when (val result = onParseLink(text)) {
                    is MokeViewModel.NodeParse.Ok -> {
                        val first = result.nodes.first().entry
                        applyParsed(first)
                        link = ""
                        LinkOutcome.Filled(first.name.ifBlank { proxyAddressLabel(first.proxyHost, first.proxyPort) }, result.nodes.size, result.skipped)
                    }
                    is MokeViewModel.NodeParse.Failed -> LinkOutcome.Error(result.message)
                }
            } finally { parsing = false }
        }
    }
    fun testDraft() {
        submitted = true
        val first = errors.indexOfFirst { it != null }
        if (first >= 0) { scope.launch { targets[first].reveal() }; return }
        onTestLatency(draftLatencyKey, current())
    }
    fun submit(login: Boolean = false, useKey: Boolean = false) {
        if (submitting) return
        submitted = true
        authSubmitted = useKey
        if (networkState !is ListState.Ready || atLimit) {
            scope.launch { targets[9].reveal(false) }
            return
        }
        val first = errors.indexOfFirst { it != null }.let { if (it < 0 && useKey && authError != null) 8 else it }
        if (first >= 0) { scope.launch { targets[first].reveal() }; return }
        val draft = current()
        actionFailure = false
        val editing = savedEntry != null
        val key = if (useKey) authKey.trim() else ""
        submitting = true
        failure = null
        scope.launch {
            try {
                val result = if (login) onLogin(draft, key, editing) else onSave(draft, editing)
                currentCoroutineContext().ensureActive()
                when (result) {
                    is StoreResult.Saved -> {
                        savedEntry = result.value
                        if (login) { authKey = ""; authSubmitted = false; baseline = rawDraft() }
                        else onClose(result.value.id)
                    }
                    is StoreResult.Failed -> { failure = result.reason; targets[9].reveal(false) }
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) { failure = StoreFailure.IO; targets[9].reveal(false)
            } finally { submitting = false }
        }
    }
    fun storedAction(delete: Boolean) {
        val entry = savedEntry ?: return
        if (submitting) return
        actionFailure = true
        submitting = true
        failure = null
        scope.launch {
            try {
                val result = if (delete) onDelete(entry) else onLogout(entry)
                currentCoroutineContext().ensureActive()
                when (result) {
                    is StoreResult.Saved -> if (delete) onClose(null)
                    is StoreResult.Failed -> { failure = result.reason; targets[9].reveal(false) }
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) { failure = StoreFailure.IO; targets[9].reveal(false)
            } finally { submitting = false }
        }
    }
    val flow = loginFlows[id]
    val phase = if (kind == NetworkKind.TAILSCALE) tailnetPhase((savedEntry ?: base).summary(), live, flow, knownPersisted = savedEntry != null) else null
    val controlLocked = !base.summary().invalidControl && phase != null && phase != TailnetPhase.NOT_LOGGED_IN
    val title = stringResource(when {
        savedEntry != null && kind == NetworkKind.TAILSCALE -> R.string.network_edit_tailnet
        savedEntry != null -> R.string.network_edit_proxy
        kind == NetworkKind.TAILSCALE -> R.string.network_new_tailnet
        else -> R.string.network_new_proxy
    })
    EditorScaffold(title, rawDraft() != baseline, submitting, onLeave = { onClose(savedEntry?.id) }, onSave = { submit() },
        submittingLabel = if (actionFailure) R.string.action_working else R.string.action_saving) { padding ->
        CenteredScrollColumn(
            contentPadding = padding,
            extraContainerModifier = Modifier.consumeWindowInsets(padding).imePadding(),
            innerPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.editorTarget(targets[9])) {
                failure?.let { InfoNote(stringResource(if (actionFailure) R.string.form_action_failed else R.string.store_save_failed) + "\n" + stringResource(storeFailureMessage(it)), error = true) }
                when (networkState) {
                    ListState.Loading -> InfoNote(stringResource(R.string.networks_loading))
                    ListState.Unreadable -> {
                        InfoNote(stringResource(R.string.networks_unreadable), error = true)
                        TextButton(onClick = onRetryNetworks, enabled = !submitting) { Text(stringResource(R.string.action_retry)) }
                    }
                    is ListState.Ready -> if (atLimit) InfoNote(stringResource(R.string.tailnet_limit, MAX_TAILNET_ENTRIES), error = true)
                }
            }
            FormTextField(name, { name = it }, stringResource(R.string.field_name_required), error = nameError, submitted = submitted,
                enabled = !submitting, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), modifier = Modifier.editorTarget(targets[0]))
            when (kind) {
                NetworkKind.TAILSCALE -> {
                    LabeledChoices(stringResource(R.string.field_control), listOf(stringResource(R.string.control_official), stringResource(R.string.control_self_hosted)),
                        if (official) 0 else 1, { official = it == 0 }, enabled = !controlLocked && !submitting)
                    if (!official) FormTextField(controlUrl, { controlUrl = it }, stringResource(R.string.field_control_url), error = urlError,
                        submitted = submitted, enabled = !controlLocked && !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next), modifier = Modifier.editorTarget(targets[1]))
                    if (controlLocked) InfoNote(stringResource(R.string.control_locked_note))
                    FormTextField(deviceName, { deviceName = it }, stringResource(R.string.field_device_name), error = deviceError, submitted = submitted,
                        hint = stringResource(R.string.device_name_hint), enabled = !submitting, modifier = Modifier.editorTarget(targets[2]))
                    TailnetLoginPanel(phase!!, live.status[id], live.leases[id] ?: 0, flow, official, !submitting,
                        useAuthKey, authKey, { authKey = it }, { useAuthKey = it },
                        saveBeforeLogin = tailnetLoginRequiresSave(savedEntry, current()),
                        authError = authError, authSubmitted = authSubmitted, authTarget = targets[8],
                        onLogin = { useKey -> submit(login = true, useKey = useKey) }, onReopen = { onReopenLogin(id) },
                        onCancel = { onCancelLogin(savedEntry ?: base) }, onLogout = { confirmLogout = true })
                }
                NetworkKind.PROXY -> {
                    val revealToggle: @Composable () -> Unit = {
                        IconButton(onClick = { showPassword = !showPassword }) {
                            Icon(if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, contentDescription = stringResource(if (showPassword) R.string.action_hide else R.string.action_reveal))
                        }
                    }
                    val secretTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation()
                    LabeledChoices(stringResource(R.string.field_proxy_type), ProxyType.entries.map(::proxyTypeLabel), proxyType.ordinal, {
                        val next = ProxyType.entries[it]
                        proxyPort = changedProxyPort(proxyPort, proxyType, next)
                        if (next.isNode && !proxyType.isNode && security == NodeSecurity.NONE) security = NodeSecurity.TLS
                        proxyType = next
                    }, enabled = !submitting)
                    if (proxyType.isNode || savedEntry == null) {
                        FormTextField(link, { link = it; linkOutcome = null }, stringResource(R.string.node_link_field), hint = stringResource(R.string.node_link_hint),
                            enabled = !submitting && !parsing, singleLine = false, maxLines = 4,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.editorTarget(targets[22]))
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(onClick = { parseLink() }, enabled = link.isNotBlank() && !submitting && !parsing) {
                                Text(stringResource(R.string.action_parse))
                            }
                            if (parsing) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                        when (val outcome = linkOutcome) {
                            null -> Unit
                            is LinkOutcome.Error -> InfoNote(outcome.message, error = true)
                            is LinkOutcome.Filled -> InfoNote(listOfNotNull(
                                stringResource(R.string.node_link_filled, outcome.name),
                                if (outcome.total > 1) stringResource(R.string.node_link_multiple, outcome.total) else null,
                                if (outcome.skipped > 0) stringResource(R.string.node_parse_skipped, outcome.skipped) else null,
                            ).joinToString("\n"))
                        }
                    }
                    FormTextField(proxyHost, { proxyHost = it }, stringResource(if (isNode) R.string.field_node_host else R.string.field_proxy_host), error = hostError, submitted = submitted,
                        enabled = !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next), modifier = Modifier.editorTarget(targets[3]))
                    FormTextField(proxyPort, { proxyPort = it }, stringResource(R.string.field_port), error = portError, submitted = submitted,
                        enabled = !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), modifier = Modifier.editorTarget(targets[4]))
                    if (!isNode) {
                        FormTextField(username, { username = it }, stringResource(if (proxyType == ProxyType.SOCKS4) R.string.field_user_id_optional else R.string.field_proxy_username),
                            error = userError, submitted = submitted, enabled = !submitting, modifier = Modifier.editorTarget(targets[5]))
                        if (proxyType != ProxyType.SOCKS4) FormTextField(password, { password = it }, stringResource(R.string.field_proxy_password),
                            error = passwordError, submitted = submitted, enabled = !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.editorTarget(targets[6]),
                            visualTransformation = secretTransformation, trailingIcon = revealToggle)
                        if (proxyType == ProxyType.HTTP && (username.isNotEmpty() || password.isNotEmpty())) InfoNote(stringResource(R.string.proxy_http_plaintext_note))
                        if (proxyType == ProxyType.HTTPS) FormTextField(extraCa, { extraCa = it }, stringResource(R.string.field_extra_ca),
                            error = caError, submitted = submitted, hint = stringResource(R.string.extra_ca_hint), singleLine = false, minLines = 2, maxLines = 6,
                            enabled = !submitting, modifier = Modifier.editorTarget(targets[7]))
                    } else if (vless) {
                        FormTextField(uuid, { uuid = it }, stringResource(R.string.field_node_uuid), error = uuidError, submitted = submitted, enabled = !submitting,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.editorTarget(targets[10]),
                            visualTransformation = secretTransformation, trailingIcon = revealToggle)
                    } else {
                        FormTextField(password, { password = it }, stringResource(R.string.field_node_password), error = passwordError, submitted = submitted, enabled = !submitting,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.editorTarget(targets[6]),
                            visualTransformation = secretTransformation, trailingIcon = revealToggle)
                    }
                    if (isNode && !hy2) {
                        val options = if (vless) listOf(NodeSecurity.NONE, NodeSecurity.TLS, NodeSecurity.REALITY) else listOf(NodeSecurity.TLS, NodeSecurity.NONE)
                        val labels = options.map { when (it) {
                            NodeSecurity.NONE -> stringResource(R.string.node_security_none)
                            NodeSecurity.TLS -> "TLS"
                            NodeSecurity.REALITY -> "Reality"
                        } }
                        val shown = options.indexOf(security).takeIf { it >= 0 } ?: options.indexOf(NodeSecurity.TLS)
                        LabeledChoices(stringResource(R.string.field_node_security), labels, shown, { security = options[it] }, enabled = !submitting)
                        if (!streamTls) InfoNote(stringResource(R.string.node_plaintext_note))
                    }
                    if (streamTls || hy2) {
                        FormTextField(sni, { sni = it }, stringResource(R.string.field_node_sni), error = sniError, submitted = submitted,
                            hint = stringResource(if (reality) R.string.node_reality_sni_hint else R.string.node_sni_hint), enabled = !submitting,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next), modifier = Modifier.editorTarget(targets[13]))
                    }
                    if (reality) {
                        FormTextField(realityKey, { realityKey = it }, stringResource(R.string.field_reality_public_key), error = realityKeyError, submitted = submitted,
                            enabled = !submitting, modifier = Modifier.editorTarget(targets[11]))
                        FormTextField(shortId, { shortId = it }, stringResource(R.string.field_reality_short_id), error = shortIdError, submitted = submitted,
                            hint = stringResource(R.string.node_short_id_hint), enabled = !submitting, modifier = Modifier.editorTarget(targets[12]))
                    }
                    if (streamTls) {
                        val values = listOf("") + NODE_FINGERPRINTS + listOfNotNull(fingerprint.takeIf { it.isNotEmpty() && it !in NODE_FINGERPRINTS })
                        val labels = values.map { if (it.isEmpty()) stringResource(if (reality) R.string.node_fingerprint_default_chrome else R.string.node_fingerprint_default) else it }
                        LabeledChoices(stringResource(R.string.field_node_fingerprint), labels, values.indexOf(fingerprint).coerceAtLeast(0),
                            { fingerprint = values[it] }, enabled = !submitting)
                    }
                    if (streamTls || hy2) {
                        FormTextField(alpn, { alpn = it }, stringResource(R.string.field_node_alpn), error = alpnError, submitted = submitted,
                            hint = stringResource(if (hy2) R.string.node_alpn_hint_hy2 else R.string.node_alpn_hint), enabled = !submitting, modifier = Modifier.editorTarget(targets[20]))
                        if (!reality) FormSwitch(stringResource(R.string.field_node_insecure), insecure, { insecure = it }, enabled = !submitting,
                            hint = stringResource(R.string.node_insecure_hint))
                        if (insecure && !reality && !(hy2 && pin.isNotBlank())) InfoNote(stringResource(R.string.node_insecure_warning), error = true)
                    }
                    if (isNode && !hy2) {
                        LabeledChoices(stringResource(R.string.field_node_transport), NodeTransport.all.map(::transportLabel),
                            NodeTransport.all.indexOf(transport).coerceAtLeast(0), { transport = NodeTransport.all[it] }, enabled = !submitting)
                        if (pathTransport) {
                            FormTextField(path, { path = it }, stringResource(R.string.field_node_path), submitted = submitted,
                                hint = stringResource(if (transport == NodeTransport.WS) R.string.node_ws_path_hint else R.string.node_path_hint), enabled = !submitting)
                            FormTextField(transportHost, { transportHost = it }, stringResource(R.string.field_node_transport_host), error = transportHostError, submitted = submitted,
                                hint = stringResource(if (transport == NodeTransport.HTTP2) R.string.node_h2_host_hint else R.string.node_transport_host_hint),
                                enabled = !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.editorTarget(targets[21]))
                        }
                        if (transport == NodeTransport.GRPC) FormTextField(serviceName, { serviceName = it }, stringResource(R.string.field_node_service_name),
                            submitted = submitted, enabled = !submitting)
                        if (vless && streamTls && transport == NodeTransport.TCP) {
                            LabeledChoices(stringResource(R.string.field_node_flow), listOf(stringResource(R.string.node_flow_none), FLOW_VISION),
                                if (vision) 1 else 0, { vision = it == 1 }, enabled = !submitting)
                        }
                    }
                    if (hy2) {
                        FormTextField(pin, { pin = it }, stringResource(R.string.field_node_pin), error = pinError, submitted = submitted,
                            hint = stringResource(R.string.node_pin_hint), enabled = !submitting, modifier = Modifier.editorTarget(targets[17]))
                        FormSwitch(stringResource(R.string.field_node_obfs), obfs, { obfs = it }, enabled = !submitting, hint = stringResource(R.string.node_obfs_hint))
                        if (obfs) FormTextField(obfsPassword, { obfsPassword = it }, stringResource(R.string.field_node_obfs_password), error = obfsError, submitted = submitted,
                            enabled = !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.editorTarget(targets[14]),
                            visualTransformation = secretTransformation, trailingIcon = revealToggle)
                        FormTextField(hopPorts, { hopPorts = it }, stringResource(R.string.field_node_ports), error = hopPortsError, submitted = submitted,
                            hint = stringResource(R.string.node_ports_hint), enabled = !submitting, modifier = Modifier.editorTarget(targets[15]))
                        if (hopPorts.isNotBlank()) FormTextField(hopInterval, { hopInterval = it }, stringResource(R.string.field_node_hop_interval), error = hopIntervalError,
                            submitted = submitted, hint = stringResource(R.string.node_hop_interval_hint), enabled = !submitting,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.editorTarget(targets[16]))
                        FormTextField(upMbps, { upMbps = it }, stringResource(R.string.field_node_up), error = upError, submitted = submitted,
                            hint = stringResource(R.string.node_bandwidth_hint), enabled = !submitting,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.editorTarget(targets[18]))
                        FormTextField(downMbps, { downMbps = it }, stringResource(R.string.field_node_down), error = downError, submitted = submitted,
                            enabled = !submitting, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.editorTarget(targets[19]))
                    }
                    FormTextField(group, { group = it }, stringResource(R.string.field_proxy_group), hint = stringResource(R.string.proxy_group_hint), enabled = !submitting)
                    val groupNames = proxyGroupNames(entries).filter { !it.equals(group.trim(), ignoreCase = true) }.take(8)
                    if (groupNames.isNotEmpty()) {
                        LabeledChoices(stringResource(R.string.proxy_group_existing), groupNames, -1, { group = groupNames[it] }, enabled = !submitting)
                    }
                    if (isNode) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(R.string.node_latency_label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            LatencyButton(latency[draftLatencyKey], onTest = { testDraft() }, enabled = !submitting)
                        }
                        InfoNote(stringResource(R.string.node_latency_hint))
                    }
                    savedEntry?.takeIf { it.subscriptionId.isNotEmpty() }?.let { stored ->
                        subscriptions.firstOrNull { it.id == stored.subscriptionId }?.let { InfoNote(stringResource(R.string.node_from_subscription_note, it.name)) }
                        if (stored.stale) InfoNote(stringResource(R.string.node_stale_note), error = true)
                    }
                    if (!proxyType.carriesUdp) {
                        val mosh = moshHostsUsing(id)
                        InfoNote(if (mosh > 0) pluralStringResource(R.plurals.proxy_no_udp_mosh_hosts, mosh, mosh) else stringResource(R.string.proxy_no_udp_note), error = mosh > 0)
                    } else InfoNote(stringResource(if (isNode) R.string.node_udp_note else R.string.proxy_socks5_udp_note))
                }
            }
            if (savedEntry != null) TextButton(onClick = { confirmDelete = true }, enabled = !submitting, contentPadding = PaddingValues(horizontal = 4.dp)) {
                Text(stringResource(R.string.network_delete), color = MaterialTheme.colorScheme.error)
            }
        }
    }
    savedEntry?.let { stored ->
        if (confirmDelete) {
            val hosts = hostsUsing(id)
            val sessions = liveSessionsUsing(id)
            val parts = buildList {
                if (hosts > 0) add(pluralStringResource(R.plurals.network_delete_hosts, hosts, hosts))
                if (sessions > 0) add(pluralStringResource(R.plurals.network_close_sessions, sessions, sessions))
                if (kind == NetworkKind.TAILSCALE && phase != TailnetPhase.NOT_LOGGED_IN) add(stringResource(R.string.network_delete_tailnet))
                add(stringResource(R.string.network_delete_plain))
            }
            ConfirmDialog(stringResource(R.string.network_delete_title, stored.name), parts.joinToString("\n"), stringResource(R.string.action_delete),
                destructive = true, onConfirm = { confirmDelete = false; storedAction(true) }, onDismiss = { confirmDelete = false })
        }
        if (confirmLogout) {
            val sessions = liveSessionsUsing(id)
            ConfirmDialog(stringResource(R.string.logout_title, stored.name), listOfNotNull(stringResource(R.string.logout_message),
                if (sessions > 0) pluralStringResource(R.plurals.network_close_sessions, sessions, sessions) else null).joinToString("\n"), stringResource(R.string.action_logout),
                destructive = true, onConfirm = { confirmLogout = false; storedAction(false) }, onDismiss = { confirmLogout = false })
        }
    }
}

/**
 * 2–4 项单选沿用统一分段条 [MokeSegmentedChoices]；超过 4 项（如 7 种代理协议、8 种指纹、5 种传输）
 * 在窄屏单行会挤压省略，改用同圆角/描边/色阶的自动换行选项，保证标签完整且一键可达。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LabeledChoices(label: String, options: List<String>, selected: Int, onSelect: (Int) -> Unit, enabled: Boolean = true) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (options.size <= 4) {
            MokeSegmentedChoices(
                options = options,
                selectedIndex = selected,
                onSelect = onSelect,
                enabled = enabled,
            )
        } else {
            val shape = RoundedCornerShape(12.dp)
            val border = BorderStroke(1.dp, mokeFieldBorderColor())
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                options.forEachIndexed { index, text ->
                    val isSelected = selected == index
                    val containerColor = when {
                        isSelected && enabled -> MaterialTheme.colorScheme.secondaryContainer
                        isSelected -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)
                        enabled -> MaterialTheme.colorScheme.surface
                        else -> MaterialTheme.colorScheme.surface.copy(alpha = 0.6f)
                    }
                    val contentColor = when {
                        isSelected && enabled -> MaterialTheme.colorScheme.onSecondaryContainer
                        isSelected -> MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.38f)
                        enabled -> MaterialTheme.colorScheme.onSurfaceVariant
                        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                    }
                    Surface(
                        color = containerColor,
                        contentColor = contentColor,
                        shape = shape,
                        border = border,
                        modifier = Modifier
                            .sizeIn(minHeight = 40.dp)
                            .selectable(selected = isSelected, enabled = enabled, role = Role.RadioButton) { onSelect(index) },
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text,
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TailnetLoginPanel(
    phase: TailnetPhase,
    status: NetworkManager.NodeStatus?,
    leases: Int,
    flow: MokeViewModel.LoginFlow?,
    official: Boolean,
    enabled: Boolean,
    useAuthKey: Boolean,
    authKey: String,
    onAuthKey: (String) -> Unit,
    onUseAuthKey: (Boolean) -> Unit,
    saveBeforeLogin: Boolean,
    authError: String?,
    authSubmitted: Boolean,
    authTarget: EditorTarget,
    onLogin: (useKey: Boolean) -> Unit,
    onReopen: () -> Unit,
    onCancel: () -> Unit,
    onLogout: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surface, shape = MokeShapes.card, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (phase == TailnetPhase.CONNECTING || phase == TailnetPhase.CHECKING) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp,
                        color = if (phase == TailnetPhase.CHECKING) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
                }
                Text(tailnetPhaseLabel(phase, leases), fontWeight = FontWeight.SemiBold, color = tailnetPhaseColor(phase))
            }
            if (status != null && phase in listOf(TailnetPhase.ACTIVE, TailnetPhase.LOGGED_IN)) {
                val detail = listOf(status.loginName, status.tailnet).filter { it.isNotBlank() }.distinct().joinToString(" · ")
                if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (status.ips.isNotEmpty()) Text(status.ips.joinToString("  "), style = MaterialTheme.typography.bodySmall, fontFamily = MokeMono, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            flow?.error?.let { InfoNote(it, error = true) }
            when (phase) {
                TailnetPhase.CHECKING -> Unit
                TailnetPhase.NOT_LOGGED_IN, TailnetPhase.EXPIRED -> {
                    if (!official) {
                        LabeledChoices(stringResource(R.string.field_login_method),
                            listOf(stringResource(R.string.login_method_browser), stringResource(R.string.field_auth_key)),
                            if (useAuthKey) 1 else 0, { onUseAuthKey(it == 1) }, enabled = enabled)
                    }
                    val loginWithKey = !official && useAuthKey
                    if (loginWithKey) {
                        FormTextField(authKey, onAuthKey, stringResource(R.string.field_auth_key), error = authError, submitted = authSubmitted,
                            hint = stringResource(R.string.auth_key_hint), enabled = enabled, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.editorTarget(authTarget))
                    }
                    Button(onClick = { onLogin(loginWithKey) }, enabled = enabled, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                        Text(stringResource(if (saveBeforeLogin) R.string.action_save_and_login else R.string.action_login))
                    }
                }
                TailnetPhase.CONNECTING, TailnetPhase.WAITING_APPROVAL -> {
                    if (phase == TailnetPhase.WAITING_APPROVAL) InfoNote(stringResource(R.string.net_waiting_approval_hint))
                    TextButton(onClick = onCancel, enabled = enabled) { Text(stringResource(R.string.action_cancel_login)) }
                }
                TailnetPhase.WAITING_BROWSER -> {
                    InfoNote(stringResource(R.string.net_return_after_login))
                    FilledTonalButton(onClick = onReopen, enabled = enabled) { Text(stringResource(R.string.action_reopen_login)) }
                    TextButton(onClick = onCancel, enabled = enabled) { Text(stringResource(R.string.action_cancel_login)) }
                }
                TailnetPhase.LOGGED_IN, TailnetPhase.ACTIVE -> {
                    InfoNote(stringResource(R.string.net_logged_in_hint))
                    TextButton(onClick = onLogout, enabled = enabled) {
                        Text(stringResource(R.string.action_logout), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}
