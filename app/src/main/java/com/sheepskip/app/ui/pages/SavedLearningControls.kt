package com.sheepskip.app.ui.pages

import android.graphics.Paint
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.Canvas
import com.sheepskip.app.subpageTransition
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import com.sheepskip.app.ui.AppIcon
import com.sheepskip.app.ui.LSCard
import com.sheepskip.app.ui.TinyBadge
import com.sheepskip.app.ui.LsAlertDialog
import com.sheepskip.app.ui.SubpageHeader
import com.sheepskip.app.ui.SubpageIntro
import com.sheepskip.app.ui.theme.LsSpace
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.ai.directMarkLabel
import com.sheepskip.app.ai.int
import com.sheepskip.app.data.LearnCandidate
import com.sheepskip.app.data.Settings
import com.sheepskip.app.data.Store
import com.sheepskip.app.engine.LearningSnapshot
import com.sheepskip.app.engine.LearningSnapshotStore
import com.sheepskip.app.engine.SnapshotLearning
import com.sheepskip.app.engine.Rule
import com.sheepskip.app.engine.GkdRuleDocument
import com.sheepskip.app.engine.LearnedRuleFactory
import com.sheepskip.app.data.AppState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import com.sheepskip.app.ui.OutlinePill
import com.sheepskip.app.ui.theme.ls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 与滚动位置一起保留，不持有快照截图、节点树或 Activity。
internal class SnapshotListState {
    private var loaded by mutableStateOf<Pair<Long, List<LearningSnapshotStore.Entry>>?>(null)
    val labels = mutableStateMapOf<String, String>()

    fun entries(revision: Long) = loaded?.takeIf { it.first == revision }?.second

    suspend fun refresh(revision: Long, read: suspend () -> List<LearningSnapshotStore.Entry>) {
        if (entries(revision) != null) return
        val rows = read()
        if (LearningSnapshotStore.revision.value == revision) {
            loaded = revision to rows
            labels.keys.retainAll(rows.mapTo(mutableSetOf()) { it.appId })
        }
    }
}

internal enum class LearningStatus(val label: String) {
    DRAFT("草稿"), SAVED("已保存"), ACTIVE("已生效")
}

internal fun LearningSnapshotStore.Entry.status(settings: Settings, rules: List<Rule>): LearningStatus {
    val linked = rules.filter { rule ->
        if (recording) rule.pkg == appId && rule.id == recordingRuleId else
            com.sheepskip.app.engine.SnapshotRuleRestore.linked(rule, appId, savedAt)
    }
    return when {
        linked.any { settings.isAppEnabled(appId) && settings.isRuleConfiguredEnabled(it) } -> LearningStatus.ACTIVE
        linked.isNotEmpty() -> LearningStatus.SAVED
        else -> LearningStatus.DRAFT
    }
}

internal fun LearningSnapshotStore.Entry.detail() = if (recording) "第 $step 步"
    else "$nodeCount 个节点" + if (complete) "" else "（不完整）"

@Composable
internal fun LearningCard(
    pkg: String, name: String, status: LearningStatus, detail: String, time: Long,
    editLabel: String, deleteLabel: String, enabled: Boolean, blocked: Boolean,
    onEdit: () -> Unit, onDelete: () -> Unit, issue: String? = null, onShare: (() -> Unit)? = null,
    editUnavailableReason: String? = null
) {
    val c = ls
    val context = LocalContext.current
    val stamp = remember(time) { SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(Date(time)) }
    LSCard(padding = 0.dp) {
        // Keep the 44dp touch target; its 11dp inset belongs inside the card's right margin.
        Row(Modifier.fillMaxWidth().padding(start = LsSpace.card, end = LsSpace.card - 11.dp,
            top = LsSpace.card, bottom = LsSpace.card), verticalAlignment = Alignment.CenterVertically) {
            AppIcon(pkg)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(name.ifBlank { pkg }, modifier = Modifier.weight(1f, fill = false),
                        color = c.textHeading, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (status == LearningStatus.ACTIVE) TinyBadge(status.label)
                    else TinyBadge(status.label, color = c.textSecondary.copy(alpha = .10f), textColor = c.textSecondary)
                }
                Text("$detail · $stamp", color = c.textSecondary, fontSize = 12.sp)
                val note = if (blocked) {
                    if (onShare != null) "该应用已加入白名单，仅可分享或删除" else "该应用已加入白名单，仅可删除"
                } else issue
                if (note != null) Text(note, color = c.textSecondary, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (onShare != null) Icon(Icons.Outlined.Share, "分享快照",
                Modifier.size(44.dp).clickable(enabled = enabled, onClick = onShare).padding(11.dp), tint = c.textTertiary)
            if (!blocked && enabled) RuleEditButton(editLabel, onEdit)
            else if (editUnavailableReason != null) {
                // 保留入口的位置；此处只解释原因，不绕过采集或白名单的编辑限制。
                IconButton(onClick = {
                    android.widget.Toast.makeText(context, editUnavailableReason, android.widget.Toast.LENGTH_SHORT).show()
                }) {
                    Icon(Icons.Filled.Edit, "$editLabel，暂不可编辑：$editUnavailableReason",
                        tint = c.textTertiary.copy(alpha = .5f), modifier = Modifier.size(18.dp))
                }
            }
            Icon(Icons.Outlined.Delete, deleteLabel, Modifier.size(44.dp)
                .clickable(enabled = enabled, onClick = onDelete).padding(11.dp), tint = c.textTertiary)
        }
    }
}

@Composable
internal fun SavedLearningControls(settings: Settings, idle: Boolean, onOpen: (Long) -> Unit,
    list: SnapshotListState, learned: List<Rule>,
    inactiveEditReason: String = "请先停止快照学习或录制后再编辑"
): androidx.compose.foundation.lazy.LazyListScope.() -> Unit {
    val context = LocalContext.current
    // Rule.equals is ID-only: do not memoize away updated snapshot aliases or native fields.
    val rulesByApp = learned.groupBy { it.pkg }
    val archive = remember { LearningSnapshotStore(context.noBackupFilesDir) }
    val revision by LearningSnapshotStore.revision.collectAsState()
    val notice by LearningSnapshotStore.notice.collectAsState()
    val scope = rememberCoroutineScope()
    val c = ls
    var rows by remember(list) { mutableStateOf(list.entries(revision)) }
    var error by remember(revision) { mutableStateOf("") }
    var deleting by remember(idle, revision) { mutableStateOf<Long?>(null) }
    var sharing by remember { mutableStateOf<Long?>(null) }
    val currentIdle by rememberUpdatedState(idle)
    fun share(saved: LearningSnapshotStore.Entry) {
        if (!idle || sharing != null || saved.recording) return
        sharing = saved.savedAt
        error = ""
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val snapshot = checkNotNull(archive.load(saved.savedAt)) { "快照已删除，请刷新列表" }
                    check(snapshot.savedAt == saved.savedAt && snapshot.tree.appId == saved.appId) { "快照已变化，请刷新列表" }
                    val file = com.sheepskip.app.engine.SnapshotShareFiles.write(context.cacheDir, snapshot,
                        includeScreenshot = snapshot.screenshotPng != null,
                        versionName = com.sheepskip.app.BuildConfig.VERSION_NAME,
                        versionCode = com.sheepskip.app.BuildConfig.VERSION_CODE.toLong(),
                        appName = com.sheepskip.app.engine.AppNames.get(context, saved.appId))
                    check(archive.load(saved.savedAt) == snapshot) { "快照已变化，请重新分享" }
                    file
                }
                if (currentIdle) {
                    val uri = androidx.core.content.FileProvider.getUriForFile(context,
                        "${context.packageName}.fileprovider", file)
                    context.startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                        type = "application/zip"
                        putExtra(android.content.Intent.EXTRA_STREAM, uri)
                        clipData = android.content.ClipData.newRawUri("快照", uri)
                        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }, "分享快照"))
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (e: Exception) {
                error = e.message ?: "快照分享失败，请重试"
                android.widget.Toast.makeText(context, error, android.widget.Toast.LENGTH_LONG).show()
            } finally { sharing = null }
        }
    }
    LaunchedEffect(list, revision) {
        try {
            list.refresh(revision) { withContext(Dispatchers.IO) { archive.list() } }
            rows = list.entries(revision)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            rows = null
            error = "快照无法读取，请重新采集"
        }
    }
    val frames = rows.orEmpty()
    val ready = list.entries(revision) != null
    deleting?.let { target -> LsAlertDialog(onDismissRequest = { deleting = null },
        title = { Text("删除本机快照？", color = c.textPrimary) },
        text = { Text("删除后无法恢复，已确认的自定义规则不受影响。", color = c.textSecondary) },
        dismissButton = { Text("取消") }, confirmButton = { Text("删除", color = c.accentText) },
        onConfirm = {
            deleting = null
            scope.launch {
                runCatching { withContext(Dispatchers.IO) { archive.delete(target) } }
                    .onFailure { error = "快照删除失败，请重试" }
            }
        }) }
    return {
        if (notice.isNotBlank()) item(key = "snapshot:notice") { Text(notice, color = c.accentText, fontSize = 12.sp) }
        if (error.isNotBlank()) item(key = "snapshot:error") { Text(error, color = c.textPrimary, fontSize = 13.sp) }
        if (!ready && frames.isEmpty() && error.isBlank()) item(key = "snapshot:loading") {
            Text("正在读取本机快照…", color = c.textSecondary, fontSize = 12.sp)
        }
        if (ready && frames.isEmpty() && error.isBlank()) item(key = "snapshot:empty") { LSCard {
            Text("抓取后的快照会显示在这里，可分别打开和删除。", color = c.textSecondary, fontSize = 12.sp)
        } }
        items(frames.size, key = { "snapshot:${frames[it].savedAt}" }) { index ->
            val saved = frames[index]
            val label = list.labels[saved.appId]
            if (label == null && ready) LaunchedEffect(saved.appId) {
                list.labels[saved.appId] = withContext(Dispatchers.IO) {
                    com.sheepskip.app.engine.AppNames.get(context, saved.appId).ifBlank { saved.appId }
                }
            }
            val blocked = settings.isWhitelisted(saved.appId)
            val editUnavailableReason = when {
                blocked -> "该应用已加入白名单，请先移出白名单后再编辑"
                !idle -> inactiveEditReason
                !ready -> "正在读取快照，请稍后再编辑"
                sharing != null -> "正在生成快照分享包，请稍后再编辑"
                else -> null
            }
            LearningCard(
                pkg = saved.appId, name = label ?: saved.appId,
                status = saved.status(settings, rulesByApp[saved.appId].orEmpty()),
                detail = saved.detail(), time = saved.savedAt,
                editLabel = if (saved.recording) "编辑录制规则" else "编辑快照", deleteLabel = "删除快照",
                enabled = idle && ready && sharing == null, blocked = blocked,
                onEdit = { onOpen(saved.savedAt) }, onDelete = { deleting = saved.savedAt },
                issue = if (sharing == saved.savedAt) "正在生成快照分享包…" else null,
                onShare = if (saved.recording) null else ({ share(saved) }),
                editUnavailableReason = editUnavailableReason
            )
        }
    }
}

private sealed interface SnapshotView {
    data object Loading : SnapshotView
    data class Picture(val saved: LearningSnapshot) : SnapshotView
    data class Recorded(val history: com.sheepskip.app.engine.RecordingHistory) : SnapshotView
}

@Composable
internal fun SnapshotLearningPage(settings: Settings, store: Store, savedAt: Long, isCurrent: Boolean,
    onBack: () -> Unit, onSaved: () -> Unit) {
    val context = LocalContext.current
    val archive = remember { LearningSnapshotStore(context.noBackupFilesDir) }
    var frame by remember(savedAt) { mutableStateOf<LearningSnapshot?>(null) }
    var recording by remember(savedAt) { mutableStateOf<com.sheepskip.app.engine.RecordingHistory?>(null) }
    var error by remember(savedAt) { mutableStateOf<String?>(null) }
    LaunchedEffect(savedAt) {
        runCatching { withContext(Dispatchers.IO) { archive.loadRecording(savedAt) } }
            .onSuccess { recording = it }.onFailure { error = it.message }
        if (recording != null) return@LaunchedEffect
        runCatching { withContext(Dispatchers.IO) {
            checkNotNull(archive.load(savedAt)) { "快照已删除，请重新采集" }.also {
                check(it.savedAt == savedAt) { "快照已替换，请重新打开" }
                check(!settings.isWhitelisted(it.tree.appId)) { "该应用已加入白名单" }
            }
        } }.onSuccess { frame = it }.onFailure { error = it.message ?: "快照无法读取" }
    }
    val view: SnapshotView = recording?.let(SnapshotView::Recorded)
        ?: frame?.let(SnapshotView::Picture) ?: SnapshotView.Loading
    AnimatedContent(
        targetState = view,
        transitionSpec = { subpageTransition(targetState !is SnapshotView.Loading) },
        modifier = Modifier.fillMaxSize(),
        label = "snapshotEditor"
    ) { content ->
        when (content) {
            SnapshotView.Loading -> {
                BackHandler(enabled = isCurrent, onBack = onBack)
                SubpageHeader("快照选点", onBack, rememberScrollState()) { top ->
                    Column(Modifier.padding(top = top, start = LsSpace.page, end = LsSpace.page)) {
                        SubpageIntro(error ?: "正在读取本机快照…")
                    }
                }
            }
            is SnapshotView.Recorded -> RecordingHistoryPage(content.history,settings,store,isCurrent,onBack,onSaved)
            is SnapshotView.Picture -> {
        val saved = content.saved
        var windowIndex by remember(savedAt) { mutableIntStateOf(0) }
        val labels = remember(saved) { saved.windowLabels() }
        val layer = remember(saved, windowIndex) { saved.windowLayer(windowIndex) }
        key(savedAt, windowIndex) {
        var restored by remember(layer) { mutableStateOf<List<com.sheepskip.app.engine.SnapshotRuleRestore.Saved>?>(null) }
        var restoreError by remember(layer) { mutableStateOf<String?>(null) }
        LaunchedEffect(layer) {
            try {
                restored = withContext(Dispatchers.IO) {
                    com.sheepskip.app.engine.SnapshotRuleRestore.restore(layer, store.nativeRuleSnapshot().models, windowIndex > 0)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { restoreError = "已保存规则读取失败，请返回后重试" }
        }
        if (restored == null) {
            BackHandler(enabled = isCurrent, onBack = onBack)
            SubpageHeader("快照选点", onBack, rememberScrollState()) { top ->
                Column(Modifier.padding(top = top, start = LsSpace.page, end = LsSpace.page)) {
                    SubpageIntro(restoreError ?: "正在恢复已保存规则…")
                }
            }
        } else SnapshotEditor(layer, isCurrent, windowIndex > 0, checkNotNull(restored), settings,
            labels.mapIndexed { index, label -> label to (index == 0 || saved.windows.isEmpty() ||
                saved.windows.filter { it.windowId != saved.selectedWindow }[index - 1].tree != null) },
            windowIndex, { windowIndex = it },
            onClose = onBack, onSave = { id, candidate, edited, mode, expected, previous ->
            val persisted = withContext(Dispatchers.IO) {
                check(archive.load(saved.savedAt) == saved) { "快照已变化，请重新打开" }
                require(!settings.isWhitelisted(edited.pkg)) { "白名单应用不能学习" }
                layer.verify(id, edited)
                val pm = context.packageManager
                val name = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(candidate.pkg, 0)).toString() }
                    .getOrDefault(candidate.pkg)
                check(!settings.captureEnabled && !settings.silentMode && !settings.isWhitelisted(candidate.pkg)) {
                    "请先检查白名单、静默模式和录制状态"
                }
                val persisted = if (previous == null) store.saveSnapshotRule(edited.copy(appName = name), mode, expected) else {
                    store.changeCustomRule(previous, GkdRuleDocument.customEdit(edited))
                    (context.applicationContext as com.sheepskip.app.SkipApp).repo.reloadLocal()
                    store.nativeRuleSnapshot().models.single { it.pkg == previous.pkg && it.id == previous.id }
                }
                val repo = (context.applicationContext as com.sheepskip.app.SkipApp).repo
                check(repo.localRulesError == null) { "规则已写入，但重新加载失败，请到自定义名单检查" }
                val learned = repo.localLearned()
                val user = repo.localUser()
                check(learned.any { it.id == persisted.id && it.pkg == persisted.pkg }) { "规则已写入，但读回失败" }
                AppState.learnedRules.value = learned
                AppState.userRules.value = user
                com.sheepskip.app.priv.AutomationRuntime.reloadCurrentRules()
                persisted
            }
            val active = (context.applicationContext as com.sheepskip.app.SkipApp).repo.localLearned()
                .firstOrNull { it.pkg == persisted.pkg && it.id == persisted.id }
            android.widget.Toast.makeText(context,
                if (active != null && settings.isRuleConfiguredEnabled(active)) Store.CONFIRMED_RULE_MESSAGE
                else "已保存；原有关闭状态保持，可在对应分类中开启", android.widget.Toast.LENGTH_LONG).show()
            onSaved()
        })
        }
            }
        }
    }
}

@Composable
private fun RecordingHistoryPage(history: com.sheepskip.app.engine.RecordingHistory, settings: Settings,
    store: Store, isCurrent: Boolean, onBack: () -> Unit, onSaved: () -> Unit) {
    val context = LocalContext.current
    val c = ls
    val scope = rememberCoroutineScope()
    val original = remember(history) { GkdRuleDocument.load(history.document).models.single() }
    var edit by remember(history) { mutableStateOf(GkdRuleDocument.customEdit(original)) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scroll = rememberLazyListState()
    BackHandler(enabled=isCurrent) { if (!saving) onBack() }
    SubpageHeader("录制规则",onBack,scroll,backEnabled=!saving) { top ->
        Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
            LazyColumn(Modifier.weight(1f),state=scroll,
                contentPadding=PaddingValues(start=LsSpace.page,end=LsSpace.page,top=top,bottom=LsSpace.card),
                verticalArrangement=Arrangement.spacedBy(LsSpace.card)) {
                item { SubpageIntro("第 ${history.step} 步 · 独立规则，不自动建立连续依赖。旧录制未保存画面，不能补造历史截图。") }
                item { LSCard { CustomRuleFields(original,edit,!saving) { edit=it } } }
                if (error.isNotEmpty()) item { Text(error,color=c.textPrimary) }
            }
            LSCard(Modifier.padding(horizontal=LsSpace.page,vertical=LsSpace.listGap),padding=LsSpace.listGap) {
                Button(enabled=!saving,onClick={
                    saving=true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                check(!settings.captureEnabled && !settings.silentMode && !settings.isWhitelisted(history.appId)) { "请先退出录制、静默或白名单" }
                                val archive=LearningSnapshotStore(context.noBackupFilesDir)
                                check(archive.loadRecording(history.savedAt)==history) { "历史记录已变化，请重新打开" }
                                val repo=(context.applicationContext as com.sheepskip.app.SkipApp).repo
                                val live=repo.localLearned().firstOrNull { it.id==original.id && it.pkg==original.pkg }
                                check(live==null || GkdRuleDocument.customEdit(live)==GkdRuleDocument.customEdit(original)) { "规则已在其他页面修改，请到自定义名单编辑" }
                                edit.requireScopeAcknowledged()
                                val changed=GkdRuleDocument.load(GkdRuleDocument.changeCustom(history.document,original,edit)).models.single()
                                history.copy(document=GkdRuleDocument.fromModels(listOf(changed))).validate()
                                store.upsertLearnedRule(changed)
                                check(repo.localRulesError==null) { "规则已保存但重载失败" }
                                archive.saveRecording(history.copy(document=GkdRuleDocument.fromModels(listOf(changed))))
                                AppState.learnedRules.value=repo.localLearned()
                                AppState.userRules.value=repo.localUser()
                                com.sheepskip.app.priv.AutomationRuntime.reloadCurrentRules()
                            }
                            val active = (context.applicationContext as com.sheepskip.app.SkipApp).repo.localLearned()
                                .firstOrNull { it.pkg == original.pkg && it.id == original.id }
                            android.widget.Toast.makeText(context,
                                if (active != null && settings.isRuleConfiguredEnabled(active)) Store.CONFIRMED_RULE_MESSAGE
                                else "已保存；原有关闭状态保持，可在对应分类中开启", android.widget.Toast.LENGTH_LONG).show()
                            onSaved()
                        } catch (cancelled:kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (e:Exception) { error=e.message ?: "保存失败" }
                        finally { saving=false }
                    }
                },modifier=Modifier.fillMaxWidth().heightIn(min=48.dp),shape=RoundedCornerShape(50),
                    colors=ButtonDefaults.buttonColors(containerColor=c.actionPillBg,contentColor=c.accentText)) {
                    Text(if (saving) "正在保存…" else "确认保存")
                }
            }
        }
    }
}

@Composable
private fun SnapshotEditor(frame: LearningSnapshot, isCurrent: Boolean, background: Boolean,
    savedRules: List<com.sheepskip.app.engine.SnapshotRuleRestore.Saved>, settings: Settings,
    windowLabels: List<Pair<String, Boolean>>, windowIndex: Int, switchLayer: (Int) -> Unit, onClose: () -> Unit,
    onSave: suspend (Int, LearnCandidate, Rule, GkdRuleDocument.SnapshotSaveMode, List<Rule>?, Rule?) -> Unit) {
    val context = LocalContext.current
    val c = ls
    val scope = rememberCoroutineScope()
    var restored by remember(frame) { mutableStateOf(savedRules.firstOrNull()) }
    var selection by remember(frame) { mutableStateOf(restored?.let { it.targetId to it.candidate }) }
    var selecting by remember(frame) { mutableStateOf(false) }
    var anchor by remember(frame) { mutableStateOf(false) }
    var wholeImage by remember(frame) { mutableStateOf(false) }
    var markerId by remember(frame) { mutableStateOf(restored?.markerId) }
    var saving by remember { mutableStateOf(false) }
    var message by remember(frame) { mutableStateOf(if (restored != null)
        "已恢复保存的目标、标识和规则，无需重复生成"
        else if (frame.tree.activityId == null)
        "本次未能确认页面名，仍可选择控件或图片标识生成规则；执行时按应用与目标条件匹配。"
        else "在静态副本中点选操作目标，不会点击原应用") }
    var screenshot by remember(frame) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(frame) {
        var decoded: android.graphics.Bitmap? = null
        try {
            withContext(Dispatchers.IO) {
                decoded = runCatching { frame.screenshotBytes()?.let { android.graphics.BitmapFactory.decodeByteArray(it,0,it.size) } }.getOrNull()
            }
            screenshot = decoded
            decoded = null
            if (frame.screenshotPng != null && screenshot == null) message = "已保存图片无法显示，可继续使用静态控件布局"
        } finally { decoded?.recycle() }
    }
    DisposableEffect(screenshot) {
        val owned = screenshot
        onDispose { owned?.recycle() }
    }
    val scroll = rememberLazyListState()
    val picked = selection
    val generated = remember(picked, restored?.rule?.nativeRuleJson) { runCatching {
        restored?.rule ?: run {
            val source = LearnedRuleFactory.fromSnapshot(checkNotNull(picked).second, frame.savedAt, background,
                frame.selectedWindow)
            GkdRuleDocument.load(GkdRuleDocument.fromModels(listOf(source))).models.single()
        }
    } }
    val original = generated.getOrNull()
    var edit by remember(picked, original?.nativeRuleJson) { mutableStateOf(original?.let(GkdRuleDocument::customEdit)) }
    var validation by remember(frame, picked, original, edit) { mutableStateOf<Result<Unit>?>(null) }
    LaunchedEffect(frame, picked, original, edit) {
        val target = picked
        val rule = original
        val fields = edit
        if (target != null && rule != null && fields != null) validation = withContext(Dispatchers.Default) {
            runCatching {
                val changed = GkdRuleDocument.load(GkdRuleDocument.changeCustom(
                    GkdRuleDocument.fromModels(listOf(rule)),rule,fields)).models.single()
                frame.verify(target.first, changed)
            }
        }
    }
    val canChooseMarker = isCurrent && picked != null && !saving && !selecting
    val canSave = isCurrent && picked != null && original != null && edit != null && !anchor && !saving && !selecting &&
        validation?.isSuccess == true && (restored == null || edit != original?.let(GkdRuleDocument::customEdit))
    val missingMarker = picked?.second?.region?.evidence?.isBlank() == true ||
        (original?.contextSelectors?.isEmpty() == true && validation?.isFailure == true)
    val highlightMarker = canChooseMarker && restored == null && !anchor && missingMarker
    var imageChoices by remember(frame, picked) { mutableStateOf<List<SnapshotLearning.ImageMarker>?>(null) }
    var imageChoice by remember(frame, picked) { mutableStateOf<Int?>(null) }
    fun loadImageMarker(requested: Int? = null) {
        val target = selection ?: return
        if (!isCurrent || saving || selecting) return
        selecting = true
        scope.launch {
            try {
                val (choices, chosen, updated) = withContext(Dispatchers.Default) {
                    val choices = SnapshotLearning.imageMarkers(frame.tree,target.first,frame.width,frame.height)
                    val chosen = if (requested != null) choices.single { it.nodeId == requested }
                        else choices.singleOrNull()?.takeIf { it.selector != null }
                    Triple(choices,chosen,chosen?.let { frame.withImageMarker(target.first,target.second,it.nodeId) })
                }
                if (chosen != null && updated != null) {
                    selection = target.first to updated
                    markerId = chosen.nodeId
                    imageChoices = null
                    anchor = false
                    wholeImage = false
                    message = "已载入图片标识 · ${chosen.label}，请核对虚线框与下方规则"
                } else {
                    imageChoice = null
                    imageChoices = choices.takeIf { it.isNotEmpty() }
                    message = if (choices.isEmpty()) "未找到与目标同一局部容器的图片或弹窗标识，未采用下层页面"
                        else "已列出图片候选，无需在重叠区域点选"
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (e: Exception) { message = e.message ?: "图片标识无法验证，未修改原目标" }
            finally { selecting = false }
        }
    }
    imageChoices?.let { choices ->
        LsAlertDialog(onDismissRequest = { imageChoices = null },
            title = { Text("选择图片标识", color = c.textPrimary) },
            text = {
                Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(LsSpace.listGap)) {
                    Text("仅列出操作目标所在局部容器的候选，图片不是点击目标", color = c.textSecondary, fontSize = 13.sp)
                    choices.forEach { candidate ->
                        Column(Modifier.fillMaxWidth().clickable(enabled = candidate.selector != null && !selecting) {
                            imageChoice = candidate.nodeId
                        }.padding(vertical = LsSpace.listGap)) {
                            Text((if (imageChoice == candidate.nodeId) "已选 · " else "") + candidate.label,
                                color = if (candidate.selector != null) c.textPrimary else c.textTertiary, fontSize = 14.sp)
                            Text(candidate.issue ?: candidate.selector.orEmpty(), color = c.textSecondary, fontSize = 12.sp)
                        }
                    }
                }
            },
            confirmButton = { Text("载入标识", color = if (imageChoice != null) c.accentText else c.textTertiary) },
            dismissButton = { Text("取消") },
            onConfirm = if (imageChoice == null || selecting) null else ({ loadImageMarker(imageChoice) }))
    }
    var duplicate by remember(frame, picked, edit) { mutableStateOf<Pair<Rule, List<Rule>>?>(null) }
    fun submit(mode: GkdRuleDocument.SnapshotSaveMode = GkdRuleDocument.SnapshotSaveMode.CHECK,
        pending: Pair<Rule, List<Rule>>? = null) {
        if (saving || selecting || !isCurrent) return
        val target = picked ?: return
        val base = original ?: return
        val requested = edit ?: return
        saving = true
        duplicate = null
        scope.launch {
            try {
                requested.requireScopeAcknowledged()
                val changed = pending?.first ?: withContext(Dispatchers.Default) {
                    GkdRuleDocument.load(GkdRuleDocument.changeCustom(
                        GkdRuleDocument.fromModels(listOf(base)), base, requested)).models.single()
                }
                onSave(target.first, target.second, changed, mode, pending?.second, restored?.rule)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (e: GkdRuleDocument.SnapshotDuplicates) {
                val changed = pending?.first ?: GkdRuleDocument.load(GkdRuleDocument.changeCustom(
                    GkdRuleDocument.fromModels(listOf(base)), base, requested)).models.single()
                duplicate = changed to e.rules
            } catch (e: Exception) {
                message = e.message ?: "保存失败，请检查规则"
                android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
            } finally { saving = false }
        }
    }
    duplicate?.let { pending ->
        LsAlertDialog(onDismissRequest = { duplicate = null },
            title = { Text("检测到重复规则，是否覆盖？", color = c.textPrimary) },
            text = { Text("已存在同应用、同页面、同目标和动作的规则。覆盖将更新最新一条并保留开关状态；另存则保留两条，最新规则优先匹配", color = c.textSecondary) },
            confirmButton = { Text("覆盖") }, dismissButton = { Text("另存一条") },
            onConfirm = { submit(GkdRuleDocument.SnapshotSaveMode.REPLACE, pending) },
            onDismissClick = { submit(GkdRuleDocument.SnapshotSaveMode.KEEP_BOTH, pending) })
    }
    BackHandler(enabled = isCurrent) { if (!saving) onClose() }
    SubpageHeader("快照选点", onClose, scroll, backEnabled = !saving) { top ->
        Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll,
                contentPadding = PaddingValues(top = top + LsSpace.card, bottom = LsSpace.card),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(LsSpace.card)) {
            item {
                LSCard(Modifier.fillMaxWidth(.92f), padding = 0.dp) {
                    Row(Modifier.padding(start = LsSpace.page, end = LsSpace.page, top = LsSpace.page),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            if (windowLabels.size > 1) {
                                Text("已列出 ${windowLabels.size} 个窗口 · 当前第 ${windowIndex + 1} 个",
                                    color = c.textSecondary, fontSize = 12.sp)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(LsSpace.listGap)) {
                                    windowLabels.forEachIndexed { index, (label, readable) ->
                                        if (readable && !saving && !selecting)
                                            OutlinePill(if (index == windowIndex) "当前 · $label" else label,
                                                { switchLayer(index) }, small = true)
                                        else Text(label, color = c.textTertiary, fontSize = 12.sp)
                                    }
                                }
                                Text("各窗口独立选点；画面仅为前台合成图，遮挡层以控件布局查看。",
                                    color = c.textSecondary, fontSize = 12.sp)
                                Spacer(Modifier.height(LsSpace.groupAfter))
                            }
                            restored?.let { saved ->
                                Text(if (settings.isAppEnabled(saved.rule.pkg) && settings.isRuleConfiguredEnabled(saved.rule))
                                    "规则已保存 · 已生效" else "规则已保存 · 当前未启用",
                                    color = c.accentText, fontSize = 12.sp)
                            }
                            if (savedRules.size > 1 && !saving && !selecting) FlowRow(horizontalArrangement = Arrangement.spacedBy(LsSpace.listGap)) {
                                savedRules.forEach { saved ->
                                    OutlinePill(saved.rule.note, {
                                        restored = saved
                                        selection = saved.targetId to saved.candidate
                                        markerId = saved.markerId
                                        anchor = false; wholeImage = false
                                        message = "已恢复保存的规则，无需重复生成"
                                    }, small = true)
                                }
                            }
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(LsSpace.groupAfter)) {
                                Text(if (screenshot == null) "静态控件布局" else "已保存画面",
                                    modifier = Modifier.weight(1f), color = c.textSecondary, fontSize = 12.sp,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${frame.tree.nodes.size} 个节点", color = c.textTertiary, fontSize = 11.sp, maxLines = 1)
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(when {
                                !frame.tree.complete -> "控件树不完整，仅供查看，请重新采集。"
                                wholeImage && anchor -> "点图片内部，虚线框是标识，实线框仍是操作目标。"
                                anchor -> "点独有标题或控件。图片弹窗可切换到整图标识。"
                                markerId != null -> "虚线框为整图标识，实线框为操作目标。"
                                else -> "保存的快照可以点击对应按钮，确认下面智能生成的规则内容、自定义延时、执行动作等操作是否正确。"
                            }, color = c.textSecondary, fontSize = 12.sp, lineHeight = 17.sp)
                            if (anchor && !selecting && !saving) {
                                Spacer(Modifier.height(LsSpace.listGap))
                                OutlinePill(if (wholeImage) "改选普通标识" else "整图标识",
                                    { wholeImage = !wholeImage }, small = true)
                            }
                        }
                    }
                    Spacer(Modifier.height(LsSpace.groupAfter))
                    // 由宽度决定高度，整张图随列表滚动；绘制和点击共享同一个画布坐标系。
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        ControlsCanvas(frame, picked?.first, markerId, screenshot) { x,y ->
                            if (isCurrent && frame.tree.complete && !saving && !selecting) {
                                val previous = if (anchor) selection else null
                                val imageMode = wholeImage && previous != null
                                if (previous == null) { selection = null; markerId = null; restored = null }
                                selecting = true
                                message = if (previous == null) "正在核对快照中的目标…" else "正在核对标识和目标…"
                                scope.launch {
                                    try {
                                        val (next, marker) = withContext(Dispatchers.Default) {
                                            if (previous == null) frame.select(x,y,System.currentTimeMillis()) to null
                                            else if (imageMode) {
                                                val (id, guard) = SnapshotLearning.imageAnchor(frame.tree,x,y,frame.width,frame.height,previous.first)
                                                val knownMarker = SnapshotLearning.imageMarkers(frame.tree,previous.first,frame.width,frame.height)
                                                    .any { it.nodeId == id && it.selector == guard }
                                                (previous.first to if (knownMarker) frame.withImageMarker(previous.first,previous.second,id)
                                                    else frame.applyAnchor(previous.first,previous.second,guard)) to id
                                            } else (previous.first to frame.withAnchor(previous.first,previous.second,x,y)) to null
                                        }
                                        selection = next
                                        markerId = marker
                                        wholeImage = false
                                        anchor = false
                                        val item = next.second
                                        val node = frame.tree.nodes.first { it.id == next.first }
                                        val guard = item.region?.evidence ?: item.conditions.firstOrNull()
                                        message = when {
                                            guard.isNullOrEmpty() && item.region == null -> "已选择操作目标，请核对下方验证结果，或补选标识"
                                            guard.isNullOrEmpty() -> "请点「补选标识」，再选独有标题或整图标识"
                                            previous != null -> "已添加页面标识 · ${guard.take(42)}"
                                            item.region != null -> "已按区域定位 · ${directMarkLabel(node)}"
                                            else -> "已选 · ${directMarkLabel(node)}"
                                        }
                                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                                    catch (e: Exception) { message = e.message ?: "无法选中，请重试" }
                                    finally { selecting = false }
                                }
                            }
                        }
                    }
                    Column(Modifier.padding(start = LsSpace.page, end = LsSpace.page,
                        top = LsSpace.groupAfter, bottom = LsSpace.page)) {
                        Text(message, fontSize = 13.sp, lineHeight = 18.sp, color = c.textPrimary)
                    }
                }
            }
            item {
                LSCard(Modifier.fillMaxWidth(.92f)) {
                    Text("确认生成的规则", color = c.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(LsSpace.groupAfter))
                    if (original == null || edit == null) {
                        Text(if (picked == null) "请先在上方快照中选择操作目标，下方将生成规则。"
                            else generated.exceptionOrNull()?.message ?: "请补选页面标识", color = c.textSecondary, fontSize = 13.sp)
                    } else {
                        Text("页面标识与目标全部满足后，才执行所选动作。", color = c.accentText, fontSize = 12.sp)
                        if (validation?.isFailure == true) Text(validation?.exceptionOrNull()?.message ?: "请补选独立标识",
                            color = c.textSecondary, fontSize = 12.sp)
                        else if (original.contextSelectors.isEmpty()) Text(if (frame.tree.activityId == null)
                            "使用应用与唯一按钮特征定位，可按需补选标识。"
                            else "使用应用、页面及唯一按钮特征定位，可按需补选标识。", color = c.textSecondary, fontSize = 12.sp)
                        else original.contextSelectors.forEach { condition ->
                            Text("标识条件：$condition", color = c.textSecondary, fontSize = 12.sp)
                        }
                        Spacer(Modifier.height(LsSpace.groupAfter))
                        CustomRuleFields(original, checkNotNull(edit), !saving) { edit = it }
                    }
                }
            }
            }
            // 固定在滚动内容之外，短屏和键盘出现时仍可操作。
            LSCard(Modifier.fillMaxWidth().padding(horizontal = LsSpace.page, vertical = LsSpace.listGap), padding = LsSpace.listGap) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(LsSpace.listGap),
                    verticalAlignment = Alignment.CenterVertically) {
                Button(enabled = canChooseMarker, onClick = {
                    if (restored != null) {
                        restored = null; selection = null; markerId = null; anchor = false; wholeImage = false
                        message = "请重新选择目标；原有规则保留，确认保存前不会修改"
                    } else {
                        anchor = !anchor
                        wholeImage = false
                        message = if (anchor) "正在从同一弹窗智能载入图片标识…" else "已返回目标选择"
                        if (anchor) loadImageMarker()
                    }
                    scope.launch { scroll.animateScrollToItem(0) }
                }, modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = RoundedCornerShape(50),
                    border = if (highlightMarker) androidx.compose.foundation.BorderStroke(2.dp, c.accentText) else null,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (highlightMarker) c.actionPillBg else c.choicePillBg,
                        contentColor = if (highlightMarker) c.accentText else c.choicePillText)) {
                    Text(if (restored != null) "重新选点" else if (anchor) "取消标识" else "补选标识", fontSize = 15.sp,
                        fontWeight = if (highlightMarker) FontWeight.Bold else FontWeight.Medium)
                }
                Button(enabled = canSave,
                    onClick = { submit() }, modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = RoundedCornerShape(50),
                    border = if (canSave) androidx.compose.foundation.BorderStroke(2.dp, c.accentText) else null,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (canSave) c.actionPillBg else c.choicePillBg, contentColor = c.accentText)) {
                    Text(if (saving) "正在保存…" else if (restored != null && edit == original?.let(GkdRuleDocument::customEdit))
                        "已保存" else "确认保存", fontSize = 15.sp,
                        fontWeight = if (canSave) FontWeight.Bold else FontWeight.Medium)
                }
                }
            }
        }
    }
}

@Composable
private fun ControlsCanvas(frame: LearningSnapshot, selected: Int?, marker: Int?, screenshot: android.graphics.Bitmap?, onPoint: (Int, Int) -> Unit) {
    val c = ls
    val latest by rememberUpdatedState(onPoint)
    val visible = remember(frame) { frame.tree.nodes.filter { it.attr["visibleToUser"].toString() == "true" &&
        it.attr["editable"].toString() != "true" }.sortedByDescending { it.attr.int("width").toLong() * it.attr.int("height") } }
    val drawingOrder = remember(visible, selected, marker) {
        if (selected == null && marker == null) visible
        else visible.sortedBy { when (it.id) { selected -> 2; marker -> 1; else -> 0 } }
    }
    Canvas(Modifier.aspectRatio(frame.width.toFloat()/frame.height).background(c.card).pointerInput(frame) {
        detectTapGestures { p ->
            if (p.x >= 0 && p.y >= 0 && p.x < size.width && p.y < size.height) {
                val (x,y) = frame.sourcePoint(p.x,p.y,size.width,size.height)
                latest(x,y)
            }
        }
    }) {
        val sx = size.width/frame.width
        val sy = size.height/frame.height
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
        val canvas = drawContext.canvas.nativeCanvas
        canvas.save()
        canvas.clipRect(0f,0f,size.width,size.height)
        if (screenshot != null) canvas.drawBitmap(screenshot,null,android.graphics.RectF(0f,0f,size.width,size.height),
            Paint(Paint.FILTER_BITMAP_FLAG))
        for (node in drawingOrder) {
            val a = node.attr
            val l = a.int("left")*sx; val t = a.int("top")*sy
            val r = a.int("right")*sx; val b = a.int("bottom")*sy
            if (r <= l || b <= t) continue
            val chosen = selected == node.id || marker == node.id
            paint.style = Paint.Style.STROKE
            paint.color = c.accentText.copy(alpha = if (chosen) 1f else .48f).toArgb()
            paint.strokeWidth = if (chosen) 2.5.dp.toPx() else .7.dp.toPx()
            if (node.id == marker) paint.pathEffect = android.graphics.DashPathEffect(floatArrayOf(8.dp.toPx(),4.dp.toPx()),0f)
            canvas.drawRect(l,t,r,b,paint)
            if (node.id == marker) paint.pathEffect = null
            if (screenshot != null || b-t < 8.dp.toPx() || r-l < 8.dp.toPx() || b-t > size.height*.22f) continue
            paint.style = Paint.Style.FILL
            paint.color = c.textPrimary.toArgb()
            paint.textSize = minOf(11.sp.toPx(),(b-t)*.7f)
            val label = directMarkLabel(node).substringAfterLast('.').take(28)
            val count = paint.breakText(label,true,r-l,null)
            canvas.drawText(label.take(count),(l+r)/2,(t+b-paint.ascent()-paint.descent())/2,paint)
        }
        canvas.restore()
    }
}
