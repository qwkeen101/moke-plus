package com.briqt.moke.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.RateReview
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.update.AppUpdater
import com.briqt.moke.update.InstallLaunch
import com.briqt.moke.update.UpdateChecker
import com.briqt.moke.update.UpdateDownloadState
import com.briqt.moke.update.UpdateInfo
import com.briqt.moke.update.UpdateStatus
import java.util.Locale
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(
    updateInfo: UpdateInfo? = null,
    includePrerelease: Boolean = false,
    onIncludePrerelease: (Boolean) -> Unit = {},
    networks: List<NetworkSummary> = emptyList(),
    updateNetworkId: String = "",
    onUpdateNetworkId: (String) -> Unit = {},
    updateDownload: UpdateDownloadState = UpdateDownloadState.Idle,
    onCheckUpdate: suspend (Boolean) -> UpdateStatus = { UpdateStatus.Idle },
    onDownloadUpdate: (tag: String, apkUrl: String, apkSize: Long) -> Unit = { _, _, _ -> },
    onCancelDownload: () -> Unit = {},
    crashReportCount: Int = 0,
    onOpenDiagnostics: () -> Unit = {},
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val version = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "-" }
            .getOrDefault("-")
    }
    val proxies = remember(networks) { networks.filter { it.kind == NetworkKind.PROXY } }
    val selectedProxy = remember(proxies, updateNetworkId) { proxies.firstOrNull { it.id == updateNetworkId } }
    var pickingNetwork by remember { mutableStateOf(false) }
    var installHint by remember { mutableStateOf<String?>(null) }
    var autoLaunchedPath by remember { mutableStateOf<String?>(null) }

    // 启动时的静默检查若已发现新版，进来就直接呈现"有新版本"，不用再点一次检查。
    var update by remember {
        mutableStateOf<UpdateStatus>(
            updateInfo?.let {
                UpdateStatus.Available(
                    latest = it.tag,
                    url = it.url.ifBlank { "${UpdateChecker.REPO_URL}/releases/latest" },
                    apkUrl = it.apkUrl,
                    apkSize = it.apkSize,
                )
            } ?: UpdateStatus.Idle
        )
    }
    LaunchedEffect(updateInfo) {
        if (update is UpdateStatus.Idle && updateInfo != null) {
            update = UpdateStatus.Available(
                latest = updateInfo.tag,
                url = updateInfo.url.ifBlank { "${UpdateChecker.REPO_URL}/releases/latest" },
                apkUrl = updateInfo.apkUrl,
                apkSize = updateInfo.apkSize,
            )
        }
    }

    val permHintText = stringResource(R.string.update_install_permission_hint)
    val installFailedText = stringResource(R.string.update_install_failed)
    val triggerInstall: (java.io.File) -> Unit = { file ->
        installHint = when (AppUpdater.launchInstall(context, file)) {
            InstallLaunch.STARTED -> null
            InstallLaunch.NEED_PERMISSION -> permHintText
            InstallLaunch.FAILED -> installFailedText
        }
    }

    // 在关于页等待下载完成时，下完即自动拉起系统安装器（每个文件只自动弹一次）。
    LaunchedEffect(updateDownload) {
        if (updateDownload is UpdateDownloadState.Ready) {
            val path = updateDownload.file.absolutePath
            if (autoLaunchedPath != path) {
                autoLaunchedPath = path
                triggerInstall(updateDownload.file)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(R.string.about_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                expandedHeight = MokeDimens.topBarHeight,
                colors = mokeTopBarColors(),
            )
        },
    ) { padding ->
        CenteredScrollColumn(
            contentPadding = padding,
            innerPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 头部：图标落款 + 名称 + 定位
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                AppMark(56.dp)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.app_title), style = MaterialTheme.typography.titleLarge)
                    Text(
                        stringResource(R.string.app_tagline),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 版本 + 检查更新 / 一键下载安装
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                InfoLabel(stringResource(R.string.label_version))
                Text("v$version", fontFamily = MokeMono, modifier = Modifier.weight(1f))
                when (val u = update) {
                    UpdateStatus.Idle -> TextButton(onClick = {
                        installHint = null
                        update = UpdateStatus.Checking
                        scope.launch { update = onCheckUpdate(includePrerelease) }
                    }) { Text(stringResource(R.string.check_update)) }
                    UpdateStatus.Checking -> CircularProgressIndicator(modifier = Modifier.padding(end = 8.dp), strokeWidth = 2.dp)
                    is UpdateStatus.UpToDate -> Text(
                        stringResource(R.string.up_to_date),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    is UpdateStatus.Available -> {
                        val dl = updateDownload
                        when {
                            dl is UpdateDownloadState.Downloading && dl.tag == u.latest -> TextButton(onClick = onCancelDownload) {
                                Text(stringResource(R.string.action_cancel))
                            }
                            dl is UpdateDownloadState.Ready && dl.tag == u.latest && dl.file.isFile -> Button(
                                onClick = { triggerInstall(dl.file) },
                            ) { Text(stringResource(R.string.update_install_btn)) }
                            u.apkUrl.isNotBlank() -> Button(onClick = {
                                installHint = null
                                autoLaunchedPath = null
                                onDownloadUpdate(u.latest, u.apkUrl, u.apkSize)
                            }) { Text(stringResource(R.string.update_download_btn, u.latest)) }
                            else -> Button(onClick = {
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u.url))) }
                            }) { Text(stringResource(R.string.new_version, u.latest)) }
                        }
                    }
                    is UpdateStatus.Failed -> TextButton(onClick = {
                        installHint = null
                        update = UpdateStatus.Checking
                        scope.launch { update = onCheckUpdate(includePrerelease) }
                    }) { Text(stringResource(R.string.retry_with_msg, u.message)) }
                }
            }

            // 下载进度 / 准备安装 / 失败兜底卡片（仅在下载流程激活时显示）
            val available = update as? UpdateStatus.Available
            if (updateDownload !is UpdateDownloadState.Idle || installHint != null) {
                UpdateProgressCard(
                    state = updateDownload,
                    installHint = installHint,
                    releaseUrl = available?.url ?: "${UpdateChecker.REPO_URL}/releases/latest",
                    onRetry = {
                        if (available != null && available.apkUrl.isNotBlank()) {
                            installHint = null
                            autoLaunchedPath = null
                            onDownloadUpdate(available.latest, available.apkUrl, available.apkSize)
                        }
                    },
                    onInstall = { triggerInstall(it) },
                    onOpenBrowser = { url ->
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    },
                )
            }

            SettingsGroup {
                SwitchRow(
                    icon = Icons.Filled.Science,
                    title = stringResource(R.string.include_prerelease),
                    checked = includePrerelease,
                    onCheckedChange = {
                        onIncludePrerelease(it)
                        installHint = null
                        // 口径变了，界面上已有的结论就不再成立——回到未检查态，别让旧结果留着骗人。
                        update = UpdateStatus.Idle
                    },
                )

                NavRow(
                    Icons.Filled.Public,
                    stringResource(R.string.update_network_label),
                    selectedProxy?.let { "${it.name} (${proxyTypeLabel(it.proxyType)})" }
                        ?: stringResource(R.string.update_network_direct),
                    onClick = { pickingNetwork = true },
                )

                NavRow(
                    Icons.Filled.BugReport,
                    stringResource(R.string.diag_title),
                    if (crashReportCount > 0) {
                        stringResource(R.string.diag_subtitle_count, crashReportCount)
                    } else {
                        stringResource(R.string.diag_subtitle_empty)
                    },
                    onClick = onOpenDiagnostics,
                )

                NavRow(
                    Icons.Filled.Code,
                    stringResource(R.string.github_repo),
                    REPO_LABEL,
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateChecker.REPO_URL)))
                        }
                    },
                )
            }

            val shareText = stringResource(R.string.about_share_text, UpdateChecker.REPO_URL)
            val shareChooser = stringResource(R.string.about_share_chooser)
            PitchCard(
                onFeedback = {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(FEEDBACK_URL)))
                    }
                },
                onShare = {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, shareText)
                    }
                    runCatching {
                        context.startActivity(Intent.createChooser(send, shareChooser))
                    }
                },
                modifier = Modifier.padding(top = 10.dp),
            )
        }
    }

    if (pickingNetwork) {
        UpdateNetworkPickerDialog(
            proxies = proxies,
            selectedId = selectedProxy?.id.orEmpty(),
            onSelect = { id ->
                onUpdateNetworkId(id)
                if (update is UpdateStatus.Failed) update = UpdateStatus.Idle
                pickingNetwork = false
            },
            onDismiss = { pickingNetwork = false },
        )
    }
}

@Composable
private fun UpdateProgressCard(
    state: UpdateDownloadState,
    installHint: String?,
    releaseUrl: String,
    onRetry: () -> Unit,
    onInstall: (java.io.File) -> Unit,
    onOpenBrowser: (String) -> Unit,
) {
    Card(
        shape = MokeShapes.card,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (state) {
                is UpdateDownloadState.Downloading -> {
                    val text = if (state.total > 0L) {
                        val pct = ((state.downloaded * 100L) / state.total).toInt().coerceIn(0, 100)
                        stringResource(
                            R.string.update_downloading_pct,
                            state.tag,
                            formatUpdateBytes(state.downloaded),
                            formatUpdateBytes(state.total),
                            pct,
                        )
                    } else {
                        stringResource(R.string.update_downloading_bytes, state.tag, formatUpdateBytes(state.downloaded))
                    }
                    Text(text, style = MaterialTheme.typography.bodyMedium)
                    if (state.total > 0L) {
                        LinearProgressIndicator(
                            progress = { (state.downloaded.toFloat() / state.total.toFloat()).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
                is UpdateDownloadState.Ready -> {
                    Text(
                        stringResource(R.string.update_ready_install, state.tag),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (!installHint.isNullOrBlank()) {
                        Text(
                            installHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { onInstall(state.file) }) {
                            Text(stringResource(R.string.update_install_btn))
                        }
                        TextButton(onClick = { onOpenBrowser(releaseUrl) }) {
                            Text(stringResource(R.string.update_open_release))
                        }
                    }
                }
                is UpdateDownloadState.Failed -> {
                    Text(
                        stringResource(R.string.update_download_failed, state.message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
                        TextButton(onClick = { onOpenBrowser(releaseUrl) }) {
                            Text(stringResource(R.string.update_open_release))
                        }
                    }
                }
                UpdateDownloadState.Idle -> {
                    if (!installHint.isNullOrBlank()) {
                        Text(installHint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
    }
}

@Composable
private fun UpdateNetworkPickerDialog(
    proxies: List<NetworkSummary>,
    selectedId: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.update_network_pick_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                    item(key = "direct") {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect("") }
                                .padding(vertical = 8.dp),
                        ) {
                            RadioButton(selected = selectedId.isEmpty(), onClick = { onSelect("") })
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.update_network_direct), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    items(proxies, key = { it.id }) { p ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(p.id) }
                                .padding(vertical = 8.dp),
                        ) {
                            RadioButton(selected = selectedId == p.id, onClick = { onSelect(p.id) })
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(p.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${proxyTypeLabel(p.proxyType)} · ${p.proxyHost}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                if (proxies.isEmpty()) {
                    Text(
                        stringResource(R.string.update_network_empty_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
        },
    )
}

private fun formatUpdateBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb)
    val mb = kb / 1024.0
    return String.format(Locale.US, "%.1f MB", mb)
}

/** 反馈落到 GitHub 的新建 issue 页，由仓库已有的 issue 模板引导填写。 */
private val FEEDBACK_URL = "${UpdateChecker.REPO_URL}/issues/new/choose"

/**
 * 寄语卡片：项目目标 + 欢迎反馈 + 欢迎分享。沿用与设置/入口行相同的卡片底色（只取主题的颜色角色，
 * 不另调色），深浅色与壁纸取色下自动跟随；两个动作就近放在文字下方，各一步可达。
 */
@Composable
private fun PitchCard(onFeedback: () -> Unit, onShare: () -> Unit, modifier: Modifier = Modifier) {
    Card(
        shape = MokeShapes.card,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(R.string.about_pitch_title),
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                stringResource(R.string.about_pitch_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
            ) {
                FilledTonalButton(onClick = onFeedback, modifier = Modifier.weight(1f)) {
                    ButtonLabel(Icons.Filled.RateReview, stringResource(R.string.about_feedback))
                }
                FilledTonalButton(onClick = onShare, modifier = Modifier.weight(1f)) {
                    ButtonLabel(Icons.Filled.Share, stringResource(R.string.about_share))
                }
            }
        }
    }
}

@Composable
private fun ButtonLabel(icon: ImageVector, text: String) {
    Icon(icon, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
    Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** 仓库地址的展示形态（去掉协议前缀，副标题里更干净）。 */
private val REPO_LABEL = UpdateChecker.REPO_URL.removePrefix("https://")

@Composable
private fun InfoLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.width(72.dp),
    )
}

/** 应用图标落款：复用启动图标的黛蓝背景与口袋终端前景（与桌面图标完全一致）。 */
@Composable
private fun AppMark(size: androidx.compose.ui.unit.Dp) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(MokeShapes.card),
        contentAlignment = Alignment.Center,
    ) {
        // 108 单位里可见区是中心 72：放大 1.5 倍，与桌面自适应图标构图完全一致。
        Image(
            painterResource(R.drawable.ic_launcher_background),
            contentDescription = null,
            modifier = Modifier.requiredSize(size * 1.5f),
        )
        Image(
            painterResource(R.drawable.ic_launcher_foreground),
            contentDescription = null,
            modifier = Modifier.requiredSize(size * 1.5f),
        )
    }
}
