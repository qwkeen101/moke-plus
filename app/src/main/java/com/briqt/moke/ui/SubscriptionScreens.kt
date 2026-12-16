package com.briqt.moke.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.data.ListState
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult
import com.briqt.moke.data.Subscription
import com.briqt.moke.data.SubscriptionNode
import com.briqt.moke.data.SubscriptionUsage
import com.briqt.moke.data.parseAutoUpdateHours
import com.briqt.moke.data.savedSubscriptionKeys
import com.briqt.moke.net.NodeLatency
import com.briqt.moke.net.SubscriptionFetcher
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.ui.theme.extra
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** 选择页一次最多画这么多行；更多的用搜索缩小（全选仍作用于全部搜索结果）。 */
private const val MAX_PICKER_ROWS = 300

/** 搜索：名称、地址、协议，不分大小写。 */
internal fun subscriptionNodeMatches(node: SubscriptionNode, query: String): Boolean {
    val q = query.trim()
    if (q.isEmpty()) return true
    val e = node.entry
    return e.name.contains(q, ignoreCase = true) || e.proxyHost.contains(q, ignoreCase = true) ||
        proxyTypeLabel(e.proxyType).contains(q, ignoreCase = true)
}

/**
 * 订阅：名称、地址、默认分类；「获取节点」后在下面勾选要保存的节点。
 * 只保存勾选的；已保存的节点在列表里显示为已勾选（不能取消——要去掉请删除那个代理）。
 * 已保存的订阅还可以「更新」：只刷新已保存的节点，订阅里消失的只做标记。
 * 「自动更新间隔」到点后由 [MokeViewModel.checkSubscriptionAutoUpdates] 在后台做同样的更新。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SubscriptionEditScreen(
    initial: Subscription?,
    subscriptionState: ListState<Subscription>,
    networks: List<NetworkSummary>,
    latency: Map<String, NodeLatency>,
    onFetch: suspend (String) -> MokeViewModel.NodeParse,
    onSave: suspend (Subscription, Boolean, List<SubscriptionNode>?, Set<String>) -> StoreResult<Subscription>,
    onUpdate: suspend (Subscription) -> MokeViewModel.SubscriptionUpdate,
    onDelete: suspend (Subscription) -> StoreResult<Unit>,
    onTestLatency: (List<Pair<String, NetworkEntry>>) -> Unit,
    onClearLatency: (String) -> Unit,
    onClose: () -> Unit,
    onRetry: () -> Unit = {},
    /** 自动更新失败的原因，按订阅 id（见 [MokeViewModel.subscriptionAutoFailures]）。 */
    autoUpdateFailures: Map<String, String> = emptyMap(),
) {
    val base = remember { initial ?: Subscription(autoUpdateHours = Subscription.DEFAULT_AUTO_UPDATE_HOURS) }
    val id = base.id
    val pickPrefix = "pick:$id:"
    DisposableEffect(id) { onDispose { onClearLatency(pickPrefix) } }
    val saved = initial
    var name by remember(id) { mutableStateOf(base.name) }
    var url by remember(id) { mutableStateOf(base.url) }
    var defaultGroup by remember(id) { mutableStateOf(base.defaultGroup) }
    var autoUpdate by remember(id) { mutableStateOf(base.autoUpdateHours.takeIf { it > 0 }?.toString().orEmpty()) }
    var fetched by remember(id) { mutableStateOf<List<SubscriptionNode>?>(null) }
    var fetchedUsage by remember(id) { mutableStateOf<SubscriptionUsage?>(null) }
    var skipped by remember(id) { mutableStateOf(0) }
    var fetchError by remember(id) { mutableStateOf<String?>(null) }
    var fetching by remember(id) { mutableStateOf(false) }
    var selected by remember(id) { mutableStateOf(emptySet<String>()) }
    var query by remember(id) { mutableStateOf("") }
    var sortByLatency by remember(id) { mutableStateOf(false) }
    var submitted by remember(id) { mutableStateOf(false) }
    var submitting by remember(id) { mutableStateOf(false) }
    var working by remember(id) { mutableStateOf(false) }
    var failure by remember(id) { mutableStateOf<StoreFailure?>(null) }
    var updateResult by remember(id) { mutableStateOf<MokeViewModel.SubscriptionUpdate?>(null) }
    var confirmDelete by remember(id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val targets = remember(id) { List(4) { EditorTarget() } }
    val subscriptions = (subscriptionState as? ListState.Ready)?.items.orEmpty()
    val current = subscriptions.firstOrNull { it.id == id } ?: saved
    val nameError = when {
        name.isBlank() -> stringResource(R.string.form_name_required)
        subscriptions.any { it.id != id && it.name.trim().equals(name.trim(), ignoreCase = true) } -> stringResource(R.string.subscription_name_duplicate)
        else -> null
    }
    val urlError = if (!SubscriptionFetcher.validUrl(url)) stringResource(R.string.subscription_url_invalid) else null
    val autoUpdateHours = parseAutoUpdateHours(autoUpdate)
    val autoUpdateError = if (autoUpdateHours == null)
        stringResource(R.string.subscription_auto_update_invalid, Subscription.MAX_AUTO_UPDATE_HOURS) else null
    val owned = networks.filter { it.kind == NetworkKind.PROXY && it.subscriptionId == id }
    val savedKeys = remember(fetched, owned) { fetched?.let { savedSubscriptionKeys(networks, id, it) }.orEmpty() }
    val fieldsChanged = listOf(name, url, defaultGroup) != listOf(base.name, base.url, base.defaultGroup) ||
        autoUpdateHours != base.autoUpdateHours
    val busy = submitting || fetching

    fun fetch() {
        if (busy) return
        submitted = true
        if (urlError != null) { scope.launch { targets[1].reveal() }; return }
        fetching = true
        fetchError = null
        scope.launch {
            try {
                when (val result = onFetch(url.trim())) {
                    is MokeViewModel.NodeParse.Ok -> {
                        onClearLatency(pickPrefix)
                        fetched = result.nodes
                        fetchedUsage = result.usage
                        skipped = result.skipped
                        selected = selected.filter { key -> result.nodes.any { it.key == key } }.toSet()
                    }
                    is MokeViewModel.NodeParse.Failed -> fetchError = result.message
                }
            } finally { fetching = false }
        }
    }
    fun submit() {
        if (busy) return
        submitted = true
        if (subscriptionState !is ListState.Ready) { scope.launch { targets[2].reveal(false) }; return }
        val invalid = listOf(targets[0] to nameError, targets[1] to urlError, targets[3] to autoUpdateError).firstOrNull { it.second != null }
        if (invalid != null) { scope.launch { invalid.first.reveal() }; return }
        val nodes = fetched
        val stored = current ?: base
        // 这次获取过就用这次的流量与到期时间（没给就是没有），没获取过保留原来的。
        val draft = stored.copy(name = name.trim(), url = url.trim(), defaultGroup = defaultGroup.trim(),
            autoUpdateHours = autoUpdateHours ?: 0, usage = if (nodes != null) fetchedUsage else stored.usage)
        val add = selected - savedKeys
        submitting = true
        working = false
        failure = null
        scope.launch {
            try {
                val result = onSave(draft, saved != null, nodes, add)
                currentCoroutineContext().ensureActive()
                when (result) {
                    is StoreResult.Saved -> onClose()
                    is StoreResult.Failed -> { failure = result.reason; targets[2].reveal(false) }
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) { failure = StoreFailure.IO; targets[2].reveal(false)
            } finally { submitting = false }
        }
    }
    fun update() {
        val stored = current ?: return
        if (busy || fieldsChanged) return
        submitting = true
        working = true
        updateResult = null
        scope.launch {
            try {
                updateResult = onUpdate(stored)
                fetched = null
                selected = emptySet()
            } finally { submitting = false }
        }
    }
    fun delete() {
        val stored = current ?: return
        if (busy) return
        submitting = true
        working = true
        failure = null
        scope.launch {
            try {
                when (val result = onDelete(stored)) {
                    is StoreResult.Saved -> onClose()
                    is StoreResult.Failed -> { failure = result.reason; targets[2].reveal(false) }
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) { failure = StoreFailure.IO
            } finally { submitting = false }
        }
    }

    val title = stringResource(if (saved != null) R.string.subscription_edit else R.string.subscription_new)
    EditorScaffold(title, fieldsChanged || selected.isNotEmpty(), submitting, onLeave = onClose, onSave = { submit() },
        submittingLabel = if (working) R.string.action_working else R.string.action_saving) { padding ->
        CenteredScrollColumn(
            contentPadding = padding,
            extraContainerModifier = Modifier.consumeWindowInsets(padding).imePadding(),
            innerPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.editorTarget(targets[2])) {
                failure?.let { InfoNote(stringResource(R.string.store_save_failed) + "\n" + stringResource(storeFailureMessage(it)), error = true) }
                when (subscriptionState) {
                    ListState.Loading -> InfoNote(stringResource(R.string.networks_loading))
                    ListState.Unreadable -> {
                        InfoNote(stringResource(R.string.subscriptions_unreadable), error = true)
                        TextButton(onClick = onRetry, enabled = !busy) { Text(stringResource(R.string.action_retry)) }
                    }
                    is ListState.Ready -> Unit
                }
            }
            FormTextField(name, { name = it }, stringResource(R.string.field_name_required), error = nameError, submitted = submitted,
                enabled = !busy, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), modifier = Modifier.editorTarget(targets[0]))
            FormTextField(url, {
                url = it
                if (fetched != null) { fetched = null; selected = emptySet() }
            }, stringResource(R.string.field_subscription_url), error = urlError, submitted = submitted, hint = stringResource(R.string.subscription_url_hint),
                enabled = !busy, singleLine = false, maxLines = 4, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.editorTarget(targets[1]))
            FormTextField(defaultGroup, { defaultGroup = it }, stringResource(R.string.field_subscription_group), hint = stringResource(R.string.subscription_group_hint),
                enabled = !busy)
            FormTextField(autoUpdate, { text -> autoUpdate = text.filter { it in '0'..'9' }.take(4) }, stringResource(R.string.field_subscription_auto_update),
                error = autoUpdateError, submitted = submitted, hint = stringResource(R.string.subscription_auto_update_hint),
                enabled = !busy, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                modifier = Modifier.editorTarget(targets[3]))

            if (current != null) {
                Surface(color = MaterialTheme.colorScheme.surface, shape = MokeShapes.card, modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val updated = if (current.updatedAt > 0) stringResource(R.string.subscription_updated_at, shortDateTime(current.updatedAt))
                            else stringResource(R.string.subscription_never_updated)
                        Text(stringResource(R.string.subscription_saved_nodes, owned.size) + " · " + updated, fontWeight = FontWeight.SemiBold)
                        SubscriptionUsageRow(current)
                        if (updateResult == null) autoUpdateFailures[current.id]?.let {
                            InfoNote(stringResource(R.string.subscription_auto_update_failed, it), error = true)
                        }
                        val stale = owned.count { it.stale }
                        if (stale > 0) InfoNote(stringResource(R.string.subscription_stale_note, stale), error = true)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { update() }, enabled = !busy && !fieldsChanged, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                                Text(stringResource(R.string.subscription_update))
                            }
                            if (submitting && working) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                        if (fieldsChanged) InfoNote(stringResource(R.string.subscription_save_before_update))
                        updateResult?.let { InfoNote(it.message, error = !it.ok) }
                        InfoNote(stringResource(R.string.subscription_update_hint))
                    }
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { fetch() }, enabled = !busy, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(if (current != null) R.string.subscription_pick_more else R.string.subscription_fetch))
                }
                if (fetching) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            }
            fetchError?.let { InfoNote(it, error = true) }

            fetched?.let { nodes ->
                val filtered = nodes.filter { subscriptionNodeMatches(it, query) }
                val ordered = if (sortByLatency) sortedByLatency(filtered) { latency[pickPrefix + it.key] } else filtered
                val selectable = filtered.map { it.key }.filter { it !in savedKeys }
                Text(stringResource(R.string.subscription_found, nodes.size), style = MaterialTheme.typography.titleSmall)
                if (skipped > 0) InfoNote(stringResource(R.string.node_parse_skipped, skipped))
                if (savedKeys.isNotEmpty()) InfoNote(stringResource(R.string.subscription_already_saved, savedKeys.size))
                InfoNote(stringResource(R.string.subscription_pick_hint))
                FormTextField(query, { query = it }, stringResource(R.string.subscription_search), enabled = !submitting)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.Center) {
                    TextButton(onClick = { selected = selected + selectable }, enabled = !submitting && selectable.any { it !in selected }) {
                        Text(stringResource(R.string.subscription_select_all))
                    }
                    TextButton(onClick = { selected = emptySet() }, enabled = !submitting && selected.isNotEmpty()) {
                        Text(stringResource(R.string.subscription_clear))
                    }
                    Text(stringResource(R.string.subscription_selected, (selected - savedKeys).size), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterVertically).padding(start = 4.dp))
                }
                if (filtered.isNotEmpty()) LatencyToolbar(
                    testing = filtered.any { latency[pickPrefix + it.key] == NodeLatency.Testing },
                    sortByLatency = sortByLatency,
                    onSort = { sortByLatency = it },
                    onTestAll = { onTestLatency(filtered.map { pickPrefix + it.key to it.entry }) },
                    enabled = !submitting,
                )
                if (filtered.isEmpty()) InfoNote(stringResource(R.string.subscription_no_match))
                ordered.take(MAX_PICKER_ROWS).forEach { node ->
                    val isSaved = node.key in savedKeys
                    NodePickRow(
                        node = node,
                        saved = isSaved,
                        checked = isSaved || node.key in selected,
                        latency = latency[pickPrefix + node.key],
                        enabled = !submitting,
                        onCheck = { on -> selected = if (on) selected + node.key else selected - node.key },
                        onTest = { onTestLatency(listOf(pickPrefix + node.key to node.entry)) },
                    )
                }
                if (ordered.size > MAX_PICKER_ROWS) InfoNote(stringResource(R.string.subscription_rows_truncated, MAX_PICKER_ROWS))
            }

            if (current != null) TextButton(onClick = { confirmDelete = true }, enabled = !busy, contentPadding = PaddingValues(horizontal = 4.dp)) {
                Text(stringResource(R.string.subscription_delete), color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (confirmDelete && current != null) {
        ConfirmDialog(
            stringResource(R.string.subscription_delete_title, current.name),
            stringResource(R.string.subscription_delete_message, owned.size),
            stringResource(R.string.action_delete),
            destructive = true,
            onConfirm = { confirmDelete = false; delete() },
            onDismiss = { confirmDelete = false },
        )
    }
}

@Composable
private fun NodePickRow(
    node: SubscriptionNode,
    saved: Boolean,
    checked: Boolean,
    latency: NodeLatency?,
    enabled: Boolean,
    onCheck: (Boolean) -> Unit,
    onTest: () -> Unit,
) {
    val e = node.entry
    Surface(color = MaterialTheme.colorScheme.surface, shape = MokeShapes.card, modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(end = 4.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f).sizeIn(minHeight = 56.dp)
                    .toggleable(value = checked, enabled = enabled && !saved, role = Role.Checkbox, onValueChange = onCheck)
                    .padding(start = 4.dp, top = 6.dp, bottom = 6.dp),
            ) {
                Checkbox(checked = checked, onCheckedChange = null, enabled = enabled && !saved, modifier = Modifier.padding(horizontal = 8.dp))
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(e.name.ifBlank { proxyAddressLabel(e.proxyHost, e.proxyPort) }, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${proxyTypeLabel(e.proxyType)} · ${proxyAddressLabel(e.proxyHost, e.proxyPort)}", style = MaterialTheme.typography.bodySmall,
                        fontFamily = MokeMono, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (saved) MokeBadge(stringResource(R.string.subscription_node_saved), MaterialTheme.extra.ok)
                }
            }
            LatencyButton(latency, onTest, enabled = enabled)
        }
    }
}
