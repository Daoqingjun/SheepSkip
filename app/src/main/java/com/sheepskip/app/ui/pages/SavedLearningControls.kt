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
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.Icon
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
    val base = "learned:$appId:snapshot:$savedAt"
    val active = rules.any { rule ->
        val linked = if (recording) rule.id == recordingRuleId else
            rule.id == base || rule.id == "$base:underlay" ||
                (rule.id.startsWith("$base:window:") && rule.id.substringAfter(":window:").toIntOrNull() != null)
        linked && rule.pkg == appId && settings.isAppEnabled(appId) && settings.isRuleConfiguredEnabled(rule)
    }
    return if (active) LearningStatus.ACTIVE else LearningStatus.SAVED
}

internal fun LearningSnapshotStore.Entry.detail() = if (recording) "第 $step 步"
    else "$nodeCount 个节点" + if (complete) "" else "（不完整）"

@Composable
internal fun LearningCard(
    pkg: String, name: String, status: LearningStatus, detail: String, time: Long,
    editLabel: String, deleteLabel: String, enabled: Boolean, blocked: Boolean,
    onEdit: () -> Unit, onDelete: () -> Unit, issue: String? = null
) {
    val c = ls
    val stamp = remember(time) { SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(Date(time)) }
    LSCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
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
                val note = if (blocked) "该应用已加入白名单，仅可删除" else issue
                if (note != null) Text(note, color = c.textSecondary, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (!blocked && enabled) RuleEditButton(editLabel, onEdit)
            Icon(Icons.Outlined.Delete, deleteLabel, Modifier.size(44.dp)
                .clickable(enabled = enabled, onClick = onDelete).padding(11.dp), tint = c.textTertiary)
        }
    }
}

@Composable
internal fun SavedLearningControls(settings: Settings, idle: Boolean, onOpen: (Long) -> Unit,
    list: SnapshotListState, learned: List<Rule>): androidx.compose.foundation.lazy.LazyListScope.() -> Unit {
    val context = LocalContext.current
    val rulesByApp = remember(learned) { learned.groupBy { it.pkg } }
    val archive = remember { LearningSnapshotStore(context.noBackupFilesDir) }
    val revision by LearningSnapshotStore.revision.collectAsState()
    val notice by LearningSnapshotStore.notice.collectAsState()
    val scope = rememberCoroutineScope()
    val c = ls
    var rows by remember(list) { mutableStateOf(list.entries(revision)) }
    var error by remember(revision) { mutableStateOf("") }
    var deleting by remember(idle, revision) { mutableStateOf<Long?>(null) }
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
            LearningCard(
                pkg = saved.appId, name = label ?: saved.appId,
                status = saved.status(settings, rulesByApp[saved.appId].orEmpty()),
                detail = saved.detail(), time = saved.savedAt,
                editLabel = if (saved.recording) "编辑录制规则" else "编辑快照", deleteLabel = "删除快照",
                enabled = idle && ready, blocked = settings.isWhitelisted(saved.appId),
                onEdit = { onOpen(saved.savedAt) }, onDelete = { deleting = saved.savedAt }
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
        SnapshotEditor(layer, isCurrent, windowIndex > 0,
            labels.mapIndexed { index, label -> label to (index == 0 || saved.windows.isEmpty() ||
                saved.windows.filter { it.windowId != saved.selectedWindow }[index - 1].tree != null) },
            windowIndex, { windowIndex = it },
            onClose = onBack, onSave = { id, candidate, edited ->
            withContext(Dispatchers.IO) {
                check(archive.load(saved.savedAt) == saved) { "快照已变化，请重新打开" }
                require(!settings.isWhitelisted(edited.pkg)) { "白名单应用不能学习" }
                layer.verify(id, edited)
                val pm = context.packageManager
                val name = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(candidate.pkg, 0)).toString() }
                    .getOrDefault(candidate.pkg)
                check(!settings.captureEnabled && !settings.silentMode && !settings.isWhitelisted(candidate.pkg)) {
                    "请先检查白名单、静默模式和录制状态"
                }
                store.upsertLearnedRule(edited.copy(appName = name))
                val repo = (context.applicationContext as com.sheepskip.app.SkipApp).repo
                check(repo.localRulesError == null) { "规则已写入，但重新加载失败，请到自定义名单检查" }
                val learned = repo.localLearned()
                val user = repo.localUser()
                check(learned.any { it.id == edited.id && it.pkg == edited.pkg }) { "规则已写入，但读回失败" }
                AppState.learnedRules.value = learned
                AppState.userRules.value = user
                com.sheepskip.app.priv.AutomationRuntime.reloadCurrentRules()
            }
            val active = (context.applicationContext as com.sheepskip.app.SkipApp).repo.localLearned()
                .firstOrNull { it.pkg == edited.pkg && it.id == edited.id }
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
    windowLabels: List<Pair<String, Boolean>>, windowIndex: Int, switchLayer: (Int) -> Unit, onClose: () -> Unit,
    onSave: suspend (Int, LearnCandidate, Rule) -> Unit) {
    val context = LocalContext.current
    val c = ls
    val scope = rememberCoroutineScope()
    var selection by remember(frame) { mutableStateOf<Pair<Int,LearnCandidate>?>(null) }
    var selecting by remember(frame) { mutableStateOf(false) }
    var anchor by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf(if (frame.tree.activityId == null)
        "系统未提供页面名，可查看保存的画面和控件，暂不能生成规则。请从应用内重新打开该页面再拍。"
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
    val generated = remember(picked) { runCatching {
        val source = LearnedRuleFactory.fromSnapshot(checkNotNull(picked).second, frame.savedAt, background,
            frame.selectedWindow)
        GkdRuleDocument.load(GkdRuleDocument.fromModels(listOf(source))).models.single()
    } }
    val original = generated.getOrNull()
    var edit by remember(original) { mutableStateOf(original?.let(GkdRuleDocument::customEdit)) }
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
                            Text(if (screenshot == null) "静态控件布局" else "已保存画面",
                                color = c.textSecondary, fontSize = 12.sp)
                            Spacer(Modifier.height(4.dp))
                            Text("保存的快照可以点击对应按钮，确认下面智能生成的规则内容、自定义延时、执行动作等操作是否正确。",
                                color = c.textSecondary, fontSize = 12.sp, lineHeight = 17.sp)
                        }
                        Text("${frame.tree.nodes.size} 个节点", color = c.textTertiary, fontSize = 11.sp)
                    }
                    Spacer(Modifier.height(LsSpace.groupAfter))
                    // 由宽度决定高度，整张图随列表滚动；绘制和点击共享同一个画布坐标系。
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        ControlsCanvas(frame, picked?.first, screenshot) { x,y ->
                            if (isCurrent && frame.tree.activityId != null && !saving && !selecting) {
                                val previous = if (anchor) selection else null
                                if (previous == null) selection = null
                                selecting = true
                                message = if (previous == null) "正在核对快照中的目标…" else "正在核对标识和目标…"
                                scope.launch {
                                    try {
                                        val next = withContext(Dispatchers.Default) {
                                            if (previous == null) frame.select(x,y,System.currentTimeMillis())
                                            else previous.first to frame.withAnchor(previous.first,previous.second,x,y)
                                        }
                                        selection = next
                                        anchor = false
                                        val item = next.second
                                        val node = frame.tree.nodes.first { it.id == next.first }
                                        val guard = item.region?.evidence ?: item.conditions.firstOrNull()
                                        message = when {
                                            guard.isNullOrEmpty() && item.region == null -> runCatching { frame.verify(next.first,item) }
                                                .fold({ "已限定应用、页面和唯一目标；可补选标识进一步限定" },
                                                    { it.message ?: "请补选独立标识" })
                                            guard.isNullOrEmpty() -> "区域选点须点「补选标识」，再选独有标题"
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
                        else if (original.contextSelectors.isEmpty()) Text("使用应用、页面及唯一按钮特征定位，可按需补选标识。", color = c.textSecondary, fontSize = 12.sp)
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
                Button(enabled = isCurrent && picked != null && !saving && !selecting, onClick = {
                    anchor = !anchor
                    message = if (anchor) "点选同一弹窗或页面的独有标题或控件，不能与目标相同" else "已返回目标选择"
                    scope.launch { scroll.animateScrollToItem(0) }
                }, modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.buttonColors(containerColor = c.choicePillBg, contentColor = c.choicePillText)) {
                    Text(if (anchor) "取消标识" else "补选标识", fontSize = 15.sp)
                }
                Button(enabled = isCurrent && picked != null && original != null && edit != null && !anchor && !saving &&
                    validation?.isSuccess == true,
                    onClick = {
                        val target = picked ?: return@Button
                        val base = original ?: return@Button
                        val requested = edit ?: return@Button
                        saving = true
                        scope.launch {
                            try {
                                val changed = withContext(Dispatchers.Default) {
                                    val root = GkdRuleDocument.fromModels(listOf(base))
                                    GkdRuleDocument.load(GkdRuleDocument.changeCustom(root,base,requested)).models.single()
                                }
                                onSave(target.first,target.second,changed)
                            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                            catch (e: Exception) {
                                message = e.message ?: "保存失败，请检查规则"
                                android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
                            } finally { saving = false }
                        }
                    }, modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.buttonColors(containerColor = c.actionPillBg, contentColor = c.accentText)) {
                    Text(if (saving) "正在保存…" else "确认保存", fontSize = 15.sp)
                }
                }
            }
        }
    }
}

@Composable
private fun ControlsCanvas(frame: LearningSnapshot, selected: Int?, screenshot: android.graphics.Bitmap?, onPoint: (Int, Int) -> Unit) {
    val c = ls
    val latest by rememberUpdatedState(onPoint)
    val visible = remember(frame) { frame.tree.nodes.filter { it.attr["visibleToUser"].toString() == "true" &&
        it.attr["editable"].toString() != "true" }.sortedByDescending { it.attr.int("width").toLong() * it.attr.int("height") } }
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
        for (node in visible.sortedBy { it.id == selected }) {
            val a = node.attr
            val l = a.int("left")*sx; val t = a.int("top")*sy
            val r = a.int("right")*sx; val b = a.int("bottom")*sy
            if (r <= l || b <= t) continue
            val chosen = selected == node.id
            paint.style = Paint.Style.STROKE
            paint.color = c.accentText.copy(alpha = if (chosen) 1f else .48f).toArgb()
            paint.strokeWidth = if (chosen) 2.5.dp.toPx() else .7.dp.toPx()
            canvas.drawRect(l,t,r,b,paint)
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
