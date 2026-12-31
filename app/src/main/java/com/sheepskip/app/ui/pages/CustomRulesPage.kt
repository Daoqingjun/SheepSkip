package com.sheepskip.app.ui.pages

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.selection.selectableGroup
import com.sheepskip.app.subpageTransition
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.data.AppState
import com.sheepskip.app.data.Settings
import com.sheepskip.app.data.Store
import com.sheepskip.app.engine.ActionKind
import com.sheepskip.app.engine.GkdRuleDocument
import com.sheepskip.app.engine.Rule
import com.sheepskip.app.engine.RuleRepository
import com.sheepskip.app.engine.RuleSource
import com.sheepskip.app.engine.SkipType
import com.sheepskip.app.priv.AutomationRuntime
import com.sheepskip.app.ui.*
import com.sheepskip.app.ui.theme.LsSpace
import com.sheepskip.app.ui.theme.ls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// anyMatches 展开的多个模型只占一条原生规则，不能按应用显示名合并。
internal fun customByPackage(user: List<Rule>, learned: List<Rule>) =
    (user + learned).distinctBy { it.pkg to it.id }.sortedByDescending { it.creationTime }.groupBy { it.pkg }

@Composable
internal fun RuleEditButton(description: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(Icons.Filled.Edit, description, tint = ls.accentText, modifier = Modifier.size(18.dp))
    }
}

// 只转换旧版自动生成的备注，不改用户填写的内容或磁盘上的规则。
internal fun customRuleTitle(note: String): String {
    val type = SkipType.entries.firstOrNull { note == "演示学习 · ${it.label} · 用户确认" ||
        note == "${it.label} · 已确认" }
    return if (type == null) note else "${type.label}·自建"
}

@Composable
internal fun CustomRulesPage(settings: Settings, repo: RuleRepository, store: Store, isCurrent: Boolean, onBack: () -> Unit) {
    val c = ls
    val local by repo.localDocuments.collectAsState()
    val models = local?.models.orEmpty()
    val groups = remember(local) { customByPackage(models.filter { it.source == RuleSource.USER },
        models.filter { it.source == RuleSource.LEARNED }) }
    val packages = remember(local) { groups.keys.toList() }
    val dateFormat = remember { java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val pkg = selected
    fun label(id: String) = if (id.isEmpty()) "全局规则" else
        groups[id]?.firstOrNull { it.appName.isNotBlank() }?.appName ?: id
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<Rule?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var chainDocument by remember { mutableStateOf<kotlinx.serialization.json.JsonObject?>(null) }
    if(chainDocument!=null) {
        RecordingChainPage(null, chainDocument, settings, store, repo, isCurrent,
            onBack={chainDocument=null},onSaved={chainDocument=null})
        return
    }
    var notice by remember { mutableStateOf<String?>(null) }
    var switchRevision by remember { mutableIntStateOf(0) }
    fun submit(operation: () -> Unit) {
        if (saving) return
        saving = true
        notice = null
        error = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { operation() }
                pending = null
            } catch (e: CancellationException) { throw e }
            catch (e: GkdRuleDocument.CustomRuleConflict) {
                pending = null
                withContext(Dispatchers.IO) { repo.reloadLocal() }
                notice = repo.localRulesError ?: e.message
            } catch (e: Exception) {
                val reason = e.message ?: "操作失败，请检查规则"
                if (pending == null) notice = reason else error = reason
            } finally { switchRevision++; saving = false }
        }
    }
    fun openChain(rule: Rule): Boolean {
        val steps = GkdRuleDocument.visualChainSteps(rule, models)
        if(steps.isEmpty()) return false
        chainDocument=GkdRuleDocument.fromModels(steps)
        return true
    }
    fun back() { if (!saving) { if (pkg == null) onBack() else selected = null } }
    BackHandler(enabled = isCurrent) { back() }
    AnimatedContent(targetState = selected, modifier = Modifier.fillMaxSize(),
        transitionSpec = { subpageTransition(targetState != null) }, label = "customRules") { page ->
        val scroll = if (page == null) list else rememberLazyListState()
        SubpageHeader(page?.let(::label) ?: "自定义名单", ::back, scroll, backEnabled = !saving && page == selected) { top ->
        LazyColumn(Modifier.fillMaxSize().navigationBarsPadding().imePadding(), state = scroll,
            verticalArrangement = Arrangement.spacedBy(LsSpace.rulesGap),
            contentPadding = PaddingValues(start = LsSpace.page, end = LsSpace.page, top = top + LsSpace.rulesGap, bottom = LsSpace.card)) {
            notice?.let { message -> item { Text(message, color = c.textSecondary, fontSize = 13.sp) } }
            if (page == null) {
                if (local == null) item { LSCard { Text(repo.localRulesError ?: "正在读取本机规则…", color = c.textSecondary) } }
                else if (packages.isEmpty()) item { LSCard { Text("暂无自定义规则。可通过快照学习创建。", color = c.textSecondary) } }
                items(packages, key = { "app:$it" }) { id ->
                    LSCard {
                        SettingRow(title = label(id), subtitle = id.takeIf { it.isNotEmpty() && it != label(id) },
                            leading = { if (id.isNotEmpty()) AppIcon(id) },
                            trailing = { Text("${groups.getValue(id).size} 条  ›", color = c.accentText, fontSize = 14.sp) },
                            onClick = { selected = id })
                    }
                }
            } else {
                val rows = groups[page].orEmpty()
                if (rows.isEmpty()) item { LSCard { Text("该应用已没有自定义规则", color = c.textSecondary) } }
                items(rows, key = { "rule:${it.id}" }) { rule ->
                    LSCard {
                        val revision = settings.revision.intValue
                        val single = rule.pkg.isNotBlank() && !rule.groupName.startsWith("多步录制-")
                        val checked = remember(revision, rule.pkg, rule.id) { !settings.isRuleDisabled(rule.pkg, rule.switchId) }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(customRuleTitle(rule.note.ifBlank { rule.groupName.ifBlank { "自定义规则" } }),
                                    color = c.textHeading, fontSize = 15.sp)
                                Spacer(Modifier.height(4.dp))
                                Text(rule.creationTime?.let { "创建于 ${dateFormat.format(java.util.Date(it))}" } ?: "创建时间未知",
                                    color = c.textTertiary, fontSize = 12.sp)
                                if (rule.activityIds.isNullOrEmpty() && (rule.nativeMatchTimeMs ?: rule.matchTimeMs) <= 0)
                                    Text("未限定页面/匹配窗口 · 可能在应用内重复查询", color = c.textSecondary, fontSize = 11.sp)
                                if (rule.groupName.startsWith("多步录制-")) Text("多步组 · 第 ${(rule.nativeRuleIndex ?: 0)+1} 步",color=c.accentText,fontSize=11.sp)
                            }
                            if (single) key(switchRevision) {
                                LSSwitch(checked = checked, interactive = !saving, onCheckedChange = { on ->
                                    submit {
                                        store.setCustomRuleEnabled(rule, on)
                                        AutomationRuntime.reloadCurrentRules()
                                    }
                                })
                            }
                            RuleEditButton("编辑规则") { if (!saving && !openChain(rule)) { deleting = false; error = null; pending = rule } }
                            Icon(Icons.Outlined.Delete, "删除规则", Modifier.size(44.dp).clickable(enabled = !saving) {
                                if(!openChain(rule)) { deleting = true; error = null; pending = rule }
                            }.padding(11.dp), tint = c.textTertiary)
                        }
                        if (single && checked && !settings.isRuleGroupEnabled(rule.pkg,rule)) {
                            Text(when {
                                settings.isWhitelisted(rule.pkg) -> "白名单中，规则暂不执行"
                                !settings.isAppEnabled(rule.pkg) -> "应用已关闭，规则暂不执行"
                                else -> "类别或分组已关闭，规则暂不执行"
                            }, color = c.textSecondary, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
        }
    }
    val original = pending ?: return
    val initial = remember(original.id, original.nativeRuleJson, original.nativeGroupJson) { original.nativeRuleJson?.let {
        val fields = GkdRuleDocument.customEdit(original)
        fields.copy(note = customRuleTitle(fields.note))
    } }
    var edit by remember(initial) { mutableStateOf(initial) }
    fun close() { if (!saving) pending = null }
    LsAlertDialog(onDismissRequest = ::close, onDismissClick = ::close,
        title = { Text(if (deleting) "删除规则" else "编辑规则", color = c.textHeading) },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (deleting) Text("确定删除「${customRuleTitle(original.note.ifBlank { original.groupName })}」？该规则的所有备选目标将一并删除。", color = c.textSecondary)
                else if (initial == null) Text("本机规则尚未载入完整，请返回后重新打开。", color = c.textSecondary)
                else CustomRuleFields(original, checkNotNull(edit), !saving) { edit = it }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
            }
        }, dismissButton = { Text("取消") },
        confirmButton = { Text(if (saving) "处理中…" else if (deleting) "删除" else "保存") },
        onConfirm = {
            if (saving || initial == null) return@LsAlertDialog
            val requested = if (deleting) null else edit ?: return@LsAlertDialog
            submit {
                requested?.requireScopeAcknowledged()
                store.changeCustomRule(original, requested)
                repo.reloadLocal()
                repo.localRulesError?.let { error("已写入，但重新加载失败：$it") }
                AppState.learnedRules.value = repo.localLearned()
                AppState.userRules.value = repo.localUser()
                AutomationRuntime.reloadCurrentRules()
            }
        })
}

/** One visual editor for an explicit draft chain and the same persisted native group. */
@Composable
internal fun RecordingChainPage(candidates: List<com.sheepskip.app.data.LearnCandidate>?,
    document: kotlinx.serialization.json.JsonObject?, settings: Settings, store: Store, repo: RuleRepository,
    isCurrent: Boolean, onBack: () -> Unit, onSaved: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val c = ls
    val scope = rememberCoroutineScope()
    val originals = remember(candidates, document) { runCatching {
        if (document != null) GkdRuleDocument.load(document).models.distinctBy { it.id }.sortedBy { it.nativeRuleIndex }
        else checkNotNull(candidates).map { GkdRuleDocument.load(GkdRuleDocument.fromModels(listOf(
            com.sheepskip.app.engine.LearnedRuleFactory.create(it)))).models.single() }
    } }
    val baseModels = originals.getOrDefault(emptyList())
    var retained by remember(baseModels) { mutableStateOf(baseModels.indices.toList()) }
    val models = retained.map { index ->
        val model = baseModels[index]
        if (document == null) model.copy(groupName = "多步录制-待确认") else model
    }
    var edits by remember(baseModels) { mutableStateOf(baseModels.map { model ->
        val edit = GkdRuleDocument.customEdit(model)
        if (document == null) edit.copy(skipType = SkipType.SEGMENT_AD.key,
            note = "信息流广告", resetMatch = "match", actionMaximum = "") else edit
    }) }
    var links by remember(baseModels) { mutableStateOf(baseModels.mapIndexed { index, rule ->
        if (document == null) (index - 1).takeIf { it >= 0 }?.let(::setOf).orEmpty() else rule.preKeys.toSet()
    }) }
    var name by remember { mutableStateOf("信息流广告") }
    var expanded by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var deletingStep by remember { mutableStateOf<Int?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val scroll = rememberLazyListState()
    fun back() { if (!saving) onBack() }
    BackHandler(enabled = isCurrent) { back() }
    SubpageHeader(if (document == null) "确认多步规则" else "编辑多步规则", ::back, scroll, backEnabled = !saving) { top ->
        Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
            LazyColumn(Modifier.weight(1f), state = scroll,
                contentPadding = PaddingValues(start=LsSpace.page,end=LsSpace.page,top=top+LsSpace.card,bottom=LsSpace.card),
                verticalArrangement = Arrangement.spacedBy(LsSpace.card)) {
                item { LSCard {
                    SubpageIntro("参考信息流广告：先识别广告入口，再点菜单中的不感兴趣。只有你确认的步骤才整组保存，不按录制顺序自动授权。")
                    Text("前置可多选：任一所选步骤是最近一次成功动作才放行，并且本步页面和目标仍须匹配；不是固定延时盲点。失败不推进。其他规则成功动作可能打断依赖，不增加后台轮询。",
                        color=c.textSecondary,fontSize=12.sp,lineHeight=18.sp)
                    if (document == null) OutlinedTextField(name,{name=it.take(80)},label={Text("规则组名称")},
                        enabled=!saving,modifier=Modifier.fillMaxWidth(),shape=androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
                    else Text(models.firstOrNull()?.groupName.orEmpty(),color=c.accentText,fontSize=14.sp)
                    Text("点击后节点副本可能不完整或已是新页面。第一步若只是通用关闭按钮，请补全广告特征后再保存；未录到的动作不能补造。新建信息流规则默认重新匹配、次数不限，并保留冷却，避免同页后续广告被一次配额挡住。",
                        color=c.textSecondary,fontSize=12.sp,lineHeight=18.sp)
                } }
                if (originals.isFailure) item { Text(originals.exceptionOrNull()?.message ?: "草稿无法读取",color=MaterialTheme.colorScheme.error) }
                items(models.size, key={models[it].id}) { index ->
                    val rule=models[index]
                    val fields=edits[index]
                    LSCard {
                        SettingRow(title="第 ${index+1} 步 · ${fields.note}",
                            subtitle=if (links[index].isEmpty()) "独立触发 · 仍需本步条件匹配"
                                else "接在第 ${links[index].sorted().joinToString(" / ") { (it+1).toString() }} 步任一成功后",
                            trailing={ Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(if(expanded==index) "收起" else "展开",color=c.accentText)
                                IconButton(onClick={deletingStep=index},enabled=!saving && models.size>1) {
                                    Icon(Icons.Outlined.Delete,"删除第 ${index+1} 步",tint=c.textSecondary)
                                }
                            } },
                            onClick={if(!saving) expanded=if(expanded==index) -1 else index})
                        val created = candidates?.getOrNull(retained[index])?.time ?: rule.creationTime ?: 0L
                        if (created > 0L) Text("创建于 " + java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
                            .format(java.util.Date(created)), color=c.textTertiary,fontSize=11.sp)
                        if(expanded==index) Text(fields.activityIds?.takeIf { it.isNotBlank() } ?: "页面不限",color=c.textTertiary,fontSize=11.sp,maxLines=2)
                        val actionLabel = when (fields.action) {
                            "clickNode" -> "节点点击"; "clickCenter" -> "坐标点击"; "back" -> "返回"
                            "longClick" -> "长按"; "longClickNode" -> "节点长按"; "longClickCenter" -> "坐标长按"
                            "swipe" -> "滑动"; else -> "点击"
                        }
                        Text("动作：$actionLabel · 最多次数：${fields.actionMaximum?.takeIf { it.isNotBlank() } ?: "继承 / 不限"}",
                            color=c.accentText,fontSize=12.sp)
                        Text(fields.targets,color=c.textSecondary,fontSize=12.sp,maxLines=3)
                        if(expanded==index) {
                            Spacer(Modifier.height(LsSpace.groupAfter))
                            Text("前置步骤",color=c.accentText,fontSize=12.sp)
                            ChoiceChip("独立触发",links[index].isEmpty(),{
                                links=links.toMutableList().also { it[index]=emptySet() }
                            },Modifier.fillMaxWidth(),enabled=!saving)
                            (0 until index).chunked(3).forEach { row ->
                                Row(horizontalArrangement=Arrangement.spacedBy(LsSpace.listGap)) {
                                    row.forEach { previous -> ChoiceChip("第 ${previous+1} 步",previous in links[index],{
                                        links=links.toMutableList().also { list -> list[index]=links[index].toMutableSet().apply {
                                            if(!add(previous)) remove(previous)
                                        } }
                                    },Modifier.weight(1f),enabled=!saving) }
                                }
                            }
                            Spacer(Modifier.height(LsSpace.groupAfter))
                            CustomRuleFields(rule,fields,!saving) { changed -> edits=edits.toMutableList().also { it[index]=changed } }
                        }
                    }
                }
                error?.let { message -> item { Text(message,color=MaterialTheme.colorScheme.error,fontSize=13.sp) } }
            }
            LSCard(Modifier.padding(horizontal=LsSpace.page,vertical=LsSpace.listGap),padding=LsSpace.listGap) {
                Row(horizontalArrangement=Arrangement.spacedBy(LsSpace.listGap)) {
                    if(document!=null) OutlinePill("删除整组",{if(!saving) deleting=true},Modifier.weight(1f))
                    Button(enabled=isCurrent && !saving && models.isNotEmpty(),onClick={
                        saving=true; error=null
                        val requested=edits; val dependencies=links; val title=name
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    check(!settings.captureEnabled && !settings.silentMode && models.none { settings.isWhitelisted(it.pkg) }) { "请先退出录制、静默或白名单" }
                                    requested.forEach { it.requireScopeAcknowledged() }
                                    if(document==null) {
                                        val selected = retained.map { checkNotNull(candidates)[it] }
                                        if (selected.size == 1) {
                                            val base = baseModels[retained.single()]
                                            val rule = GkdRuleDocument.load(GkdRuleDocument.changeCustom(
                                                GkdRuleDocument.fromModels(listOf(base)), base, requested.single())).models.single()
                                            store.requirePending(selected.single())
                                            store.upsertLearnedRule(rule)
                                            com.sheepskip.app.engine.LearningSnapshotStore(context.noBackupFilesDir)
                                                .saveRecording(selected.single(),rule)
                                            store.removePending(selected.single())
                                        } else store.saveRecordingChain(selected,requested,dependencies,title)
                                    } else store.changeRecordingChain(document,GkdRuleDocument.editVisualChain(document,requested,dependencies,retained))
                                    AutomationRuntime.reloadCurrentRules()
                                }
                                android.widget.Toast.makeText(context,if(document==null) Store.CONFIRMED_RULE_MESSAGE else "多步规则已保存，原有开关状态保持",android.widget.Toast.LENGTH_LONG).show()
                                onSaved()
                            } catch(cancelled:CancellationException) { throw cancelled }
                            catch(e:Exception) { error=e.message ?: "保存失败" }
                            finally { saving=false }
                        }
                    },modifier=Modifier.weight(1f).heightIn(min=48.dp),shape=androidx.compose.foundation.shape.RoundedCornerShape(50),
                        colors=ButtonDefaults.buttonColors(containerColor=c.actionPillBg,contentColor=c.accentText)) {
                        Text(if(saving) "正在保存…" else "确认保存整组")
                    }
                }
            }
        }
    }
    deletingStep?.let { index ->
        LsAlertDialog(onDismissRequest={if(!saving) deletingStep=null},title={Text("删除第 ${index+1} 步？")},
            text={Text(if(document==null) "删除这条误触草稿，其他步骤保留；依赖本步的步骤将接到本步的前置。无前置时将变为独立，请重新核对。"
                else "本次编辑移除此步，保存整组后生效；后续依赖会重新编号，请核对。")},
            dismissButton={Text("取消")},confirmButton={Text("删除本步")},onConfirm={
                if(!saving) { saving=true; scope.launch {
                    try {
                        if(document==null) withContext(Dispatchers.IO) { store.removePending(checkNotNull(candidates)[retained[index]]) }
                        links=GkdRuleDocument.withoutChainStep(links,index)
                        retained=retained.filterIndexed { i,_ -> i!=index }
                        edits=edits.filterIndexed { i,_ -> i!=index }
                        expanded=-1
                        deletingStep=null
                    } catch(cancelled:CancellationException){throw cancelled}
                    catch(e:Exception){error=e.message ?: "删除失败"}
                    finally{saving=false}
                } }
            })
    }
    if(deleting && document!=null) LsAlertDialog(onDismissRequest={if(!saving) deleting=false},title={Text("删除多步规则？")},
        text={Text("将删除本组 ${models.size} 个步骤，避免只删除前一步后留下失效依赖。")},dismissButton={Text("取消")},confirmButton={Text("删除整组")},onConfirm={
            if(!saving) { saving=true; scope.launch {
                try { withContext(Dispatchers.IO) {store.changeRecordingChain(document,null);AutomationRuntime.reloadCurrentRules()};onSaved() }
                catch(cancelled:CancellationException){throw cancelled}
                catch(e:Exception){error=e.message ?: "删除失败"}
                finally{saving=false;deleting=false}
            } }
        })
}

@Composable
private fun ManualTargetFields(targets: String, enabled: Boolean, onChange: (String) -> Unit) {
    val c = ls
    var advanced by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    var vid by remember { mutableStateOf("") }
    var desc by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    val generated = GkdRuleDocument.manualSelector(text, vid, desc, name)
    val simpleCurrent = targets == generated
    Row(horizontalArrangement = Arrangement.spacedBy(LsSpace.listGap)) {
        ChoiceChip("按文案", !advanced && simpleCurrent, { advanced = false; onChange(generated) },
            Modifier.weight(1f), enabled = enabled)
        ChoiceChip("选择器", advanced || !simpleCurrent, { advanced = true }, Modifier.weight(1f), enabled = enabled)
    }
    val colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = c.accent,
        unfocusedBorderColor = c.accent.copy(alpha = .35f), cursorColor = c.accent)
    if (advanced || !simpleCurrent) {
        OutlinedTextField(targets, onChange, label = { Text("匹配目标（GKD 选择器）") },
            modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 5,
            shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), colors = colors, enabled = enabled)
    } else {
        fun update(t: String = text, v: String = vid, d: String = desc, n: String = name) {
            text = t; vid = v; desc = d; name = n
            onChange(GkdRuleDocument.manualSelector(t, v, d, n))
        }
        OutlinedTextField(text, { update(t = it) }, label = { Text("文案包含") },
            modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = enabled, colors = colors,
            shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
        OutlinedTextField(vid, { update(v = it) }, label = { Text("控件 ID（可选，更稳）") },
            modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = enabled, colors = colors,
            shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
        OutlinedTextField(desc, { update(d = it) }, label = { Text("描述 contentDescription（可选）") },
            modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = enabled, colors = colors,
            shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
        OutlinedTextField(name, { update(n = it) }, label = { Text("控件类名 name（可选）") },
            modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = enabled, colors = colors,
            shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
    }
}

/** 手动创建、快照确认和已保存规则编辑共用字段。 */
@Composable
internal fun CustomRuleFields(original: Rule, edit: GkdRuleDocument.CustomEdit, enabled: Boolean,
    manualInput: Boolean = false, onChange: (GkdRuleDocument.CustomEdit) -> Unit) {
    val c = ls
    val saving = !enabled
    val targets = edit.targets
    val note = edit.note
    val delay = edit.delay
    val skipType = edit.skipType ?: original.skipType
    val excludeMatches = edit.excludeMatches.orEmpty()
    val excludeAllMatches = edit.excludeAllMatches.orEmpty()
    val activityIds = edit.activityIds.orEmpty()
    val matchTime = edit.matchTime.orEmpty()
    val matchDelay = edit.matchDelay.orEmpty()
    val actionMaximum = edit.actionMaximum.orEmpty()
    val actionCd = edit.actionCd.orEmpty()
    val actionName = edit.action.orEmpty()
    val tap = edit.learnedTap ?: com.sheepskip.app.engine.LearnedTap()
    val swipeDirection = edit.swipeDirection ?: "left"
    val swipeDuration = edit.swipeDuration ?: "300"
    val resetMatch = edit.resetMatch ?: "activity"
    Column(verticalArrangement = Arrangement.spacedBy(LsSpace.rulesGap)) {
                    val fieldColors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = c.accent,
                        unfocusedBorderColor = c.accent.copy(alpha = .35f),
                        focusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                        unfocusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                        cursorColor = c.accent
                    )
                    Text("规则信息", color = c.accentText, fontSize = 12.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                    OutlinedTextField(note, { onChange(edit.copy(note = it)) }, label = { Text("备注") }, shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), colors = fieldColors,
                        modifier = Modifier.fillMaxWidth(), enabled = !saving, singleLine = true)

                    Text("分类", color = c.accentText, fontSize = 12.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                    SkipType.entries.chunked(3).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            row.forEach { type ->
                                ChoiceChip(type.label, skipType == type.key, { if (enabled) onChange(GkdRuleDocument.changeType(edit, original.skipType, type)) }, Modifier.weight(1f))
                            }
                            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }

                    Text("匹配条件", color = c.accentText, fontSize = 12.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                    if (original.groupName.startsWith("多步录制-") && !original.learnedRegion) {
                        OutlinedTextField(edit.contextMatches.orEmpty(),{onChange(edit.copy(contextMatches=it))},
                            label={Text("本步页面/广告标识（每行一个，全部满足）")},modifier=Modifier.fillMaxWidth(),
                            minLines=1,maxLines=4,enabled=enabled,shape=androidx.compose.foundation.shape.RoundedCornerShape(14.dp),colors=fieldColors)
                    }
                    if (manualInput) ManualTargetFields(targets, enabled) { onChange(edit.copy(targets = it)) }
                    else OutlinedTextField(targets, { onChange(edit.copy(targets = it)) }, label = { Text("匹配目标（GKD 选择器）") },
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), colors = fieldColors, modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 5, enabled = !saving, readOnly = original.learnedRegion)
                    Text(if (original.learnedRegion) "快照已固定页面、标识和目标；次数与重置方式可在下方修改。页面标识：${original.contextSelectors.joinToString()}"
                        else "备选目标每行一个。原有前置条件保留；只能编辑最终目标。", color = c.textSecondary, fontSize = 11.sp)
                    OutlinedTextField(excludeMatches, { onChange(edit.copy(excludeMatches = it)) }, label = { Text("排除目标 excludeMatches（可选）") },
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), colors = fieldColors, modifier = Modifier.fillMaxWidth(), minLines = 1, maxLines = 3, enabled = !saving)
                    OutlinedTextField(excludeAllMatches, { onChange(edit.copy(excludeAllMatches = it)) }, label = { Text("排除规则 excludeAllMatches（可选）") },
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), colors = fieldColors, modifier = Modifier.fillMaxWidth(), minLines = 1, maxLines = 3, enabled = !saving)
                    OutlinedTextField(activityIds, { onChange(edit.copy(activityIds = it, scopeAcknowledged = false)) }, label = { Text(if (original.learnedRegion) "快照限定页面" else "限定页面 ActivityId（可选，每行一个）") },
                        placeholder = { Text("未限定页面，按应用与控件条件匹配") },
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), colors = fieldColors, modifier = Modifier.fillMaxWidth(), minLines = 1, maxLines = 3, enabled = !saving, readOnly = original.learnedRegion)
                    if (edit.needsScopeConfirmation()) {
                        Text("未限定页面和匹配窗口：应用内相关事件都可能触发查询。最多次数与动作冷却不限制未命中查询；建议用快照带入页面，或填写 ActivityId。",
                            color = c.textSecondary, fontSize = 12.sp, lineHeight = 18.sp)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = edit.scopeAcknowledged, enabled = enabled, onCheckedChange = {
                                onChange(edit.copy(scopeAcknowledged = it))
                            })
                            Text("我确认需要全应用范围匹配", color = c.textPrimary, fontSize = 12.sp)
                        }
                    }

                    Text("执行动作", color = c.accentText, fontSize = 12.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                    val actionKind = when (actionName) {
                        "clickNode" -> ActionKind.CLICK_NODE
                        "clickCenter" -> ActionKind.CLICK_CENTER
                        "longClick" -> ActionKind.LONG_CLICK
                        "longClickNode" -> ActionKind.LONG_CLICK_NODE
                        "longClickCenter" -> ActionKind.LONG_CLICK_CENTER
                        "back" -> ActionKind.BACK
                        "swipe" -> ActionKind.SWIPE_ARG
                        else -> ActionKind.CLICK
                    }
                    RuleActionChoices(actionKind, swipeDirection, { kind ->
                        if (enabled) onChange(edit.copy(action = when (kind) {
                            ActionKind.CLICK -> "click"
                            ActionKind.CLICK_NODE -> "clickNode"
                            ActionKind.CLICK_CENTER -> "clickCenter"
                            ActionKind.LONG_CLICK -> "longClick"
                            ActionKind.LONG_CLICK_NODE -> "longClickNode"
                            ActionKind.LONG_CLICK_CENTER -> "longClickCenter"
                            ActionKind.BACK -> "back"
                            ActionKind.SWIPE_ARG, ActionKind.SWIPE_LEFT -> "swipe"
                            else -> actionName
                        }))
                    }, { if (enabled) onChange(edit.copy(swipeDirection = it)) }, region = original.learnedRegion)
                    if (original.source == RuleSource.LEARNED && actionKind in setOf(ActionKind.CLICK_CENTER, ActionKind.CLICK))
                        LearnedTapFields(tap, !saving, actionKind == ActionKind.CLICK) { onChange(edit.copy(learnedTap = it)) }
                    if (actionName == "swipe") {
                        OutlinedTextField(swipeDuration, { onChange(edit.copy(swipeDuration = it.filter(Char::isDigit))) },
                            label = { Text("滑动时长（毫秒）") }, shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), colors = fieldColors,
                            modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !saving)
                    }

                    Text("生效条件与次数", modifier = Modifier.padding(top = LsSpace.groupAfter),
                        lineHeight = 18.sp, color = c.accentText, fontSize = 12.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(matchTime, { onChange(edit.copy(matchTime = it.filter(Char::isDigit), scopeAcknowledged = false)) },
                            label = { Text("匹配窗口（毫秒）") }, placeholder = { Text("不限") }, shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), colors = fieldColors,
                            modifier = Modifier.weight(1f), singleLine = true, enabled = !saving)
                        OutlinedTextField(matchDelay, { onChange(edit.copy(matchDelay = it.filter(Char::isDigit))) },
                            label = { Text("匹配延迟（毫秒）") }, placeholder = { Text("无") }, shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), colors = fieldColors,
                            modifier = Modifier.weight(1f), singleLine = true, enabled = !saving)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(actionMaximum, { onChange(edit.copy(actionMaximum = it.filter(Char::isDigit))) },
                            label = { Text("最多次数") }, placeholder = { Text("不限") }, shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), colors = fieldColors,
                            modifier = Modifier.weight(1f), singleLine = true, enabled = !saving)
                        OutlinedTextField(actionCd, { onChange(edit.copy(actionCd = it.filter(Char::isDigit))) },
                            label = { Text("动作冷却（毫秒）") }, placeholder = { Text("默认") }, shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), colors = fieldColors,
                            modifier = Modifier.weight(1f), singleLine = true, enabled = !saving)
                    }
                    OutlinedTextField(delay, { onChange(edit.copy(delay = it.filter(Char::isDigit))) }, label = { Text("动作延迟（毫秒）") },
                        placeholder = { Text("继承") }, shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), colors = fieldColors,
                        modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !saving)
                    Text("次数重置", color = c.accentText, fontSize = 12.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("activity" to "页面切换", "app" to "应用重开", "match" to "重新匹配").forEach { (key, label) ->
                            ChoiceChip(label, resetMatch == key, { onChange(edit.copy(resetMatch = key)) },
                                Modifier.weight(1f), enabled = !saving)
                        }
                    }
                    Text("同页弹窗会再次出现时，可清空「最多次数」以继承组设置（组也未限制则不限），并保留动作冷却；填 0 表示禁用。", color = c.textSecondary, fontSize = 11.sp)
                    Text("页面切换：页面身份变化时重置；应用重开：重新进入应用时重置；重新匹配：规则退出适用范围后再次进入时重置，不是按钮消失后重现。", color = c.textSecondary, fontSize = 11.sp, lineHeight = 16.sp)
                    Text("留空表示继承规则组设置；改动只写入当前规则，前置条件、组作用域及共享状态保持原样。", color = c.textSecondary, fontSize = 11.sp)
    }
}
