package com.sheepskip.app.ui.pages

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Sync
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.A11yRestore
import com.sheepskip.app.SkipService
import com.sheepskip.app.SnapshotLearningGate
import com.sheepskip.app.priv.AutomationRuntime
import com.sheepskip.app.subpageTransition
import com.sheepskip.app.data.*
import com.sheepskip.app.engine.*
import com.sheepskip.app.ui.LsAlertDialog
import com.sheepskip.app.ui.*
import com.sheepskip.app.ui.theme.LsSpace
import com.sheepskip.app.ui.theme.ls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private sealed interface RecordingEditorRoute {
    data class Draft(val cand: LearnCandidate) : RecordingEditorRoute
    data class Chain(val candidates: List<LearnCandidate>) : RecordingEditorRoute
}

@Composable
internal fun RulesPage(
    settings: Settings,
    repo: RuleRepository,
    store: Store,
    rulesList: androidx.compose.foundation.lazy.LazyListState,
    onOpenSplashLabels: () -> Unit,
    onOpenSources: () -> Unit,
    onOpenCustom: () -> Unit,
    onOpenAiAssistant: () -> Unit,
    onOpenLearning: () -> Unit = {},
    learningPage: Boolean = false,
    onBack: () -> Unit = {},
    onOpenSnapshot: (Long) -> Unit = {},
    snapshotList: SnapshotListState? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    SubscribeSettings(settings)
    val c = ls
    val rulesLoaded by AppState.rulesLoaded.collectAsState()
    val active by repo.activeSubscription.collectAsState()
    val bundled by produceState<SubscriptionClient.Identity?>(null, context, learningPage, active) {
        if (!learningPage && active == null) value = withContext(Dispatchers.IO) { SubscriptionClient.bundledIdentity(context) }
    }
    val updating by ForegroundUpdateChecks.updating.collectAsState()
    val stats by AppState.ruleInventory.collectAsState()
    val pending by AppState.pendingLearns.collectAsState()
    val learned by AppState.learnedRules.collectAsState()
    val userRules by AppState.userRules.collectAsState()
    val localRuleError by Store.localRulesError.collectAsState()
    var showWhitelistDialog by remember { mutableStateOf(false) }
    var showLibraryDialog by remember { mutableStateOf(false) }
    // 在组合阶段读取，避免 LazyColumn 复用旧内容时仍显示录制中、隐藏待确认卡。
    val recording = remember(settings.revision.intValue) { settings.captureEnabled }
    val recordedCount = if (recording) settings.captureCount else 0
    val targetPackage = if (recording) settings.capturePkg else ""
    val service = SkipService.instance
    val marking = service?.directMarkState?.collectAsState()?.value?.active == true
    var learningAttempt by remember { mutableIntStateOf(0) }
    val review = com.sheepskip.app.LearningControlOverlay.reviewBatch
    var focusedBatch by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<Long?>(null) }
    var initialCount by androidx.compose.runtime.saveable.rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(review, recording) {
        if (recording) focusedBatch = null
        else if (review != null && learningPage) {
            focusedBatch = review
            initialCount = AppState.pendingLearns.value.count { it.batch == review }
            rulesList.scrollToItem(0)
            if (com.sheepskip.app.LearningControlOverlay.reviewBatch == review)
                com.sheepskip.app.LearningControlOverlay.reviewBatch = null
        }
    }
    val drafts = remember(pending, focusedBatch) {
        if (focusedBatch == null) pending else pending.filter { it.batch == focusedBatch }.sortedBy { it.step }
    }
    var chainCandidates by remember { mutableStateOf<List<LearnCandidate>?>(null) }
    var draftCandidate by remember { mutableStateOf<LearnCandidate?>(null) }
    var deletingDraft by remember { mutableStateOf<LearnCandidate?>(null) }
    var snapshotGateMessage by remember { mutableStateOf<String?>(null) }
    var deletingBatch by remember { mutableStateOf<List<LearnCandidate>?>(null) }
    var deletingDraftBusy by remember { mutableStateOf(false) }
    val savedSnapshotItems = if (learningPage) SavedLearningControls(settings,
        !marking && !recording, onOpenSnapshot, checkNotNull(snapshotList),
        if (localRuleError == null) learned else emptyList()) else null
    androidx.activity.compose.BackHandler(enabled = learningPage) { onBack() }
    var installedApps by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    /*
     * 白名单里有几条, 只算**装了的**应用。
     *
     * 默认名单按包名写死 (微信、相机、相册…), 里面难免有本机没装的 ——
     * 直接报存储里的大小会出现「这里写 11 个，应用列表里只找得到 6 个」,
     * 两个地方口径不一样，用户会以为丢了。
     */
    val whitelistCount = remember(settings.revision.intValue, installedApps, rulesLoaded) {
        installedApps.count { settings.isWhitelisted(it.first) }
    }


    // 备份与恢复
    val backup = remember { RuleBackup(context) }
    var backupMsg by remember { mutableStateOf("") }
    var pendingImportText by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    // 导出: SAF 创建文件
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data ?: return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val summary = backup.writeDocument(uri, store.nativeRulesText(), settings)
                    "已导出 ${summary.learned + summary.user} 条规则"
                } catch (e: Exception) {
                    "导出失败：${e.message ?: "未知错误"}"
                }
            }
            backupMsg = res
        }
    }

    // 导入: SAF 打开文件
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data ?: return@rememberLauncherForActivityResult
        scope.launch {
            val read = withContext(Dispatchers.IO) { runCatching { backup.readDocument(uri) } }
            read.onSuccess { pendingImportText = it }
                .onFailure { backupMsg = "读取文件失败：${it.message ?: "未知错误"}" }
        }
    }

    fun launchExport() {
        exportLauncher.launch(
            Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = RuleBackup.MIME
                putExtra(Intent.EXTRA_TITLE, backup.suggestedFileName())
            }
        )
    }

    fun launchImport() {
        importLauncher.launch(
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
        )
    }

    LaunchedEffect(learningPage, if (learningPage) targetPackage else "") {
        // 自定义规则页只在录制时需要当前应用名，不为页面转场枚举整机应用。
        if (learningPage && targetPackage.isBlank()) return@LaunchedEffect
        installedApps = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            if (learningPage) {
                val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(targetPackage, 0)).toString() }
                    .getOrDefault(targetPackage)
                return@withContext listOf(targetPackage to label)
            }
            pm.getInstalledApplications(0)
                .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
                .map { it.packageName to pm.getApplicationLabel(it).toString() }
                .sortedBy { it.second }
        }
    }

    fun reloadAll() {
        val learnedList = store.loadLearnedRules()
        val userList = store.loadUserRules()
        AppState.learnedRules.value = learnedList
        AppState.userRules.value = userList
        store.publishPending()
        com.sheepskip.app.priv.AutomationRuntime.reloadCurrentRules()
    }

    val custom = remember(learned, userRules) { customByPackage(userRules, learned) }
    val manualCount = custom.values.sumOf { rows -> rows.count { it.source == RuleSource.USER } }
    val learnedCount = custom.values.sumOf { it.size } - manualCount

    val pageContent: @Composable (androidx.compose.ui.unit.Dp) -> Unit = { contentTop ->
    Box(modifier = modifier.fillMaxSize()) {
        /*
         * 顶部让位统一（2026-11-20 用户反馈「规则页标题位置和设置页不一致」）：
         * 原来自带 top=12dp 的 contentPadding + PageHeader 内部的 inset，
         * 等于让了两次，标题比设置页低二十多 dp。现在只由 contentPadding 让一次，
         * PageHeader 传 insetTop = false。
         */
        val statusTop = androidx.compose.foundation.layout.WindowInsets.statusBars
            .asPaddingValues().calculateTopPadding()
        fun androidx.compose.foundation.lazy.LazyListScope.ruleSettings() {
            if (!learningPage) {
            item { PageHeader("默认走规则匹配，再全局兜底", insetTop = false, itemGap = LsSpace.rulesGap) }
            /* 2026-12-09：暂时隐藏 AI 规则助手入口，保留实现以便后续恢复。
            item {
                LSCard {
                    SettingRow(
                        title = "AI 规则助手",
                        subtitle = "采集节点、生成草稿，审阅后确认启用",
                        onClick = onOpenAiAssistant,
                        trailing = { Text("›", fontSize = 22.sp, color = c.textTertiary) }
                    )
                }
            }
            */

            item {
                SectionHeader("规则设置", hint = "支持自定义订阅源与规则")
            }

            // GKD 规则订阅：内置基线与实际叠加的下载订阅分别标注。
            item {
                var checkResult by remember { mutableStateOf<String?>(null) }
                val foregroundNotice by com.sheepskip.app.engine.ForegroundUpdateChecks.subscription.collectAsState()
                val probing by ForegroundUpdateChecks.subscriptionChecking.collectAsState()
                val busy = updating != null || probing
                LSCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("GKD订阅源", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = c.textPrimary)
                        Spacer(Modifier.width(8.dp))
                        TinyBadge("仅供学习测试")
                        Spacer(Modifier.weight(1f))
                        Box(Modifier.clip(RoundedCornerShape(50)).background(c.accent.copy(alpha = .12f))
                            .clickable(enabled = !busy) {
                                scope.launch {
                                    checkResult = ForegroundUpdateChecks.updateSource(context, "main").message
                                }
                            }.padding(horizontal = 12.dp, vertical = 6.dp)) {
                            Text(if (busy) "检查中…" else "检查更新", fontSize = 12.sp,
                                fontWeight = FontWeight.Medium, color = c.accentText)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                @androidx.compose.runtime.Composable
                                fun stat(v: String, label: String) {
                                    Row(verticalAlignment = Alignment.Bottom) {
                                        Text(v, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = c.textPrimary)
                                        Spacer(Modifier.width(3.dp))
                                        Text(label, fontSize = 10.sp, color = c.textTertiary, modifier = Modifier.padding(bottom = 2.dp))
                                    }
                                }
                                stat("${stats.byApp.size}", "覆盖应用")
                                stat("${stats.total}", "规则总数")
                            }
                            Spacer(Modifier.height(6.dp))
                            val effective = active ?: bundled
                            Text(
                                effective?.let { "主订阅源 · id${it.id} · v${it.version}" }
                                    ?: "订阅信息暂不可用",
                                fontSize = 12.sp,
                                color = c.textSecondary
                            )
                        }
                        GreenPill("修改订阅源", small = true, onClick = onOpenSources)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("主订阅及内置 ${stats.main} 条 · 辅助去重新增 ${stats.auxiliary} 条 · 本机 ${stats.local} 条",
                        fontSize = 12.sp, color = c.textSecondary)
                    (checkResult ?: foregroundNotice?.takeIf { it.source == settings.subUrl.trim() }?.message)?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(it, fontSize = 12.sp, color = if (foregroundNotice?.hasUpdate == true) c.accentText else c.textSecondary)
                    }
                }
            }

            // ---- 全屏品牌广告（通用兜底） ----
            item {
                LSCard {
                    /*
                     * 开关就放在标题这一行。
                     *
                     * 原来标题下面还有一行 SettingRow（「启用全屏品牌广告兜底」+ 副标题），
                     * 和卡片开头的标题/徽章/说明重复了一遍，用户明确要求合并成一行。
                     */
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "全局开屏广告", fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                            color = c.textPrimary
                        )
                        Spacer(Modifier.width(8.dp))
                        TinyBadge("默认启用")
                        Spacer(Modifier.weight(1f))
                        LSSwitch(checked = settings.fallbackEnabled) {
                            settings.fallbackEnabled = it
                            reloadAll()
                        }
                    }
                    Spacer(Modifier.height(5.dp))
                    Text(
                        "结合文案、控件和页面特征识别开屏广告，也支持有结构特征的无文字按钮。",
                        fontSize = 12.5.sp,
                        lineHeight = 19.sp,
                        color = c.textSecondary
                    )
                    Spacer(Modifier.height(8.dp))
                    LSHorizontalDivider()
                    val customCount = remember(settings.revision.intValue) { settings.customSplashLabels().size }
                    SettingRow(
                        title = "开屏跳过文案",
                        subtitle = "跳过、skip、广告 · 已自定义 $customCount 条",
                        onClick = onOpenSplashLabels,
                        trailing = { Text("›", fontSize = 16.sp, color = c.textTertiary) }
                    )
                }
            }

            item {
                LSCard {
                    SettingRow("自定义规则", "通过快照学习创建规则，管理已有草稿", onClick = onOpenLearning,
                        trailing = { Text("${pending.size} 条待确认  ›", color = c.accentText, fontSize = 12.sp) })
                }
            }
            item {
                LSCard {
                    SettingRow(title = "自定义名单",
                        subtitle = "${manualCount + learnedCount} 条 · ${custom.keys.count { it.isNotBlank() }} 个应用",
                        trailing = { Text("›", fontSize = 22.sp, color = c.textTertiary) },
                        onClick = onOpenCustom)
                }
            }

            // ---- 备份与恢复 ----
            item {
                SectionHeader("备份与恢复", hint = "本地文件导入与导出")
            }
            item {
                /*
                 * 改用 SettingRow 结构（2026-11-20 用户反馈「行距和左边距不统一」）：
                 * 原来这里是 16sp 标题 + 5dp 间距的自定义排版，与同页「应用白名单」卡
                 * 的 SettingRow（15sp 标题 + 2dp 间距 + 10dp 行内上下留白）不是一套。
                 * 现在两张卡同构，左边距与行距自然一致。
                 */
                LSCard {
                    SettingRow(
                        title = "导出为 JSON 文件",
                        subtitle = "自学习 $learnedCount 条 · 手动 $manualCount 条 · 含开关配置",
                        trailing = {
                            GreenPill("导出", small = true, onClick = { launchExport() })
                        }
                    )
                    LSHorizontalDivider()
                    SettingRow(
                        title = "导入规则与恢复备份",
                        subtitle = "支持导入 GKD、李跳跳规则库，或恢复羊跳跳备份",
                        trailing = {
                            OutlinePill("导入", small = true, onClick = { launchImport() })
                        }
                    )
                    if (localRuleError != null) {
                        Text("本地规则未更新：$localRuleError\n原文件已保留；有可用旧快照时继续使用旧快照。", fontSize = 11.5.sp, color = c.textSecondary)
                    }
                    if (backupMsg.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(backupMsg, fontSize = 11.5.sp, color = c.textTertiary)
                    }
                }
            }

            /* 2026-12-19：按要求暂时隐藏规则覆盖应用入口，保留实现以便恢复。
            item {
                AddActionButton("规则覆盖应用") { showLibraryDialog = true }
            }
            */

            /*
             * ---- 应用白名单 ----
             *
             * 白名单是「这个应用我完全不想被碰」, 和「关掉开关」不是一回事 (见详情页说明)。
             * 单独列一个入口, 是因为它是**唯一**一个跨应用、需要集中查看与撤销的名单 ——
             * 分散在每个应用的详情页里, 用户加过哪些根本记不住。
             */
            item {
                Spacer(Modifier.height(4.dp))
                SectionHeader("应用白名单", hint = "引擎完全不介入")
            }
            item {
                LSCard {
                    SettingRow(
                        title = "白名单应用",
                        subtitle = "在应用中加入白名单后，会显示在此",
                        onClick = { showWhitelistDialog = true },
                        trailing = {
                            Text(
                                if (whitelistCount > 0) "$whitelistCount 个 ›" else "›",
                                fontSize = 13.sp,
                                color = c.textTertiary
                            )
                        }
                    )
                }
            }

            }
            // ---- 自定义规则：录制与草稿 ----
            if (!learningPage) return
            item {
                SubpageIntro("通过快照选择控件创建规则；已有草稿仍可确认、组合或删除。")
                LSCard {
                    SettingRow(title = "快照学习", subtitle = if (marking) "已开启 · 关闭开关可停止" else "在目标应用复现窗口后点击快照保存",
                        trailing = {
                            key(marking, learningAttempt) {
                            LSSwitch(checked = marking, interactive = !recording) { enabled ->
                                if (!enabled) service?.stopDirectMark()
                                else {
                                    val gate = SnapshotLearningGate.message(
                                        AutomationRuntime.isSelected(context),
                                        A11yRestore.isMainAuthorized(context))
                                    if (gate != null) {
                                        if (AutomationRuntime.isSelected(context))
                                            android.widget.Toast.makeText(context, gate, android.widget.Toast.LENGTH_LONG).show()
                                        else snapshotGateMessage = gate
                                    } else runCatching {
                                        checkNotNull(SkipService.instance) { "无障碍服务尚未连接，请稍后重试" }.startSnapshotLearning(c, includeImage = true)
                                    }.fold({ android.widget.Toast.makeText(context, "目标页面或弹窗出现时点「快照」，长按退出", android.widget.Toast.LENGTH_SHORT).show() },
                                        { android.widget.Toast.makeText(context, it.message ?: "暂时无法学习", android.widget.Toast.LENGTH_SHORT).show() })
                                }
                                learningAttempt++
                            }
                            }
                        })
                }
            }
            /* 2026-12-19：按用户要求暂时隐藏连续录制入口，保留实现和旧草稿。
            item {
                LSCard {
                    SettingRow(title = "连续录制", subtitle = if (recording) {
                        val who = installedApps.firstOrNull { it.first == targetPackage }?.second ?: targetPackage
                        "录制中 · $who · 已录 $recordedCount 条"
                    } else "正常点击演示，自动采集节点并按顺序生成草稿；不截屏、不代点", trailing = {
                        val control = SkipService.instance?.learning
                        key(recording, control?.visible, learningAttempt) {
                        LSSwitch(checked = recording || control?.visible == true,
                            interactive = !marking) { enabled ->
                            when {
                                !enabled && recording -> control?.finish()
                                !enabled -> control?.cancel("用户取消")
                                else -> control?.show(c) ?: android.widget.Toast.makeText(
                                    context, "请先开启普通无障碍服务", android.widget.Toast.LENGTH_SHORT).show()
                            }
                            learningAttempt++
                        }
                        }
                    })
                }
            }
            */

        }

        LazyColumn(
            state = rulesList,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp,
                top = contentTop, bottom = if (learningPage) LsSpace.card else LsSpace.navClearance),
            modifier = Modifier.navigationBarsPadding().imePadding(),
            verticalArrangement = Arrangement.spacedBy(if (learningPage) LsSpace.card else LsSpace.rulesGap)
        ) {
            if (focusedBatch == null || !learningPage) ruleSettings()
            else {
                item(key = "review:header") {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("本次录制 · ${drafts.size} 条待确认", color = c.textPrimary, modifier = Modifier.weight(1f))
                        OutlinePill("全部草稿", small = true, onClick = { focusedBatch = null })
                    }
                }
                if (drafts.isEmpty()) item(key = "review:empty") {
                    LSCard {
                        Text(if (initialCount == 0) "本次未录到可识别的点击" else "本次草稿已处理完毕",
                            fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.textPrimary)
                        Spacer(Modifier.height(6.dp))
                        Text(if (initialCount == 0) "等悬浮按钮变为「停止」后，再点目标按钮。部分应用不会提供点击信息。"
                            else "点「全部草稿」查看其他草稿。已保存的规则可在「自定义名单」中修改。", color = c.textSecondary, fontSize = 12.sp)
                        // 连续录制入口暂停，空批次仅保留查看与返回。
                    }
                }
            }
            if (!learningPage) return@LazyColumn
            if (drafts.isNotEmpty() && !recording) {
                drafts.groupBy { it.pkg to it.batch }.values.filter { it.size in 2..20 }.forEach { batch ->
                    item(key = "chain:${batch.first().pkg}:${batch.first().batch}") {
                        LSCard {
                            SettingRow(title = "组合为多步规则 · ${batch.size} 步",
                                subtitle = "${batch.first().appName} · ${fmtDate(batch.minOf { it.time })}",
                                trailing = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        IconButton(enabled = !marking && !deletingDraftBusy,
                                            onClick = { deletingBatch = batch.toList() }) {
                                            Icon(Icons.Default.Delete, "删除这组草稿", tint = c.textSecondary)
                                        }
                                        Text("›", color = c.accentText)
                                    }
                                }, onClick = {
                                    if (!marking && !deletingDraftBusy) chainCandidates=batch.sortedBy { it.step }
                                })
                        }
                    }
                }
                item(key = "drafts:title") { SectionHeader("规则草稿", hint = "逐条确认后才生效") }
                items(drafts.size, key = { i -> drafts[i].let { "draft:${it.batch}:${it.time}:${it.step}" } }) { idx ->
                    val cand = drafts[idx]
                    val preview = remember(cand) { runCatching {
                        GkdRuleDocument.load(GkdRuleDocument.fromModels(listOf(LearnedRuleFactory.fromRecording(cand)))).models.single()
                    } }
                    LearningCard(
                        pkg = cand.pkg, name = cand.appName, status = LearningStatus.DRAFT,
                        detail = "第 ${cand.step} 步", time = cand.time,
                        editLabel = if (preview.isFailure) "查看草稿问题" else "确认录制规则", deleteLabel = "删除草稿",
                        enabled = !recording && !marking && !deletingDraftBusy, blocked = settings.isWhitelisted(cand.pkg),
                        onEdit = { draftCandidate = cand }, onDelete = { deletingDraft = cand },
                        issue = preview.exceptionOrNull()?.let { it.message ?: "请重新录制" }
                    )
                }
            }

            if (focusedBatch != null && drafts.isNotEmpty()) return@LazyColumn

            item {
                SectionHeader("本机快照")
                Spacer(Modifier.height(LsSpace.groupAfter))
            }
            savedSnapshotItems?.invoke(this)

        }
    }

    }
    val recordingRoute: RecordingEditorRoute? = if (learningPage) {
        draftCandidate?.let(RecordingEditorRoute::Draft)
            ?: chainCandidates?.let(RecordingEditorRoute::Chain)
    } else null
    AnimatedContent(
        targetState = recordingRoute,
        transitionSpec = { subpageTransition(targetState != null) },
        label = "recordingEditor"
    ) { route ->
        when (route) {
            is RecordingEditorRoute.Draft -> RecordingDraftPage(route.cand, settings, store, repo,
                onBack = { draftCandidate = null }, onSaved = { draftCandidate = null; reloadAll() })
            is RecordingEditorRoute.Chain -> RecordingChainPage(route.candidates, null, settings, store, repo, true,
                onBack = { chainCandidates = null }, onSaved = { chainCandidates = null; reloadAll() })
            null -> {
    if (learningPage) {
        var showTutorial by rememberSaveable { mutableStateOf(false) }
        SubpageHeader("自定义规则", onBack, rulesList, trailing = {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(50)).background(c.card)
                .lsEdge(RoundedCornerShape(50)).clickable { showTutorial = true },
                contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.Info, "自定义规则教程", tint = c.textPrimary, modifier = Modifier.size(20.dp))
            }
        }) { top -> pageContent(if (focusedBatch == null) top else top + LsSpace.card) }
        if (showTutorial) {
            val close = { showTutorial = false }
            LsAlertDialog(onDismissRequest = close,
                title = { Text("自定义规则教程", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
                text = {
                    Text(
                        "打开目标应用的页面，使用快照选择控件，即可创建自定义规则。说明如下：\n\n" +
                            "开启快照学习，在目标页面或弹窗上点「快照」。若同时取得弹窗和底页，可切换查看。先选操作目标，再核对同一层的页面标识，确认无误后保存规则。\n\n" +
                            /* 连续录制说明暂时隐藏，原草稿和编辑功能保留。
                            "已有录制草稿可独立保存，或组合为多步规则；多个前置表示任一成功，不是全部。\n\n" +
                            */
                            "小技巧：在下拉通知栏中可以启用快照的磁贴图标，遇到需要自定义规则的场景时可快速抓取。",
                        modifier = Modifier.heightIn(max = (androidx.compose.ui.platform.LocalWindowInfo.current.containerDpSize.height - 252.dp).coerceAtLeast(48.dp))
                            .verticalScroll(rememberScrollState()),
                        fontSize = 13.sp, lineHeight = 19.sp, color = c.textSecondary)
                }, confirmButton = { Text("我知道了") }, onConfirm = close)
        }
    } else pageContent(WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + LsSpace.statusGlass)

    if (showLibraryDialog) {
        RuleLibraryDialog(
            counts = stats.byApp,
            settings = settings,
            nameOf = remember(installedApps) { installedApps.toMap() },
            onDismiss = { showLibraryDialog = false },
            onChanged = { reloadAll() }
        )
    }

    if (showWhitelistDialog) {
        WhitelistDialog(
            settings = settings,
            nameOf = remember(installedApps) { installedApps.toMap() },
            onDismiss = { showWhitelistDialog = false },
            onChanged = { reloadAll() }
        )
    }

    snapshotGateMessage?.let { message ->
        LsAlertDialog(
            onDismissRequest = { snapshotGateMessage = null },
            title = { Text("无障碍服务未开启") },
            text = { Text(message) },
            confirmButton = { Text("去开启") },
            onConfirm = {
                snapshotGateMessage = null
                openAccessibilitySettings(context)
            },
            dismissButton = { Text("取消") }
        )
    }

    deletingBatch?.let { batch ->
        LsAlertDialog(onDismissRequest = { if (!deletingDraftBusy) deletingBatch = null },
            title = { Text("删除这组草稿？") },
            text = { Text("将删除 ${batch.first().appName} 本次的 ${batch.size} 条待确认草稿。不会删除已保存规则、快照或其他批次。") },
            dismissButton = { Text("取消") }, confirmButton = { Text(if (deletingDraftBusy) "删除中…" else "删除整组") },
            onConfirm = {
                if (!deletingDraftBusy) {
                    deletingDraftBusy = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                check(!settings.captureEnabled) { "请先停止录制" }
                                store.updatePending { saved ->
                                    val current = saved.filter { it.pkg == batch.first().pkg && it.batch == batch.first().batch }
                                    check(current.size == batch.size && current.toSet() == batch.toSet()) { "草稿已变化，请重新确认" }
                                    saved.filterNot { it.pkg == batch.first().pkg && it.batch == batch.first().batch }
                                }
                            }
                            deletingBatch = null
                            reloadAll()
                        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (e: Exception) { android.widget.Toast.makeText(context, "未删除：${e.message}", android.widget.Toast.LENGTH_LONG).show() }
                        finally { deletingDraftBusy = false }
                    }
                }
            })
    }

    deletingDraft?.let { candidate ->
        LsAlertDialog(onDismissRequest = { if (!deletingDraftBusy) deletingDraft = null },
            title = { Text("删除这条草稿？") },
            text = { Text("仅移除 ${candidate.appName} 第 ${candidate.step} 步，不影响已保存规则和其他草稿。") },
            dismissButton = { Text("取消") }, confirmButton = { Text(if (deletingDraftBusy) "删除中…" else "删除") },
            onConfirm = {
                if (!deletingDraftBusy) {
                    deletingDraftBusy = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { store.removePending(candidate) }
                            deletingDraft = null
                            reloadAll()
                        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (e: Exception) { android.widget.Toast.makeText(context, "未删除：${e.message}", android.widget.Toast.LENGTH_LONG).show() }
                        finally { deletingDraftBusy = false }
                    }
                }
            })
    }

    // 导入确认
    val importText = pendingImportText
    if (importText != null) {
        var parsed by remember { mutableStateOf<RuleBackup.Parsed?>(null) }
        var parseErr by remember { mutableStateOf<String?>(null) }
        var acceptPartial by remember(importText) { mutableStateOf(false) }
        LaunchedEffect(importText) {
            try {
                parsed = withContext(Dispatchers.Default) {
                    backup.parseBackup(importText, installedApps.mapTo(hashSetOf()) { it.first } + repo.gkdByApp.keys)
                }
            } catch (e: Exception) {
                parseErr = e.message ?: "文件格式不正确"
            }
        }
        val p = parsed
        LsAlertDialog(
            onDismissRequest = { pendingImportText = null },
            title = { Text("导入规则", fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                if (parseErr != null) {
                    Text("无法解析该文件：$parseErr", fontSize = 13.sp, color = c.textSecondary)
                } else if (p != null) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(
                            "已识别：${p.sourceLabel}\n· 自学习规则 ${p.learned.size} 条\n· 本地规则 ${p.user.size} 条\n" +
                                "\n按应用、分组 key 合并；同 key 同名组整体替换，其余原样保留。" +
                                (if (p.settings != null) "\n同时恢复备份中的分类配置。" else "\n不会更改现有分类配置。"),
                            fontSize = 13.sp, color = c.textSecondary
                        )
                        if (p.notices.isNotEmpty()) {
                            Text("\n转换说明：\n${p.notices.joinToString("\n")}", fontSize = 12.sp, color = c.textSecondary)
                        }
                        if (p.issues.isNotEmpty() || p.notices.isNotEmpty()) {
                            if (p.issues.isNotEmpty()) Text("\n以下 ${p.issues.size} 项未转换：\n${p.issues.joinToString("\n")}", fontSize = 12.sp, color = c.textSecondary)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = acceptPartial, onCheckedChange = { acceptPartial = it })
                                Text("我已了解转换说明，仅导入上述规则", fontSize = 12.sp, color = c.textSecondary)
                            }
                        }
                    }
                } else {
                    Text("解析中…", fontSize = 13.sp, color = c.textSecondary)
                }
            },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), 
                    onClick = {
                        val pp = p
                        if (pp != null) {
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    try {
                                        // Validate and atomically save the complete native document first.
                                        store.importNativeRules(pp.nativeRulesText)
                                        if (pp.settings != null) backup.applyBackup(pp, settings, replace = false)
                                        "已导入 ${pp.learned.size + pp.user.size} 条规则"
                                    } catch (e: Exception) {
                                        "导入失败：${e.message ?: "未知错误"}"
                                    }
                                }
                                backupMsg = res
                                pendingImportText = null
                                reloadAll()
                            }
                        } else {
                            pendingImportText = null
                        }
                    },
                    enabled = p != null && (p.learned.isNotEmpty() || p.user.isNotEmpty() || p.settings != null) &&
                        ((p.issues.isEmpty() && p.notices.isEmpty()) || acceptPartial)
                ) { Text("导入", color = c.accentText) }
            },
            dismissButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = { pendingImportText = null }) {
                    Text("取消", color = c.choicePillText)
                }
            }
        )
    }
            }
        }
    }
}

@Composable
internal fun RecordingDraftPage(cand: LearnCandidate, settings: Settings, store: Store, repo: RuleRepository,
    onBack: () -> Unit, onSaved: () -> Unit) {
    val context = LocalContext.current
    val c = ls
    val scope = rememberCoroutineScope()
    val preview = remember(cand) { runCatching {
        GkdRuleDocument.load(GkdRuleDocument.fromModels(listOf(LearnedRuleFactory.fromRecording(cand)))).models.single()
    } }
    val original = preview.getOrNull()
    var edit by remember(cand) { mutableStateOf(original?.let(GkdRuleDocument::customEdit)) }
    var saving by remember(cand) { mutableStateOf(false) }
    var discarding by remember(cand) { mutableStateOf(false) }
    var error by remember(cand) { mutableStateOf("") }
    var nodesNotice by remember(cand) { mutableStateOf("正在读取本步节点记录…") }
    LaunchedEffect(cand) {
        nodesNotice = withContext(Dispatchers.IO) {
            runCatching { LearningSnapshotStore(context.noBackupFilesDir).loadRecordingNodes(cand) }.fold(
                onSuccess = { entry -> if (entry == null) "本步仅保留点击目标，窗口节点未能保存或来自旧版录制。"
                    else "本步窗口节点 ${entry.tree.nodes.size} 个 · ${if (entry.tree.complete) "读取完整" else "读取不完整"} · " +
                        if (entry.targetId != null) "目标仍在副本中；这是点击后的页面，不是点击前截图。"
                        else "点击目标已变化或无法唯一关联；不使用新页面替换原点击目标。" },
                onFailure = { "本步节点记录不可用，原点击草稿保留。" })
        }
    }
    val scroll = androidx.compose.foundation.lazy.rememberLazyListState()
    androidx.activity.compose.BackHandler { if (!saving) onBack() }
    SubpageHeader("确认录制规则", onBack, scroll, backEnabled = !saving) { top ->
        Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
            LazyColumn(Modifier.weight(1f), state = scroll,
                contentPadding = PaddingValues(start = LsSpace.page, end = LsSpace.page, top = top, bottom = LsSpace.card),
                verticalArrangement = Arrangement.spacedBy(LsSpace.card)) {
                item { SubpageIntro("第 ${cand.step} 步 · 本页仅保存独立规则；多步关系请返回后选择「组合为多步规则」。返回保留草稿，录制不截屏、不代点。") }
                item { LSCard { Text(nodesNotice, color = c.textSecondary, fontSize = 12.sp) } }
                item { LSCard {
                    Text(cand.appName.ifBlank { cand.pkg }, color = c.textPrimary, fontWeight = FontWeight.SemiBold)
                    Text(cand.activity ?: cand.pkg, color = c.textSecondary, fontSize = 12.sp)
                    Spacer(Modifier.height(LsSpace.card))
                    if (original != null && edit != null) CustomRuleFields(original, checkNotNull(edit), !saving) { edit = it }
                    else Text(preview.exceptionOrNull()?.message ?: "无法生成规则，请重新录制", color = c.textPrimary)
                } }
                if (error.isNotEmpty()) item { Text(error, color = c.textPrimary) }
            }
            LSCard(Modifier.padding(horizontal = LsSpace.page, vertical = LsSpace.listGap), padding = LsSpace.listGap) {
                Row(horizontalArrangement = Arrangement.spacedBy(LsSpace.listGap)) {
                    Button(enabled = !saving, onClick = { discarding = true },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.buttonColors(containerColor = c.choicePillBg, contentColor = c.choicePillText)) {
                        Text("放弃草稿")
                    }
                    Button(enabled = !saving && original != null && edit != null, onClick = {
                        saving = true
                        scope.launch {
                            var persisted = false
                            try {
                                val message = withContext(Dispatchers.IO) {
                                    check(!settings.captureEnabled && !settings.silentMode && !settings.isWhitelisted(cand.pkg)) {
                                        "请先退出录制、静默或白名单"
                                    }
                                    val latest = store.requirePending(cand)
                                    check(latest == cand) { "草稿已变化，请重新打开" }
                                    val base = checkNotNull(original)
                                    val rule = GkdRuleDocument.load(GkdRuleDocument.changeCustom(
                                        GkdRuleDocument.fromModels(listOf(base)), base, checkNotNull(edit))).models.single()
                                    RecordingHistory(latest.time, latest.pkg, latest.batch, latest.step,
                                        GkdRuleDocument.fromModels(listOf(rule))).validate()
                                    store.upsertLearnedRule(rule)
                                    persisted = true
                                    LearningSnapshotStore(context.noBackupFilesDir).saveRecording(latest, rule)
                                    val saved = synchronized(repo) {
                                        check(repo.localRulesError == null) { "本地规则加载失败，草稿已保留" }
                                        repo.localLearned().firstOrNull { it.pkg == rule.pkg && it.id == rule.id }
                                    } ?: error("未能读回规则，草稿已保留")
                                    val type = SkipType.of(saved.skipType)?.label ?: saved.skipType
                                    val status = when {
                                        settings.isWhitelisted(saved.pkg) -> "应用在白名单中，不执行"
                                        !settings.isAppEnabled(saved.pkg) -> "应用未启用，请检查应用开关"
                                        repo.isDisabledFor(saved.pkg, saved) || settings.isRuleDisabled(saved.pkg, saved.id) -> "这条规则已停用"
                                        !settings.isRuleGroupEnabled(saved.pkg, saved) -> "请检查「$type」分类和规则组开关"
                                        settings.silentMode -> "静默模式下暂停执行"
                                        else -> null
                                    }
                                    store.removePending(cand)
                                    status?.let { "已保存，$it" } ?: Store.CONFIRMED_RULE_MESSAGE
                                }
                                android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
                                onSaved()
                            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                            catch (e: Exception) {
                                error = (if (persisted) "规则已写入，后续处理失败，请到自定义名单检查；草稿保留" else "未保存，草稿已保留") + "：${e.message}"
                            } finally { saving = false }
                        }
                    }, modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.buttonColors(containerColor = c.actionPillBg, contentColor = c.accentText)) {
                        Text(if (saving) "正在保存…" else "确认保存")
                    }
                }
            }
        }
    }
    if (discarding) LsAlertDialog(onDismissRequest = { discarding = false },
        title = { Text("放弃这条草稿？") }, text = { Text("只移除本条待确认草稿，不会删除已保存规则或同次录制的其他步骤。") },
        dismissButton = { Text("取消") }, confirmButton = { Text("放弃草稿") }, onConfirm = {
            discarding = false
            saving = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { store.requirePending(cand); store.removePending(cand) }
                    onSaved()
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (e: Exception) { error = "未移除草稿：${e.message}" }
                finally { saving = false }
            }
        })
}

/** 时间戳格式化 */
private fun fmtDate(ts: Long): String =
    java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
        .format(java.util.Date(ts))

@Composable
private fun CategoryRow(
    name: String,
    count: Int,
    checked: Boolean,
    subtitle: String? = null,
    interactive: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    val c = ls
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(if (checked) c.accent else c.textTertiary)
        )
        Spacer(Modifier.width(9.dp))
        Column {
            Text(name, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.textPrimary)
            if (subtitle != null) {
                Text(subtitle, fontSize = 10.sp, color = c.textTertiary)
            }
        }
        Spacer(Modifier.width(6.dp))
        Text("$count", fontSize = 12.sp, color = c.textTertiary)
        Spacer(Modifier.weight(1f))
        if (interactive) {
            LSSwitch(checked = checked, onCheckedChange = onCheckedChange)
        } else {
            LSSwitch(checked = false, interactive = false, onCheckedChange = {})
        }
    }
}

/** 「规则覆盖应用 / 手动添加规则」共用的入口样式。 */
@Composable
private fun AddActionButton(text: String, onClick: () -> Unit) {
    val c = ls
    Surface(
        modifier = Modifier.fillMaxWidth().clickable { onClick() },
        shape = RoundedCornerShape(16.dp),
        color = c.accentSoft
    ) {
        Row(
            Modifier.padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Filled.Add, null, tint = c.accentText, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(text, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = c.accentText)
        }
    }
}

/** 应用列表里的一行: 包名 + 显示名(可能为空) + 规则条数 */
private data class PkgRow(val pkg: String, val name: String, val count: Int)

/**
 * 带实时搜索的应用列表。
 *
 * 搜「应用名」和「包名」都行 —— 用户记得住「酷安」, 记不住 `com.coolapk.market`;
 * 反过来做规则时又常常按包名找。两个都匹配才不用来回切。
 */
@Composable
private fun PkgSearchList(
    rows: List<PkgRow>,
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    listHeight: androidx.compose.ui.unit.Dp,
    onPick: ((PkgRow) -> Unit)? = null,
    trailing: (@Composable (PkgRow) -> Unit)? = null
) {
    val c = ls
    val filtered = remember(rows, query) {
        val q = query.trim()
        if (q.isEmpty()) rows.take(120)
        else rows.filter {
            it.pkg.contains(q, true) || (it.name.isNotEmpty() && it.name.contains(q, true))
        }.take(120)
    }
    Column {
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = { Text(placeholder, fontSize = 13.sp, color = c.textTertiary) },
            leadingIcon = { Icon(Icons.Filled.Search, null, tint = c.textTertiary, modifier = Modifier.size(18.dp)) },
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(LsSpace.card))
        Text("${filtered.size} 个应用", fontSize = 11.sp, color = c.textTertiary)
        Spacer(Modifier.height(LsSpace.card))
        LazyColumn(Modifier.height(listHeight)) {
            items(filtered.size) { i ->
                val e = filtered[i]
                Row(
                    Modifier
                        .fillMaxWidth()
                        .then(if (onPick != null) Modifier.clickable { onPick.invoke(e) } else Modifier)
                        .padding(vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            e.name.ifEmpty { e.pkg },
                            fontSize = 13.sp,
                            color = c.textPrimary,
                            maxLines = 1
                        )
                        Text(
                            e.pkg + if (e.count > 0) " · ${e.count} 条" else "",
                            fontSize = 10.sp,
                            color = c.textTertiary,
                            maxLines = 1
                        )
                    }
                    trailing?.invoke(e)
                }
            }
        }
    }
}

@Composable
private fun WhitelistDialog(
    settings: Settings,
    nameOf: Map<String, String>,
    onDismiss: () -> Unit,
    onChanged: () -> Unit
) {
    val c = ls
    /*
     * 读一次版本号即订阅: 移出一个之后列表要立刻少一行。
     * 白名单是 Set, Compose 感知不到它内部的变化, 只能靠这个版本号。
     */
    val rev = settings.revision.intValue
    val rows = remember(rev, nameOf) {
        nameOf.keys
            // 与应用详情一致，包含系统默认免扫描及用户手动加入的应用。
            .filter { settings.isWhitelisted(it) }
            .map { PkgRow(it, nameOf[it] ?: "", 0) }
            .sortedBy { it.name }
    }
    LsAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("应用白名单", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.textPrimary) },
        text = {
            Column {
                Text(
                    "普通系统应用默认免扫描，主题、商店和浏览器等明确例外按规则处理。\n" +
                        "白名单中的应用不扫描、不跑规则；手动加入或移出只影响该应用。", 
                    fontSize = 12.5.sp,
                    lineHeight = 19.sp,
                    color = c.textSecondary
                )
                Spacer(Modifier.height(10.dp))
                if (rows.isEmpty()) {
                    Text(
                        "还没有应用加入白名单。\n在任意应用的详情页打开「加入白名单」即可。",
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = c.textSecondary
                    )
                } else {
                    LazyColumn(Modifier.height(340.dp)) {
                        items(rows.size) { i ->
                            val r = rows[i]
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        r.name.ifEmpty { r.pkg },
                                        fontSize = 13.5.sp,
                                        color = c.textPrimary,
                                        maxLines = 1
                                    )
                                    if (r.name.isNotEmpty()) {
                                        Text(r.pkg, fontSize = 10.sp, color = c.textTertiary, maxLines = 1)
                                    }
                                }
                                OutlinePill("移出", small = true, onClick = {
                                    settings.setWhitelisted(r.pkg, false)
                                    onChanged()
                                })
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = onDismiss) { Text("完成", color = c.accentText) } }
    )
}

@Composable
private fun RuleLibraryDialog(
    counts: Map<String, Int>,
    settings: Settings,
    nameOf: Map<String, String>,
    onDismiss: () -> Unit,
    onChanged: () -> Unit
) {
    val c = ls
    var query by remember { mutableStateOf("") }
    /*
     * 列表按「规则条数」从多到少 —— 用户点开这个入口, 通常是想关掉某个规则特别多的应用。
     * 同时把应用名补上: 满屏 `com.xxx.yyy` 根本认不出是哪个 App。
     */
    val rows = remember(nameOf, counts) {
        counts.entries.sortedByDescending { it.value }
            .map { PkgRow(it.key, nameOf[it.key] ?: "", it.value) }
    }
    LsAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("规则覆盖应用", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.textPrimary) },
        text = {
            Column {
                Text(
                    "查看已有规则覆盖的应用，控制应用总开关（也影响自定义规则），不会自动学习或生成规则。具体类别和规则请到「应用」详情调整。",
                    fontSize = 12.5.sp,
                    lineHeight = 19.sp,
                    color = c.textSecondary
                )
                Spacer(Modifier.height(8.dp))
                PkgSearchList(
                    rows = rows,
                    query = query,
                    onQueryChange = { query = it },
                    placeholder = "搜索应用名或包名",
                    listHeight = 360.dp,
                    trailing = { e ->
                        /*
                         * 白名单里的应用这里不给开关。
                         *
                         * 这个开关管的是「要不要被规则库管」, 而白名单在引擎里更靠前 ——
                         * 会话都不会开, 规则库有没有规则都一样。给个能拨却永远没效果的开关,
                         * 用户只会以为软件坏了, 所以直接标出来。
                         */
                        if (settings.isWhitelisted(e.pkg)) {
                            Text("已白名单", fontSize = 11.sp, color = c.textTertiary)
                        } else {
                            LSSwitch(checked = settings.isAppEnabled(e.pkg)) {
                                settings.setAppEnabled(e.pkg, it)
                                onChanged()
                            }
                        }
                    }
                )
            }
        },
        confirmButton = { TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = onDismiss) { Text("完成", color = c.accentText) } }
    )
}

@Composable
internal fun AddRulePage(pkg: String, appName: String, settings: Settings, store: Store,
    repo: RuleRepository, isCurrent: Boolean, onBack: () -> Unit) {
    val c = ls
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val original = remember(pkg) { GkdRuleDocument.newManualRule(pkg, appName, System.currentTimeMillis()) }
    var edit by remember(original) { mutableStateOf(GkdRuleDocument.customEdit(original).copy(targets = "")) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scroll = androidx.compose.foundation.lazy.rememberLazyListState()
    androidx.activity.compose.BackHandler(enabled = isCurrent) { if (!saving) onBack() }
    SubpageHeader("创建规则", onBack, scroll, backEnabled = !saving) { top ->
        Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll,
                contentPadding = PaddingValues(start = LsSpace.page, end = LsSpace.page,
                    top = top + LsSpace.card, bottom = LsSpace.card),
                verticalArrangement = Arrangement.spacedBy(LsSpace.card)) {
                item { LSCard {
                    SettingRow(title = appName, subtitle = pkg, leading = { AppIcon(pkg) })
                    SubpageIntro("保存后归入所选分类，开启本条规则、类别和应用总开关，不开启同类其他已关闭规则。")
                } }
                item { LSCard {
                    CustomRuleFields(original, edit, !saving, manualInput = true) { edit = it }
                } }
                error?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) } }
            }
            LSCard(Modifier.padding(horizontal = LsSpace.page, vertical = LsSpace.listGap), padding = LsSpace.listGap) {
                Row(horizontalArrangement = Arrangement.spacedBy(LsSpace.listGap)) {
                    Button(enabled = !saving, onClick = onBack, modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        shape = RoundedCornerShape(50), colors = ButtonDefaults.buttonColors(
                            containerColor = c.choicePillBg, contentColor = c.choicePillText)) { Text("取消") }
                    Button(enabled = isCurrent && !saving && edit.targets.isNotBlank(), onClick = {
                        saving = true
                        error = null
                        val fields = edit
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    val document = GkdRuleDocument.changeCustom(GkdRuleDocument.fromModels(listOf(original)), original, fields)
                                    val rule = GkdRuleDocument.load(document).models.single()
                                    store.upsertUserRule(rule, confirmed = true)
                                    repo.reloadLocal()
                                    check(repo.localRulesError == null) { "规则已写入，但重新加载失败，请到自定义名单检查" }
                                    AppState.userRules.value = repo.localUser()
                                    AppState.learnedRules.value = repo.localLearned()
                                    com.sheepskip.app.priv.AutomationRuntime.reloadCurrentRules()
                                }
                                android.widget.Toast.makeText(context,
                                    if (settings.isWhitelisted(pkg)) "已保存；该应用在白名单中，暂不执行"
                                    else Store.CONFIRMED_RULE_MESSAGE, android.widget.Toast.LENGTH_LONG).show()
                                onBack()
                            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                            catch (e: Exception) { error = e.message ?: "保存失败，请检查规则" }
                            finally { saving = false }
                        }
                    }, modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.buttonColors(containerColor = c.actionPillBg, contentColor = c.accentText)) {
                        Text(if (saving) "正在保存…" else "确认保存")
                    }
                }
            }
        }
    }
}

internal fun ruleActionLabel(kind: ActionKind): String = when (kind) {
    ActionKind.CLICK -> "点击"
    ActionKind.CLICK_NODE -> "节点点击"
    ActionKind.CLICK_CENTER -> "中心点击"
    ActionKind.LONG_CLICK -> "长按"
    ActionKind.LONG_CLICK_NODE -> "节点长按"
    ActionKind.LONG_CLICK_CENTER -> "中心长按"
    ActionKind.BACK -> "返回"
    ActionKind.SWIPE_LEFT, ActionKind.SWIPE_ARG -> "滑动"
    else -> "未支持"
}

@Composable
internal fun RuleActionChoices(kind: ActionKind, direction: String, onKind: (ActionKind) -> Unit, onDirection: (String) -> Unit,
    region: Boolean = false) {
    val actions = if (region) listOf(ActionKind.CLICK_CENTER, ActionKind.BACK)
        else listOf(ActionKind.CLICK, ActionKind.CLICK_NODE, ActionKind.CLICK_CENTER, ActionKind.LONG_CLICK,
        ActionKind.LONG_CLICK_NODE, ActionKind.LONG_CLICK_CENTER, ActionKind.BACK, ActionKind.SWIPE_ARG)
    actions.chunked(3).forEach { row ->
        Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            row.forEach { action -> ChoiceChip(ruleActionLabel(action), kind == action, { onKind(action) }, Modifier.weight(1f)) }
        }
    }
    if (kind == ActionKind.SWIPE_ARG || kind == ActionKind.SWIPE_LEFT) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("up" to "上滑", "down" to "下滑", "left" to "左滑", "right" to "右滑").forEach { (key, label) ->
                ChoiceChip(label, direction == key, { onDirection(key) }, Modifier.weight(1f))
            }
        }
    }
}

@Composable
internal fun LearnedTapFields(tap: LearnedTap, enabled: Boolean, fallbackOnly: Boolean = false, onChange: (LearnedTap) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(LsSpace.listGap)) {
        Text(if (fallbackOnly) "节点不可用时的触摸方式" else "触摸方式", color = ls.textSecondary, fontSize = 12.sp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TapRoute.entries.forEach { route -> ChoiceChip(route.label, tap.route == route, {
                if (enabled) onChange(tap.copy(route = route))
            }, Modifier.weight(1f)) }
        }
        OutlinedTextField(tap.millis.takeIf { it > 0 }?.toString().orEmpty(), { value ->
            if (value.length <= 3 && value.all(Char::isDigit)) onChange(tap.copy(millis = value.toLongOrNull() ?: 0))
        }, label = { Text("点击时长（毫秒，默认 120）") }, enabled = enabled, isError = tap.millis !in 1..499,
            modifier = Modifier.fillMaxWidth(), singleLine = true)
        Text(when (tap.route) {
            TapRoute.PRIVILEGED -> if (com.sheepskip.app.priv.PrivilegedTouch.available) "特权输入已就绪，失败不补点。" else "特权输入未就绪，通道不可用时不执行。"
            TapRoute.GESTURE -> "只发无障碍手势，需服务支持手势；自动化模式下不执行。"
            TapRoute.AUTO -> "优先使用已就绪的特权输入，否则使用无障碍手势。"
        }, color = ls.textSecondary, fontSize = 12.sp)
    }
}

@Composable
private fun LearnEvidenceFields(cand: LearnCandidate, enabled: Boolean, onChange: (LearnCandidate) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(LsSpace.groupAfter)) {
        if (cand.region != null) {
            Text("限定页面：${cand.activity}\n次数和重置方式可在确认表单中修改；更换目标请重新选点。", color = ls.textSecondary, fontSize = 12.sp)
        } else LearnTargetFields(cand, enabled, onChange)
        Text("原始 ID：${cand.viewId ?: "无"}\n父控件：${cand.parentViewId ?: "无"}\n位置：${cand.bounds.joinToString()} · 同级索引 ${cand.index}", color = ls.textSecondary, fontSize = 12.sp)
        OutlinedTextField(if (cand.matchSeconds < 0) "" else cand.matchSeconds.toString(), { onChange(cand.copy(matchSeconds = it.toLongOrNull() ?: -1)) },
            label = { Text("仅启动后（秒，留空按分类）") }, enabled = enabled, modifier = Modifier.fillMaxWidth())
        if (cand.region == null) OutlinedTextField(cand.maximum.toString(), { onChange(cand.copy(maximum = it.toIntOrNull() ?: 0)) }, label = { Text("最多次数（0 不限）") }, enabled = enabled, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(cand.delayMs.toString(), { onChange(cand.copy(delayMs = it.toLongOrNull() ?: 0)) }, label = { Text("动作延迟（毫秒）") }, enabled = enabled, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun LearnTargetFields(cand: LearnCandidate, enabled: Boolean, onChange: (LearnCandidate) -> Unit) {
        OutlinedTextField(cand.text.orEmpty(), { onChange(cand.copy(text = it.ifBlank { null })) }, label = { Text("文案 text") }, enabled = enabled, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(cand.vid ?: cand.viewId.orEmpty(), { value -> onChange(cand.copy(viewId = value.ifBlank { null }, vid = value.substringAfterLast('/').ifBlank { null })) },
            label = { Text("控件 ID / vid") }, enabled = enabled, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(cand.desc.orEmpty(), { onChange(cand.copy(desc = it.ifBlank { null })) }, label = { Text("描述 contentDescription") }, enabled = enabled, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(cand.className.orEmpty(), { onChange(cand.copy(className = it.ifBlank { null })) }, label = { Text("控件类名 name") }, enabled = enabled, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(cand.activity.orEmpty(), { onChange(cand.copy(activity = it.ifBlank { null })) }, label = { Text("限定页面 ActivityId") }, enabled = enabled, modifier = Modifier.fillMaxWidth())
}

@Composable
internal fun SourcesPage(settings: Settings, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = ls
    val scroll = androidx.compose.foundation.lazy.rememberLazyListState()
    val updating by ForegroundUpdateChecks.updating.collectAsState()
    val probing by ForegroundUpdateChecks.subscriptionChecking.collectAsState()
    val idle = updating == null && !probing
    var refresh by remember { mutableIntStateOf(0) }
    val auxSources = remember(settings.revision.intValue, refresh, updating) {
        settings.auxSources().filter { AuxSourceModels.canSync(it.config) }
    }
    var showSourceEdit by rememberSaveable { mutableStateOf(false) }
    var checkResult by remember { mutableStateOf<String?>(null) }
    fun validUrl(url: String) = runCatching {
        val uri = java.net.URI(url)
        uri.scheme in setOf("https", "http") && !uri.host.isNullOrBlank()
    }.getOrDefault(false)
    fun sync(key: String, remove: Boolean = false) {
        scope.launch {
            val result = ForegroundUpdateChecks.updateSource(context, key, remove)
            refresh++
            android.widget.Toast.makeText(context, result.message, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    var showAddSource by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<AuxSource?>(null) }

    fun statusText(source: AuxSource): String {
        val version = if (source.state.version > 0) " v${source.state.version}" else ""
        return when (source.state.status) {
            "up_to_date" -> "已是最新$version"
            "updated" -> "已更新$version"
            "mirrored" -> "已通过镜像更新$version"
            "failed" -> source.state.message.lineSequence().firstOrNull()?.takeIf { it.isNotBlank() } ?: "更新失败"
            "identity_mismatch" -> "订阅 id 不符，已拒绝"
            else -> "暂无同步记录"
        }
    }

    fun sourceDetails(config: AuxSourceConfig) = buildList {
        add(if (config.builtin) "内置" else "自定义")
        add(if (config.enabled) "已启用" else "已停用")
        if (config.builtin && config.expectedVersion > 0) add("随包基线 v${config.expectedVersion}")
    }.joinToString(" · ")

    var editingSource by remember { mutableStateOf<AuxSourceConfig?>(null) }
    val editing = editingSource
    if (showAddSource || editing != null) {
        var urlInput by remember(editing) { mutableStateOf(editing?.primaryUrl.orEmpty()) }
        var nameInput by remember(editing) { mutableStateOf(editing?.name.orEmpty()) }
        var inputError by remember { mutableStateOf<String?>(null) }
        LsAlertDialog(
            onDismissRequest = { showAddSource = false; editingSource = null },
            title = { Text(if (editing == null) "添加订阅源" else "修改订阅源", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.textHeading) },
            text = {
                Column {
                    Text("订阅源 URL", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = c.textSecondary)
                    Spacer(Modifier.height(4.dp))
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it; inputError = null },
                        placeholder = { Text("https://…", fontSize = 12.sp) },
                        singleLine = true,
                        isError = inputError != null,
                        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(12.dp))
                    Text("名称（可选）", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = c.textSecondary)
                    Spacer(Modifier.height(4.dp))
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { nameInput = it },
                        singleLine = true,
                        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        inputError ?: "只保存来源配置，不联网；保存后点该来源右侧的同步图标。",
                        fontSize = 11.sp,
                        color = if (inputError != null) MaterialTheme.colorScheme.error else c.textTertiary
                    )
                }
            },
            onConfirm = {
                val url = urlInput.trim()
                if (!validUrl(url)) {
                    inputError = "请输入有效的 http(s) 地址"
                } else if (editing != null) {
                    if (!ForegroundUpdateChecks.editAuxAddress(settings, editing.key, nameInput.trim(), url)) {
                        inputError = "正在同步、地址已被使用，或来源已不可编辑"
                    } else {
                        refresh++
                        editingSource = null
                    }
                } else {
                    settings.addAuxSource(AuxSourceConfig(
                        key = "",
                        name = nameInput.trim().ifBlank { url.substringAfterLast('/').substringBefore('?') },
                        primaryUrl = url,
                        mirrorUrls = emptyList(),
                        expectedId = 0L,
                        expectedVersion = 0,
                        cacheFile = "",
                        license = "",
                        attribution = "",
                        builtin = false,
                        enabled = true
                    ))
                    showAddSource = false
                }
            },
            confirmButton = { Text("保存", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.accentText) },
            dismissButton = { Text("取消", fontSize = 13.sp, fontWeight = FontWeight.Medium) }
        )
    }

    val deleting = pendingDelete
    if (deleting != null) {
        LsAlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除订阅源", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.textHeading) },
            text = {
                Text("删除「${deleting.config.name}」后将停止同步。已合并的规则和开关设置会保留，重启后仍然有效。",
                    fontSize = 13.sp, lineHeight = 20.sp, color = c.textSecondary)
            },
            onConfirm = {
                sync(deleting.config.key, remove = true)
                pendingDelete = null
            },
            confirmButton = { Text("删除", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.accentText) },
            dismissButton = { Text("取消", fontSize = 13.sp, fontWeight = FontWeight.Medium) }
        )
    }
    if (showSourceEdit) {
        var urlError by remember { mutableStateOf<String?>(null) }
        var primaryInput by rememberSaveable { mutableStateOf(settings.subUrl) }
        var backupInput by rememberSaveable { mutableStateOf(settings.subUrlBackup) }
        LsAlertDialog(
            onDismissRequest = { showSourceEdit = false },
            title = { Text("订阅源", fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text(
                        "主链接",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.textSecondary
                    )
                    Spacer(Modifier.height(4.dp))
                    OutlinedTextField(
                        value = primaryInput,
                        onValueChange = { primaryInput = it },
                        singleLine = false,
                        maxLines = 3,
                        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "备用链接（主链接访问失败时自动尝试）",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.textSecondary
                    )
                    Spacer(Modifier.height(4.dp))
                    OutlinedTextField(
                        value = backupInput,
                        onValueChange = { backupInput = it },
                        singleLine = false,
                        maxLines = 3,
                        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        urlError ?: "备用链接可留空。保存后回到规则页检查更新。",
                        fontSize = 11.sp,
                        color = c.textTertiary
                    )
                }
            },
            /*
             * 【2026-11-24 修「点文字没反应、点周围才行」】
             *
             * 原来这两个槽里放的是 TextButton —— 它自带 clickable，
             * 而外层的 48dp 胶囊 Box 也有一层 clickable：
             *   · 点到文字 → 被内层 TextButton 吃掉（它的点击区只有文字那么大）
             *   · 点到胶囊边缘 → 落到外层 Box，但外层没拿到动作，
             *     取消位只会关弹窗、确认位什么都不做
             * 用户看到的就是「恢复默认点文字没反应，点文字外围却可以」。
             *
             * 按 LsAlertDialog 的设计（onDismissClick / onConfirm）改成纯文本，
             * 整个胶囊绑同一个动作。
             */
            onDismissClick = {
                primaryInput = Settings.DEFAULT_SUB_URL
                backupInput = Settings.DEFAULT_SUB_URL_BACKUP
                urlError = null
            },
            onConfirm = {
                val pUrl = primaryInput.trim()
                val bUrl = backupInput.trim()
                if (!validUrl(pUrl) || (bUrl.isNotEmpty() && !validUrl(bUrl))) {
                    urlError = "请检查主链接和备用链接的 http(s) 地址"
                    return@LsAlertDialog
                }
                settings.subUrl = pUrl
                settings.subUrlBackup = bUrl
                checkResult = "订阅源已保存，返回规则页检查更新"
                showSourceEdit = false
            },
            dismissButton = {
                Text(
                    "恢复默认",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
            },
            confirmButton = {
                Text(
                    "保存",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = c.accentText
                )
            }
        )
    }
    SubpageHeader("修改订阅源", onBack, scroll) { top ->
        LazyColumn(Modifier.fillMaxSize().navigationBarsPadding().imePadding(), state = scroll,
            verticalArrangement = Arrangement.spacedBy(LsSpace.card),
            contentPadding = PaddingValues(start = LsSpace.page, end = LsSpace.page, top = top + LsSpace.card, bottom = LsSpace.card)) {
            item {
                LSCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("主订阅源", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = c.textPrimary, modifier = Modifier.weight(1f))
                        GreenPill("修改", small = true, onClick = { if (idle) showSourceEdit = true })
                    }
                    Text(settings.subUrl, fontSize = 12.sp, color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(6.dp))
                    Text(checkResult ?: "返回规则页点「检查更新」只同步主源。备用链接仅在主链接失败时使用。",
                        fontSize = 12.sp, lineHeight = 18.sp, color = c.textSecondary)
                }
            }
            item {
                LSCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("辅助订阅源", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = c.textPrimary)
                        Spacer(Modifier.weight(1f))
                        GreenPill("添加", small = true, onClick = { if (idle) showAddSource = true })
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("随包内置 7 个订阅源的规则，其中 4 个可按需增量更新。mrlc、AIsouler 和 Adpro 不提供一键更新。",
                        fontSize = 12.sp, lineHeight = 18.sp, color = c.textSecondary)
                    Spacer(Modifier.height(8.dp))
                    Text("删除订阅源只会移除更新入口，不会撤下已合并的规则。随包内置规则照常保留。",
                        fontSize = 12.sp, lineHeight = 18.sp, color = c.textSecondary)
                    Spacer(Modifier.height(8.dp))
                    if (auxSources.isEmpty()) {
                        Text("暂无可更新的订阅源", fontSize = 12.sp, color = c.textSecondary)
                    }
                    if (auxSources.isNotEmpty()) {
                        Column(Modifier.fillMaxWidth()) {
                            auxSources.forEachIndexed { index, source ->
                                if (index > 0) LSHorizontalDivider()
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        val config = source.config
                                        Text(config.name.ifBlank { "自定义订阅源" }, fontSize = 13.5.sp,
                                            fontWeight = FontWeight.Medium, color = c.textPrimary,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(sourceDetails(config), fontSize = 12.sp, lineHeight = 17.sp, color = c.textSecondary)
                                        val credit = listOf(config.attribution, config.license.ifBlank {
                                            if (config.builtin) "许可待核实" else ""
                                        }).filter { it.isNotBlank() }.joinToString(" · ")
                                        if (credit.isNotEmpty()) Text(credit, fontSize = 11.sp, lineHeight = 16.sp, color = c.textSecondary)
                                        val syncing = updating == config.key
                                        val status = when {
                                            syncing -> "同步中…"
                                            source.state.status == "unknown" -> statusText(source)
                                            else -> "上次同步 · ${statusText(source)}"
                                        }
                                        Text(status, fontSize = 11.sp, lineHeight = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                            color = if (!syncing && (source.state.status == "failed" || source.state.status == "identity_mismatch"))
                                                MaterialTheme.colorScheme.error else c.accentText)
                                        Spacer(Modifier.height(2.dp))
                                        Text(source.config.primaryUrl, fontSize = 11.sp, color = c.textTertiary,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    Spacer(Modifier.width(6.dp))
                                    IconButton(enabled = idle && source.config.enabled, onClick = { sync(source.config.key) }) {
                                        Icon(Icons.Filled.Sync, contentDescription = "同步「${source.config.name}」",
                                            tint = if (idle) c.accentText else c.textTertiary, modifier = Modifier.size(18.dp))
                                    }
                                    IconButton(enabled = idle, onClick = { editingSource = source.config }) {
                                        Icon(Icons.Filled.Edit, contentDescription = "修改「${source.config.name}」地址",
                                            tint = c.textSecondary, modifier = Modifier.size(18.dp))
                                    }
                                    IconButton(enabled = idle, onClick = { pendingDelete = source }) {
                                        Icon(Icons.Filled.Delete, contentDescription = "删除「${source.config.name}」",
                                            tint = c.textSecondary, modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
