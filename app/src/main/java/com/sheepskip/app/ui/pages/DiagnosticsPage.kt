package com.sheepskip.app.ui.pages

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.outlined.Info
import androidx.compose.ui.draw.clip
import com.sheepskip.app.ui.lsEdge
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.data.LogArchive
import com.sheepskip.app.data.LogArchives
import com.sheepskip.app.ui.GreenPill
import com.sheepskip.app.ui.LSCard
import com.sheepskip.app.ui.LsAlertDialog
import com.sheepskip.app.ui.OutlinePill
import com.sheepskip.app.ui.SectionHeader
import com.sheepskip.app.ui.SubpageHeader
import com.sheepskip.app.ui.SubpageIntro
import com.sheepskip.app.ui.theme.LsSpace
import com.sheepskip.app.ui.theme.ls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun DiagnosticsPage(settings: com.sheepskip.app.data.Settings, isCurrent: Boolean, onBack: () -> Unit) {
    val c = ls
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by LogArchives.status.collectAsState()
    val runSave by LogArchives.runSave.collectAsState()
    val revision by LogArchives.revision.collectAsState()
    var archives by remember { mutableStateOf<List<LogArchive>>(emptyList()) }
    var deleteTarget by remember { mutableStateOf<LogArchive?>(null) }
    settings.revision.intValue
    val logOn = settings.runLogEnabled
    var showInfo by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<String?>(null) }

    fun refresh() { scope.launch { archives = withContext(Dispatchers.IO) { LogArchives.list(context) } } }
    LaunchedEffect(context, revision, isCurrent) { refresh() }
    BackHandler(enabled = isCurrent) { onBack() }

    val scroll = androidx.compose.foundation.lazy.rememberLazyListState()
    SubpageHeader("诊断日志", onBack, scroll, trailing = {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(50)).background(c.card)
            .lsEdge(RoundedCornerShape(50)).clickable { showInfo = true }, contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Info, "说明", tint = c.textPrimary, modifier = Modifier.size(20.dp))
        }
    }) { top ->
        LazyColumn(
            Modifier.fillMaxSize().navigationBarsPadding(), state = scroll,
            contentPadding = PaddingValues(top = top, start = LsSpace.page, end = LsSpace.page, bottom = LsSpace.card)
        ) {
            item {
                SubpageIntro("运行日志默认留存最近5分钟的规则执行事件；诊断日志可记录更详尽的匹配过程事件，方便定位问题。")
                SectionHeader("详细诊断")
                Spacer(Modifier.height(LsSpace.groupAfter))
                LSCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(when {
                                status.busy -> status.message
                                status.active -> "录制中，点击停止并保存"
                                else -> "点击开始录制"
                            }, color = c.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            if (!status.busy && (status.message.startsWith("操作失败") || status.message.contains("未就绪"))) {
                                Text(status.message, color = c.textSecondary, fontSize = 12.sp)
                            } else if (status.active) {
                                Text("开始于 ${formatTime(status.startedAt)}", color = c.textSecondary, fontSize = 12.sp)
                            }
                            if (LogArchives.hasRetry() && !status.busy) OutlinePill("重试保存", onClick = { LogArchives.retry() }, small = true)
                        }
                        IconButton(enabled = !status.busy && (status.active || !LogArchives.hasRetry()), onClick = {
                            if (status.active) LogArchives.stop() else LogArchives.start(c, context)
                        }) {
                            Icon(if (status.active) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                                contentDescription = if (status.active) "停止并保存" else "开始录制",
                                tint = if (status.busy) c.textTertiary else c.accentText)
                        }
                    }
                }
                Spacer(Modifier.height(LsSpace.groupBefore))
                SectionHeader("运行日志", trailing = { Text("最多 5 分钟", color = c.textTertiary, fontSize = 12.sp) })
                Spacer(Modifier.height(LsSpace.groupAfter))
                LSCard {
                    com.sheepskip.app.ui.SettingRow(
                        title = "开启运行日志",
                        subtitle = "留存最近 5 分钟已有事件与节点信息。",
                        trailing = {
                            com.sheepskip.app.ui.LSSwitch(checked = logOn) {
                                settings.runLogEnabled = it
                                com.sheepskip.app.data.RunLog.setEnabled(it)
                                com.sheepskip.app.SkipService.instance?.refreshLearningDelivery()
                                com.sheepskip.app.priv.AutomationRuntime.refreshManualDelivery()
                            }
                        }
                    )
                    com.sheepskip.app.ui.LSHorizontalDivider()
                    com.sheepskip.app.ui.SettingRow(
                        title = "保存日志",
                        subtitle = runSave.message,
                        trailing = {
                            if (!runSave.busy) GreenPill(if (runSave.retry) "重试保存" else "保存",
                                onClick = { LogArchives.saveRun(context) }, small = true)
                        }
                    )
                }
                Spacer(Modifier.height(LsSpace.groupBefore))
                SectionHeader("本地历史", trailing = { Text("${archives.size} 条", color = c.textTertiary, fontSize = 12.sp) })
                Spacer(Modifier.height(LsSpace.groupAfter))
            }
            if (archives.isEmpty()) item {
                LSCard { Text("保存后的日志会显示在这里。", color = c.textSecondary, fontSize = 13.sp) }
            }
            items(archives, key = { it.id }) { archive ->
                LSCard(Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            com.sheepskip.app.ui.TinyBadge(if (archive.kind == "run") "运行日志" else "诊断日志")
                            Text("${formatTime(archive.endedAt)} · ${formatDuration(archive.endedAt - archive.startedAt)} · ${formatBytes(archive.bytes)}",
                                color = c.textSecondary, fontSize = 12.sp)
                            if (archive.apps.isEmpty() && archive.extraApps.isNullOrEmpty()) {
                                Text("未记录到应用", color = c.textTertiary, fontSize = 11.sp)
                            }
                        }
                        Icon(Icons.Outlined.Share, "分享", Modifier.size(44.dp).clickable {
                            scope.launch {
                                try { LogArchives.share(context, archive) }
                                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                catch (e: Exception) { actionError = e.message ?: "无法分享日志" }
                            }
                        }.padding(11.dp), tint = c.accentText)
                        Spacer(Modifier.width(14.dp))
                        Icon(Icons.Outlined.Delete, "删除", Modifier.size(44.dp).clickable { deleteTarget = archive }.padding(11.dp), tint = c.textTertiary)
                    }
                    ArchiveIcons(archive.apps, if (archive.extraApps.isNullOrEmpty()) null else "诊断期间")
                    ArchiveIcons(archive.extraApps.orEmpty(), "附带运行日志中的其他应用")
                }
                Spacer(Modifier.height(LsSpace.groupAfter))
            }
        }
    }
    if (showInfo) LsAlertDialog(
        onDismissRequest = { showInfo = false }, title = { Text("日志说明", color = c.textPrimary) },
        text = { Text("运行日志仅保留当前进程最近 5 分钟，容量先到时会更短；未保存内容在进程结束后丢失。\n\n诊断日志使用 GKD 详细会话，并合并羊跳跳的权限、服务和恢复记录。查询证据不是完整页面树，也不包含截图。\n\n保存后的日志独立保留，不受滚动覆盖。包含已读界面文字，分享前请自行检查。截图不会暂停记录。", color = c.textSecondary) },
        confirmButton = { Text("知道了", color = c.accentText) }, onConfirm = { showInfo = false }
    )
    deleteTarget?.let { target ->
        LsAlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除本地日志？", color = c.textPrimary) },
            text = { Text("删除后无法恢复。", color = c.textSecondary) },
            dismissButton = { Text("取消") },
            confirmButton = { Text("删除", color = c.accentText) },
            onConfirm = {
                scope.launch { runCatching { withContext(Dispatchers.IO) { LogArchives.delete(context, target) } }
                    .onFailure { actionError = it.message }
                    .onSuccess { deleteTarget = null; refresh() } }
            }
        )
    }
    actionError?.let { message ->
        LsAlertDialog(onDismissRequest = { actionError = null }, title = { Text("操作失败") },
            text = { Text(message) }, confirmButton = { Text("知道了") }, onConfirm = { actionError = null })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ArchiveIcons(packages: List<String>, caption: String?) {
    if (packages.isEmpty()) return
    Spacer(Modifier.height(8.dp))
    if (caption != null) Text(caption, color = ls.textSecondary, fontSize = 11.sp)
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        packages.forEach { pkg ->
            key(pkg) { com.sheepskip.app.ui.AppIcon(pkg, size = 28.dp, radius = 7.dp) }
        }
    }
}

private fun formatTime(value: Long) = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(value))
private fun formatDuration(value: Long): String = if (value < 60_000) "${(value.coerceAtLeast(0) / 1000)} 秒" else "${value / 60_000} 分钟"
private fun formatBytes(value: Long): String = if (value < 1_048_576) "${value / 1024} KB" else "${"%.1f".format(Locale.CHINA, value / 1_048_576.0)} MB"
