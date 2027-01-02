package com.sheepskip.app

import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import com.sheepskip.app.data.skipPeriodKeys
import com.sheepskip.app.ui.pages.launchExternalLink
import com.sheepskip.app.ui.pages.customRuleTitle
import com.sheepskip.app.ui.topGlassAlpha
import org.junit.Assert.*
import org.junit.Test

class SettingsLayoutTest {
    @Test fun recentsHidingAppliesDirectlyWithoutTaskLockConflictPrompt() {
        val page = File("src/main/java/com/sheepskip/app/ui/pages/AboutPage.kt").readText()
        val hiding = page.substringAfter("title = \"后台隐藏\"").substringBefore("title = \"特权服务\"")
        assertTrue(hiding.contains("在最近任务隐藏羊跳跳，运行更无感"))
        assertTrue(hiding.contains("updateRecents(hide)"))
        assertFalse(page.contains("HIDE_RECENTS"))
        assertFalse(page.contains("先解除最近任务锁定"))
        assertFalse(page.contains("请先关闭隐藏"))
        assertFalse(page.contains("与任务锁定二选一"))
        val lock = page.substringAfter("title = \"最近任务锁定羊跳跳\"").substringBefore("rom.autostartPath")
        assertTrue(lock.contains("选择「锁定」"))
        assertFalse(lock.contains("if (hidden)"))
        val update = page.substringAfter("fun updateRecents(hide: Boolean)").substringBefore("SectionHeader(\"保活运行\"")
        assertTrue(update.contains("if (recentsBusy) return"))
        assertTrue(update.contains("RecentsVisibility.update(app, settings, hide)"))
        assertTrue(update.contains("系统未能更改最近任务显示"))
    }

    @Test fun recentsHidingHelpAndBackendDoNotInvalidateTaskLocking() {
        val faq = File("src/main/java/com/sheepskip/app/ui/pages/FaqPage.kt").readText()
        assertFalse(faq.contains("两者选一个"))
        assertFalse(faq.contains("也就锁不了"))
        assertTrue(faq.contains("找到羊跳跳卡片 → 下拉或长按卡片 → 锁定"))
        val recents = File("src/main/java/com/sheepskip/app/data/RecentsVisibility.kt").readText()
        assertFalse(recents.contains("锁定自然失效"))
        assertTrue(recents.contains("tasks.forEach { it.setExcludeFromRecents(hide) }"))
        assertTrue(recents.contains("if (!apply(context, hide)) return false"))
        assertTrue(recents.contains("settings.hideFromRecents = hide"))
    }

    @Test fun homeStatsShareMetricCardInsetsAndKeepTheSameMinimumHeight() {
        val components = File("src/main/java/com/sheepskip/app/ui/Components.kt").readText()
        val stat = components.substringAfter("fun StatTile(").substringBefore("fun SubMetric(")
        val metric = components.substringAfter("fun SubMetric(").substringBefore("fun StatusDot(")
        for (card in listOf(stat, metric)) {
            assertTrue(card.contains("padding = LsSpace.page"))
            assertTrue(card.contains("heightIn(min = 96.dp)"))
            assertTrue(card.contains("Spacer(Modifier.weight(1f))"))
        }
        assertFalse(stat.contains("padding = 12.dp"))
        assertTrue(stat.contains("if (value == null)"))
    }

    @Test fun sectionAndCardSubtitlesStayInlineAndSmallBadgesNeverWrap() {
        val components = File("src/main/java/com/sheepskip/app/ui/Components.kt").readText()
        val description = components.substringAfter("fun ExpandableDescription(").substringBefore("/** 设置行")
        assertTrue(description.contains("maxLines = if (expanded) Int.MAX_VALUE else 1"))
        assertTrue(description.contains("onTextLayout = { if (!expanded) overflows = it.hasVisualOverflow }"))
        assertTrue(description.contains("KeyboardArrowDown"))
        assertTrue(components.substringAfter("fun SettingRow(").substringBefore("/**\n * 羊跳跳开关")
            .contains("Column(Modifier.weight(1f))"))
        val badge = components.substringAfter("fun TinyBadge(").substringBefore("/**\n * 全局弹窗")
        assertTrue(badge.contains("maxLines = 1, overflow = TextOverflow.Ellipsis"))
        val section = components.substringAfter("fun SectionHeader(").substringBefore("/**\n * 统计小卡")
        assertTrue(section.contains("Spacer(Modifier.width(8.dp))"))
        assertFalse(section.contains("Column(Modifier.weight(1f))"))
        val rulesPage = File("src/main/java/com/sheepskip/app/ui/pages/RulesPage.kt").readText()
        assertFalse(rulesPage.contains("SectionHeader(\"应用白名单\""))
        assertFalse(rulesPage.contains("private fun WhitelistDialog("))
        val settingRow = components.substringAfter("fun SettingRow(").substringBefore("/**\n * 羊跳跳开关")
        assertTrue(settingRow.contains("Column(Modifier.weight(1f))"))
        assertTrue(settingRow.contains("ExpandableDescription(subtitle, color = c.textSecondary)"))
        val rules = File("src/main/java/com/sheepskip/app/ui/pages/RulesPage.kt").readText()
        val subscription = rules.substringAfter("val busy = updating != null || probing").substringBefore("// ---- 全屏品牌广告")
        val header = rules.substringAfter("private fun RuleCardHeader(").substringBefore("internal fun RulesPage(")
        assertTrue(header.contains("Row(Modifier.fillMaxWidth()"))
        assertTrue(header.contains("FlowRow(Modifier.weight(1f),"))
        assertTrue(header.contains("TinyBadge(badge)\n        }\n        action()"))
        val title = subscription.substringBefore("FlowRow(Modifier.fillMaxWidth()")
        assertTrue(title.contains("RuleCardHeader(\"GKD订阅源\", \"仅供学习测试\")"))
        assertTrue(title.contains("GreenPill(if (busy)"))
        val details = subscription.substringAfter("FlowRow(Modifier.fillMaxWidth()").substringBefore("Text(\"主订阅\${stats.main}")
        assertTrue(details.contains("horizontalArrangement = Arrangement.SpaceBetween"))
        assertTrue(details.contains("maxItemsInEachRow = if (LocalDensity.current.fontScale >= 1.5f) 1 else 2"))
        assertTrue(details.substringAfter("主订阅源 · id").contains("GreenPill(\"修改订阅源\""))
        assertTrue(subscription.contains("主订阅\${stats.main}条·辅助源\${stats.auxiliary}条·自定义\${stats.local}条"))
        assertTrue(subscription.contains("if (busy) \"更新中…\" else \"更新\""))
        assertTrue(subscription.contains("GreenPill(\"修改订阅源\""))
        assertTrue(rules.contains("LSHorizontalDivider()\n                    SettingRow(title = \"自定义名单\""))
        assertFalse(subscription.contains("if (expanded)"))
        assertFalse(subscription.contains("KeyboardArrowDown"))
        assertTrue(subscription.contains("maxLines = 1, overflow = TextOverflow.Ellipsis"))
        val fallback = rules.substringAfter("// ---- 全屏品牌广告").substringBefore("val customCount =")
        assertTrue(fallback.contains("RuleCardHeader(\"全局开屏广告\", \"默认启用\") {\n                        LSSwitch(checked = settings.fallbackEnabled)"))
    }

    @Test fun appsFilterSharesOnlyTheSearchRowAndKeepsSymmetricPageInsets() {
        val source = File("src/main/java/com/sheepskip/app/ui/pages/AppsPage.kt").readText()
        val pinned = source.substringAfter("if (apps.isNotEmpty()) {").substringBefore("private fun AppRow(")
        assertTrue(pinned.contains("padding(horizontal = LsSpace.page)"))
        assertTrue(pinned.contains("trailing = {") && pinned.contains("AppsFilterMenu("))
        assertTrue(pinned.contains("buttonSize = 48.dp"))
        assertFalse(pinned.contains("Alignment.CenterEnd") || pinned.contains("padding(end = 44.dp)"))
        val area = source.substringAfter("private fun AppSearchArea(")
        val row = area.substringAfter("Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically")
            .substringBefore("Spacer(Modifier.height(LsSpace.listGap))")
        assertTrue(row.contains(".weight(1f)") && row.contains(".height(48.dp)"))
        assertTrue(row.contains("trailing?.invoke()"))
        assertFalse(row.contains("padding(horizontal = 4.dp)"))
        assertTrue(area.indexOf("trailing?.invoke()") < area.indexOf("countText ?:"))
    }

    @Test fun scopedCloseHasOneFullDescriptionAndReusesAppsSearchFilterRow() {
        val source = File("src/main/java/com/sheepskip/app/ui/pages/AppsPage.kt").readText()
        val page = source.substringAfter("internal fun CompanionScopePage(").substringBefore("private val IconBg")
        val description = "需要WSS授权以及可用的ADB/Shizuku/Root授权以监听目标应用的运行状态，启用后静默常驻通知栏，以便恢复服务。"
        assertEquals(1, page.windowed(description.length).count { it == description })
        assertTrue(page.contains("SettingRow(title = \"启用局部关闭\","))
        assertFalse(page.contains("subtitle = runtime.message") || page.contains("ExpandableDescription("))
        assertFalse(page.contains("需要实际 WSS 授权"))
        assertTrue(page.contains("LSSwitch(checked = settings.scopedServiceEnabled"))
        assertTrue(page.contains("settings.scopedServiceEnabled && !runtime.available"))
        assertTrue(page.contains("当前未生效："))
        assertTrue(page.contains("SectionHeader(\"要关闭的应用\")"))
        assertFalse(page.contains("SectionHeader(\"应用范围\""))
        val search = page.substringAfter("AppSearchArea(query,").substringBefore("if (error != null)")
        assertTrue(search.contains("trailing = {") && search.contains("AppsFilterMenu("))
        assertTrue(search.contains("buttonSize = 48.dp"))
        assertFalse(page.substringBefore("AppSearchArea(query,").contains("AppsFilterMenu("))
    }

    @Test fun settingsContactLinksAreActionableAndFaqAndGroupTextAreSelectable() {
        val about = File("src/main/java/com/sheepskip/app/ui/pages/AboutPage.kt").readText()
        assertTrue(about.contains("PageHeader(\"个性设置更顺手\")"))
        assertFalse(about.contains("。\""))
        assertTrue(about.contains("title = \"作者\"") && about.contains("Text(\"道清\""))
        assertTrue(about.contains("fun followAuthor() = openLink(\"https://www.coolapk.com/u/54937\", \"作者酷安主页\")"))
        val author = about.substringAfter("title = \"作者\"").substringBefore("title = \"数据存储\"")
        assertTrue(author.contains("GreenPill(\"关注\", onClick = { followAuthor() }, small = true)"))
        assertFalse(about.contains("showAuthorQr") || about.contains("author_wechat_qr"))
        assertFalse(about.contains("mp.weixin.qq.com") || about.contains("weixin.qq.com/r/mp/"))
        assertFalse(about.contains("com.tencent.mm") || about.contains("关注公众号"))
        assertTrue(about.contains("https://qm.qq.com/q/SAh44tCXGa"))
        assertTrue(about.contains("GreenPill(\"申请加入\""))
        val group = about.substringAfter("Text(\"交流反馈群\"").substringBefore("GreenPill(\"申请加入\"")
        assertTrue(group.contains("SelectionContainer") && group.contains("1132870600"))
        assertTrue(about.contains("上岛显示提示语、跳过次数等"))
        val faq = File("src/main/java/com/sheepskip/app/ui/pages/FaqPage.kt").readText()
        assertTrue(faq.substringAfter("private fun FaqItem(").contains("SelectionContainer(Modifier.weight(1f))"))
        assertTrue(faq.contains("SelectionContainer {\n                        Text(\n                            body.replace"))
        val setting = File("src/main/java/com/sheepskip/app/ui/Components.kt").readText()
            .substringAfter("fun SettingRow(").substringBefore("/**\n * 羊跳跳开关")
        assertTrue(setting.contains("maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis"))
    }

    @Test fun appDetailCategoryCountFollowsNameAndDescriptionPrecedesSourceAndHits() {
        val source = File("src/main/java/com/sheepskip/app/ui/pages/AppDetailPage.kt").readText()
        val title = source.substringAfter("Text(t.label,").substringBefore("if (hasContent) TypeHitHistory")
        assertTrue(title.contains("Spacer(Modifier.width(LsSpace.listGap))"))
        assertTrue(title.contains("\"\$enabledCount/\$count\""))
        assertFalse(title.contains("Spacer(Modifier.weight(1f))"))
        val group = source.substringAfter("// 组名是").substringBefore("LSSwitch(\n                                        checked = groupOn")
        assertTrue(group.indexOf("Text(desc,") in 0 until group.indexOf("val source = rs.first().nativeSourceKey"))
        assertTrue(group.indexOf("val source = rs.first().nativeSourceKey") < group.indexOf("val stats ="))
        assertTrue(group.contains("padding(start = LsSpace.listGap, top = 4.dp)"))
        assertTrue(group.contains("Modifier.weight(1f, fill = false)"))
    }

    @Test fun appDetailWhitelistSpacingIsSymmetricAndCustomRowsAlignWithSubscriptions() {
        val source = File("src/main/java/com/sheepskip/app/ui/pages/AppDetailPage.kt").readText()
        val before = source.substringBefore("// 白名单优先").trimEnd()
        val after = source.substringAfter("// 白名单优先").substringBefore("if (manualRules.isNotEmpty())").trimEnd()
        assertTrue("白名单卡片上方使用公共卡间距", before.endsWith("Spacer(Modifier.height(LsSpace.card))"))
        assertTrue("白名单卡片下方使用同一间距", after.endsWith("Spacer(Modifier.height(LsSpace.card))"))
        val children = source.substringAfter("AnimatedVisibility(visible = tExpanded)")
        val custom = children.substringAfter("tCustom.forEach { rule ->").substringBefore("tGroups.forEach")
        val groups = children.substringAfter("tGroups.forEach")
        val textInset = "Column(Modifier.weight(1f).padding(start = LsSpace.listGap, end = LsSpace.listGap))"
        assertTrue("自定义规则文字与订阅规则使用相同内边距", custom.contains(textInset))
        assertTrue(groups.contains(textInset))
        assertTrue("只缩进文字列，开关保持靠右", custom.contains("Row(Modifier.fillMaxWidth().padding(vertical = LsSpace.listGap)"))
    }

    @Test fun quickPopupCommitsInPlaceAndManualCardsShowTitleAndConfirmedTrash() {
        val source = File("src/main/java/com/sheepskip/app/ui/pages/AppDetailPage.kt").readText()
        val dialog = source.substringAfter("// 参考李跳跳：").substringBefore("fun AppIconLarge(")
        assertFalse(source.contains("onAddRule"))
        assertTrue(dialog.contains("GkdRuleDocument.quickPopupRule("))
        assertTrue(dialog.contains("Text(\"窗口文案或控件id\","))
        val settings = File("src/main/java/com/sheepskip/app/ui/pages/AboutPage.kt").readText()
        assertTrue(settings.contains("SectionHeader(\"增强保活\", hint = \"增强后台运行的稳定性\")"))
        assertTrue(dialog.contains("要关闭的弹窗文案、控件id"))
        assertTrue(dialog.contains("RadioButton(selected = backClose"))
        assertTrue(dialog.contains("val useBack = backClose"))
        assertTrue(dialog.contains("createdAt, useBack"))
        assertTrue(dialog.contains("store.upsertUserRule(rule, confirmed = true)"))
        assertTrue(dialog.indexOf("store.upsertUserRule") < dialog.indexOf("showAddDialog = false\n                            Toast"))
        assertTrue(dialog.contains("withContext(Dispatchers.IO)") && dialog.contains("if (!saving)"))
        assertTrue(dialog.contains("repo.reloadLocal()") && dialog.contains("AppState.userRules.value = repo.localUser()"))
        assertTrue(dialog.contains("saveError = e.message") && dialog.contains("val createdAt = remember(pkg)"))
        assertFalse(dialog.contains("onBack()") || dialog.contains("AddRulePage("))
        val cards = source.substringAfter("if (manualRules.isNotEmpty())").substringBefore("// 逐类型设置")
        assertTrue(cards.contains("SectionHeader(\"自定义规则\")") && cards.contains("LSCard("))
        assertTrue(cards.contains("customRuleTitle(rule.note.ifBlank"))
        assertTrue(cards.contains("pendingDelete = rule") && cards.contains("Icons.Outlined.Delete"))
        assertTrue(source.contains("store.deleteManualRule(pkg, rule.id)"))
        assertTrue(source.indexOf("// 白名单优先") < source.indexOf("if (manualRules.isNotEmpty())"))
    }

    @Test fun quickPopupFieldsShareStylesAndActivityHintDoesNotPromiseAutomaticFill() {
        val source = File("src/main/java/com/sheepskip/app/ui/pages/AppDetailPage.kt").readText()
        val dialog = source.substringAfter("if (showAddDialog) {").substringBefore("onConfirm = {")
        val fields = dialog.substringAfter("val fieldColors =").substringBefore("if (activityInput.isBlank())")
        assertEquals(3, Regex("shape = fieldShape").findAll(fields).count())
        assertEquals(3, Regex("textStyle = fieldTextStyle").findAll(fields).count())
        assertTrue(dialog.contains("Column(Modifier.fillMaxWidth().heightIn(max = 380.dp)"))
        assertTrue(dialog.contains("建议用快照学习获取 ActivityId。"))
        assertFalse(dialog.contains("自动带入页面"))
    }

    @Test fun quickPopupOptionsAlignControlsAndHaveSingleScopeToggleOwner() {
        val source = File("src/main/java/com/sheepskip/app/ui/pages/AppDetailPage.kt").readText()
        val options = source.substringAfter("if (activityInput.isBlank()) {")
            .substringBefore("Text(\"第一项既是窗口文案/控件 ID")
        assertEquals(2, Regex("modifier = Modifier.size\\(48.dp\\)").findAll(options).count())
        assertEquals(2, Regex("modifier = Modifier.weight\\(1f\\)").findAll(options).count())
        assertTrue(options.contains(".toggleable(value = scopeAcknowledged, enabled = !saving, role = Role.Checkbox)"))
        assertTrue(options.contains("Checkbox(scopeAcknowledged, onCheckedChange = null"))
        assertTrue(options.contains("RadioButton(selected = backClose, onClick = null"))
    }

    @Test fun recordingEntryIsHiddenWhileExistingBatchCardsHaveConfirmedDeletion() {
        val root = File("src/main/java/com/sheepskip/app")
        val page = root.resolve("ui/pages/RulesPage.kt").readText()
        val visible = page.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        assertFalse(visible.contains("SettingRow(title = \"连续录制\""))
        assertFalse(visible.contains("learning?.show(c)"))
        assertFalse(page.contains("独立保存仍可在下方逐条进行"))
        val cards = visible.substringAfter("drafts.groupBy").substringBefore("item(key = \"drafts:title\")")
        assertTrue(cards.contains("Icons.Default.Delete") && cards.contains("删除这组草稿"))
        assertTrue(cards.contains("deletingBatch = batch.toList()"))
        val remove = visible.substringAfter("deletingBatch?.let").substringBefore("deletingDraft?.let")
        assertTrue(remove.contains("LsAlertDialog(") && remove.contains("删除整组"))
        assertTrue(remove.contains("store.updatePending") && remove.contains("current.toSet() == batch.toSet()"))
        assertTrue(remove.contains("it.pkg == batch.first().pkg && it.batch == batch.first().batch"))
        assertFalse(remove.contains("removeLearned") || remove.contains("deleteSnapshot"))
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.substringAfter(".RecordingTileService").substringBefore(">").contains("android:enabled=\"false\""))
        val tile = root.resolve("LearningTileService.kt").readText().replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        assertFalse(tile.contains("owner.learning.show(colors)"))
    }

    @Test fun recordingCardsShowTimeAndTrashWithoutSelectorDetailsAndChainsCanDropSteps() {
        val page=File("src/main/java/com/sheepskip/app/ui/pages/RulesPage.kt").readText()
        val cards=page.substringAfter("items(drafts.size").substringBefore("if (focusedBatch != null")
        assertTrue(cards.contains("LearningCard(") && cards.contains("LearningStatus.DRAFT"))
        assertTrue(cards.contains("time = cand.time") && cards.contains("第 \${cand.step} 步"))
        assertTrue(cards.contains("删除草稿") && cards.contains("deletingDraft = cand") && cards.contains("draftCandidate = cand"))
        assertFalse(cards.contains("SettingRow("))
        val saved = File("src/main/java/com/sheepskip/app/ui/pages/SavedLearningControls.kt").readText()
        val shared = saved.substringAfter("internal fun LearningCard(").substringBefore("internal fun SavedLearningControls(")
        assertTrue(shared.contains("AppIcon(pkg)") && shared.contains("TinyBadge(status.label") && shared.contains("RuleEditButton("))
        assertTrue(shared.contains("\$detail · \$stamp") && shared.contains("MM-dd HH:mm:ss"))
        assertTrue(shared.contains("!blocked && enabled") && shared.contains("Icons.Outlined.Delete"))
        val archived = saved.substringAfter("items(frames.size").substringBefore("internal fun SnapshotLearningPage(")
        assertTrue(archived.contains("LearningCard(") && archived.contains("saved.detail()") && archived.contains("time = saved.savedAt"))
        assertTrue(archived.contains("idle && ready") && archived.contains("deleting = saved.savedAt"))
        assertFalse(cards.contains("Text(cand.activity") || cards.contains("Text(rule.matchSelector"))
        val chain=File("src/main/java/com/sheepskip/app/ui/pages/CustomRulesPage.kt").readText().substringAfter("internal fun RecordingChainPage(")
        assertTrue(chain.contains("删除本步") && chain.contains("withoutChainStep(links,index)"))
        assertTrue(chain.contains("创建于 ") && chain.contains("skipType = SkipType.SEGMENT_AD.key"))
        assertTrue(chain.contains("resetMatch = \"match\", actionMaximum = \"\""))
        assertTrue(chain.contains("store.removePending(checkNotNull(candidates)[retained[index]])"))
    }

    @Test fun naturalRecordingDoesNotExposeFrozenPickerAndKeepsLegacyWriterIsolated() {
        val root=File("src/main/java/com/sheepskip/app")
        val overlay=root.resolve("LearningControlOverlay.kt").readText()
        assertFalse(overlay.contains("选取本步控件") || overlay.contains("owner.startRecordingStep("))
        val capture = root.resolve("engine/RuleEngine.kt").readText()
            .substringAfter("private fun captureRecordingNodes(").substringBefore("// ---------- 主流程")
        assertTrue(capture.contains("it.id == windowId") && capture.contains("root.windowId != windowId"))
        assertTrue(capture.contains("timeoutMs = 500L") && capture.contains("captureAiNodes("))
        assertTrue(capture.contains("saveRecordingNodes(evidence)"))
        assertFalse(capture.contains("takeScreenshot(") || capture.contains("dispatchGesture(") || capture.contains("postDelayed("))
        val click = root.resolve("engine/RuleEngine.kt").readText()
            .substringAfter("private fun captureClick(").substringBefore("private fun captureRecordingNodes(")
        assertTrue(click.indexOf("if (!onLearn(item)) return") < click.indexOf("captureRecordingNodes(item"))
        val marker=root.resolve("ai/DirectMarkOverlay.kt").readText()
        assertTrue(marker.contains("learningMode && recordingBatch == 0L"))
        assertTrue(marker.contains("加入本步") && marker.contains("返回录制"))
        val save=marker.substringAfter("val id = recordingBatch").substringBefore("CoroutineScope(Dispatchers.IO).launch")
        assertTrue(save.contains("service.saveRecordingSelection("))
        assertFalse(save.contains("startActivity(") || save.contains("dispatchGesture("))
        val engine=root.resolve("engine/RuleEngine.kt").readText()
        assertTrue(engine.contains("selectingRecordingBatch != 0L || event.eventTime < captureStartUptime"))
        val commit=engine.substringAfter("internal fun saveRecordingSelection(").substringBefore("private val captureTimeout")
        assertTrue(commit.contains("settings.captureSince == id") && commit.contains("finishingBatch == 0L"))
        assertTrue(commit.indexOf("val added = onLearn(item)") < commit.indexOf("settings.captureCount = item.step"))
        assertTrue(commit.contains("if (added) settings.captureCount"))
        val service=root.resolve("SkipService.kt").readText().substringAfter("internal fun saveRecordingSelection(").substringBefore("internal fun saveMarkedLearning(")
        assertTrue(service.contains("eng.post") && service.contains("markedEvidenceAllowed(candidate.pkg, identity)"))
        assertTrue(service.indexOf("SnapshotLearning.verify(") < service.indexOf("eng.saveRecordingSelection("))
    }

    @Test fun recordingInputDiagnosticsCoverEntryGatesWithoutInferringClicks() {
        val service = File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
        val ingress = service.substringAfter("private fun dispatchAccessibilityEvent(").substringBefore("// 对齐 GKD：选中包")
        val diagnostic = ingress.substringAfter("val recordingInput =").substringBefore("val windowEvent")
        assertTrue(diagnostic.contains("recording.input_received"))
        assertTrue(diagnostic.indexOf("recording.input_received") < diagnostic.indexOf("if (instance !== this) return"))
        assertTrue(diagnostic.contains("stale_instance") && diagnostic.contains("signature_rejected") && diagnostic.contains("automation_selected"))
        assertTrue(diagnostic.contains("isRecordingClick(t)") && diagnostic.contains("evPkg == settings.capturePkg"))
        assertFalse(diagnostic.contains("TYPE_TOUCH_") || diagnostic.contains("TYPE_VIEW_LONG_CLICKED") || diagnostic.contains("TYPE_VIEW_SELECTED"))
        assertFalse(diagnostic.contains("sampleEvent") || diagnostic.contains("event.source") || diagnostic.contains("event.text"))
        assertTrue(service.contains("val timeout = NOTIFICATION_TIMEOUT_MS"))
        assertTrue(service.contains("private val NOTIFICATION_TIMEOUT_MS = 0L"))
        val mask = service.substringAfter("private fun applyEventMask(").substringBefore("val want =")
        val dispatch = service.substringBefore("e.enqueueNativeEvent(event, callbackId)")
            .substringAfterLast("if (com.sheepskip.app.engine.GkdExecutionHost.READY_FOR_DEVICE &&")
        assertTrue(dispatch.contains("TYPE_VIEW_CLICKED"))
        val engine = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        val consume = engine.substringAfter("consume = { owned, current ->").substringBefore("onFailure =")
        for (section in listOf(mask, dispatch, consume)) {
            assertFalse(section.contains("TYPE_VIEW_SELECTED") || section.contains("TYPE_TOUCH_INTERACTION_END") ||
                section.contains("TYPE_VIEW_LONG_CLICKED"))
        }
        assertTrue(consume.contains("isRecordingClick(owned.event.eventType)"))
        val capture = engine.substringAfter("private fun captureClick(").substringBefore("private fun captureRecordingNodes(")
        assertTrue(capture.indexOf("!isRecordingClick(event.eventType)") in 0 until capture.indexOf("copy.source"))
        assertTrue(capture.contains("actionKind = ActionKind.CLICK") && !capture.contains("LONG_CLICK"))
    }

    @Test fun singleRecordingDraftUsesFixedConfirmationActionsInsteadOfLegacyInlineButtons() {
        val page = File("src/main/java/com/sheepskip/app/ui/pages/RulesPage.kt").readText()
        assertFalse(page.contains("\"记住它\"") || page.contains("OutlinePill(\"忽略\""))
        assertTrue(page.contains("RecordingDraftPage("))
        val editor = page.substringAfter("internal fun RecordingDraftPage(").substringBefore("/** 时间戳格式化 */")
        assertTrue(editor.contains("SubpageHeader(\"确认录制规则\""))
        assertTrue(editor.contains("CustomRuleFields("))
        assertTrue(editor.contains("LazyColumn(Modifier.weight(1f)"))
        assertTrue(editor.contains("navigationBarsPadding().imePadding()"))
        assertTrue(editor.contains("\"确认保存\"") && editor.contains("\"放弃草稿\""))
        assertTrue(editor.contains("store.requirePending(cand)"))
        assertTrue(editor.indexOf("store.upsertLearnedRule(rule)") < editor.indexOf("store.removePending(cand)"))
        assertTrue(editor.contains("LsAlertDialog("))
        assertTrue(editor.contains("dismissButton = { Text(\"取消\") }"))
    }
    @Test fun recordingChainIsExplicitUsesSharedFieldsAndCommitsTheWholeNativeGroup() {
        val root=File("src/main/java/com/sheepskip/app")
        val page=root.resolve("ui/pages/RulesPage.kt").readText()
        assertTrue(page.contains("组合为多步规则"))
        assertTrue(page.contains("it.pkg to it.batch"))
        assertTrue(page.contains("batch.sortedBy { it.step }"))
        val editor=root.resolve("ui/pages/CustomRulesPage.kt").readText().substringAfter("internal fun RecordingChainPage(")
            .substringBefore("private fun ManualTargetFields(")
        assertTrue(editor.contains("SubpageHeader("))
        assertTrue(editor.contains("LSCard("))
        assertTrue(editor.contains("CustomRuleFields(rule,fields,!saving)"))
        assertTrue(editor.contains("前置步骤"))
        assertTrue(editor.contains("0 until index"))
        assertTrue(editor.contains("store.saveRecordingChain("))
        assertTrue(editor.contains("store.changeRecordingChain("))
        assertTrue(editor.contains("确认保存整组"))
        assertTrue(editor.contains("navigationBarsPadding().imePadding()"))
        val store=root.resolve("data/Store.kt").readText()
        val save=store.substringAfter("internal fun saveRecordingChain(").substringBefore("internal fun changeRecordingChain(")
        assertTrue(save.indexOf("pending.singleOrNull") in 0 until save.indexOf("writeLocalRuleDocument("))
        assertTrue(save.indexOf("writeLocalRuleDocument(") in 0 until save.indexOf("savePending(remaining)"))
        assertTrue(save.contains("outsideGroup"))
        assertTrue(save.contains("// Repository load takes repo -> storage; never acquire repo while holding storage."))
        assertTrue(save.contains("val remaining = readPending(strict = true).filterNot"))
        val change=store.substringAfter("internal fun changeRecordingChain(").substringBefore("internal fun changeCustomRule(")
        assertTrue(change.contains("enabledBefore"))
        assertTrue(change.contains("settings.isRuleConfiguredEnabled(it)"))
        assertTrue(change.contains("originals.first { it.id == changed.id }.skipType != changed.skipType"))
    }
    @Test fun manualCreationReusesSnapshotFieldsInARealSubpageWithFixedActions() {
        val root=File("src/main/java/com/sheepskip/app")
        val rules=root.resolve("ui/pages/RulesPage.kt").readText()
        val page=rules.substringAfter("internal fun AddRulePage(").substringBefore("internal fun ruleActionLabel")
        assertTrue(page.contains("SubpageHeader(\"创建规则\""))
        assertTrue(page.contains("CustomRuleFields(original, edit, !saving, manualInput = true)"))
        assertTrue(page.contains("navigationBarsPadding().imePadding()"))
        assertTrue(page.contains("store.upsertUserRule(rule, confirmed = true)"))
        assertFalse(page.contains("LsAlertDialog("))
        assertFalse(rules.contains("fun AddRuleDialog("))
        val fields=root.resolve("ui/pages/CustomRulesPage.kt").readText()
        assertTrue(fields.contains("Text(\"生效条件与次数\", modifier = Modifier.padding(top = LsSpace.groupAfter)"))
        assertTrue(fields.contains("Arrangement.spacedBy(LsSpace.rulesGap)"))
        val detail=root.resolve("ui/pages/AppDetailPage.kt").readText()
        assertTrue(detail.contains("val tCustom = customByType[t.key].orEmpty()"))
        assertTrue(detail.contains("tCustom.forEach { rule ->"))
        assertTrue(detail.contains("hitStatsByRule(pkg, allHits)"))
        assertTrue(detail.substringAfter("tCustom.forEach { rule ->").substringBefore("tGroups.forEach")
            .contains("TypeHitHistory(customStats[rule.switchId])"))
        assertTrue(detail.contains("settings.setRuleDisabled(pkg, it.switchId, !on)"))
        assertTrue(detail.contains("if (on) settings.setGroupEnabled(pkg, it.switchGroup, true)"))
        val main=root.resolve("MainActivity.kt").readText()
        assertTrue(main.contains("manualPkg = addRulePkg"))
        assertTrue(main.contains("val mainPage = addRulePkg == null"))
    }

    @Test fun homeAnimatesInventoryWhileRulesShowTheTotalOnlyOnTheCard() {
        val pages = File("src/main/java/com/sheepskip/app/ui/pages")
        val home = pages.resolve("HomePage.kt").readText()
        assertTrue(home.contains("metric(inventory.byApp.size)"))
        assertTrue(home.contains("metric(inventory.total)"))
        val rules = pages.resolve("RulesPage.kt").readText()
        assertTrue(rules.contains("SectionHeader(\"规则设置\", hint = \"支持自定义订阅源与规则\")"))
        assertEquals(1, Regex("规则总数").findAll(rules).count())
        assertTrue(rules.contains("主订阅\${stats.main}条·辅助源\${stats.auxiliary}条·自定义\${stats.local}条"))
        assertFalse(rules.contains("含未启用规则"))
    }

    @Test fun paymentProtectionPreservesManualSnapshotAndRefreshesDeliveryOnStop() {
        val root = File("src/main/java/com/sheepskip/app")
        val service = root.resolve("SkipService.kt").readText()
        val overlay = root.resolve("ai/DirectMarkOverlay.kt").readText()
        assertTrue(service.contains("learningAllowed() = learningStandbyAllowed()"))
        assertFalse(overlay.contains("snapshotProtected") || overlay.contains("protectSnapshot"))
        assertTrue(overlay.substringAfter("fun stop(").substringBefore("private fun capture()").contains("service.refreshLearningDelivery()"))
        val capture = overlay.substringAfter("private fun capture()")
        assertTrue(capture.contains("service.snapshotPageGeneration != tapPage"))
        assertTrue(service.contains("paymentQuiet && manualInputRequested() -> fullFlags"))
    }

    @Test fun quickTilesLaunchControlsAndKeepAndroid14SystemLaunchSingle() {
        val root = File("src/main/java/com/sheepskip/app")
        val tile = root.resolve("LearningTileService.kt").readText()
        val manifest = File("src/main/AndroidManifest.xml").readText()
        for (name in listOf("Snapshot", "Recording", "Diagnostics")) {
            assertTrue(manifest.contains(".$name" + "TileService"))
            assertTrue(tile.contains("class $name" + "TileService"))
        }
        assertTrue(tile.contains("setActivityLaunchForClick(action())"))
        val click = tile.substringAfter("override fun onClick()").substringBefore("class SnapshotTileService")
        assertTrue(click.contains("Build.VERSION.SDK_INT < 34"))
        assertFalse(click.contains("startActivityAndCollapse(action())"))
        assertTrue(tile.contains("settingsReady.await()"))
        val trampoline = File("src/main/AndroidManifest.xml").readText().substringAfter(".LearningTileActivity").substringBefore("/>")
        assertTrue(trampoline.contains("android:taskAffinity=\"\"") && trampoline.contains("android:noHistory=\"true\""))
        assertTrue(tile.contains("FLAG_ACTIVITY_MULTIPLE_TASK"))
        assertFalse(tile.contains("MainActivity::class"))
        assertTrue(tile.contains("owner.startSnapshotLearning(colors)"))
        assertTrue(tile.contains("owner.learning.show(colors)"))
        assertTrue(tile.contains("standby = !LogArchives.status.value.active"))
        for ((file,key) in listOf("ai/DirectMarkOverlay.kt" to "positionKey", "LearningControlOverlay.kt" to "\"recording\"",
            "data/LogControlOverlay.kt" to "\"diagnostics\"")) {
            val source = root.resolve(file).readText()
            assertTrue(source.contains("OverlayPosition.restore("))
            assertTrue(source.contains("OverlayPosition.save("))
            assertTrue(source.contains(key))
        }
        val page = root.resolve("ui/pages/RulesPage.kt").readText()
        assertTrue(page.contains("通过快照选择控件创建规则；已有草稿仍可确认、组合或删除。"))
        assertFalse(page.contains("showAddDialog") || page.contains("仅保留最新一份"))
        assertTrue(page.contains("savedSnapshotItems?.invoke(this)"))
        assertTrue(root.resolve("ui/pages/SavedLearningControls.kt").readText().contains("items(frames.size"))
    }

    @Test fun oldGeneratedNotesUseConfirmedLabelWithoutChangingPersonalNotes() {
        assertEquals("全屏广告·自建", customRuleTitle("演示学习 · 全屏广告 · 用户确认"))
        assertEquals("开屏广告·自建", customRuleTitle("开屏广告 · 已确认"))
        assertEquals("学习助手 · 用户确认后关闭", customRuleTitle("学习助手 · 用户确认后关闭"))
    }

    @Test fun customLearningShowsCompactRowsAndTutorial() {
        val pages = File("src/main/java/com/sheepskip/app/ui/pages")
        val page = pages.resolve("RulesPage.kt").readText()
        val snapshots = pages.resolve("SavedLearningControls.kt").readText()
        val rows = pages.resolve("CustomRulesPage.kt").readText().substringBefore("val original = pending")
        val tutorial = page.substringAfter("title = { Text(\"自定义规则教程\"").substringBefore("modifier = Modifier.heightIn")
            .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        assertFalse(tutorial.contains("录制") || tutorial.contains("多步规则"))
        assertTrue(tutorial.contains("使用快照选择控件"))
        assertTrue(page.contains("在目标应用复现窗口后点击快照保存"))
        assertTrue(page.contains("正常点击演示，自动采集节点并按顺序生成草稿；不截屏、不代点"))
        assertTrue(page.contains("Icons.Outlined.Info") && page.contains("自定义规则教程") && page.contains("磁贴图标"))
        assertFalse(page.contains("默认同时保存画面与控件"))
        assertTrue(snapshots.contains("\"编辑快照\"") && snapshots.contains("\"编辑录制规则\"") && snapshots.contains("onOpen(saved.savedAt)"))
        assertFalse(snapshots.contains("GreenPill(\"打开快照\""))
        assertTrue(rows.contains("RuleEditButton(\"编辑规则\"") && rows.contains("创建于"))
        assertFalse(rows.contains("TinyBadge(") || rows.contains("rule.matchSelector") || rows.contains("customEdit(rule).targets"))
    }

    @Test fun snapshotDefaultsToPixelsAndStartsCaptureBranchesWithoutWaitingForTheTree() {
        val dir = File("src/main/java/com/sheepskip/app")
        val page = dir.resolve("ui/pages/RulesPage.kt").readText()
        assertTrue(page.contains("startSnapshotLearning(c, includeImage = true)"))
        assertFalse(page.contains("ChoiceChip(\"控件定格\"") || page.contains("ChoiceChip(\"画面定格\""))
        val service = dir.resolve("SkipService.kt").readText()
            .substringAfter("private fun captureLearningFrame(").substringBefore("internal fun markedEvidenceAllowed(")
        assertTrue(service.indexOf("takeScreenshot(") in 0 until service.indexOf("captureMarkedPage("))
        assertTrue(service.contains("if (!session.includeImage || finished) return"))
        assertTrue(service.contains("::requestScreenshot"))
        val capture = dir.resolve("SkipService.kt").readText().substringAfter("internal fun captureMarkedPage(")
            .substringBefore("internal fun captureMarkedFrame(")
        assertTrue(capture.indexOf("if (onValidated != null)") > capture.indexOf("learningPageAllowed(targetApp, activity, packageName)"))
        assertTrue(service.contains("archive.attachScreenshot(saved, bytes)"))
        assertFalse(service.contains("dispatchGesture(") || service.contains("Settings.Secure.put"))
    }

    @Test fun learningCommitsBeforeCallbackAndOpensTheLocalEditorWithoutFullScreenOverlay() {
        val dir = File("src/main/java/com/sheepskip/app")
        val capture = dir.resolve("SkipService.kt").readText().substringAfter("internal fun captureMarkedPage(")
            .substringBefore("internal fun captureMarkedFrame(")
        val commit = capture.indexOf("LearningSnapshotStore(noBackupFilesDir).save(")
        assertTrue("No durable copy before main-thread handoff", commit > capture.indexOf("captureAiNodes(") &&
            commit < capture.indexOf("mainHandler.post { done(result) }"))
        val success = dir.resolve("ai/DirectMarkOverlay.kt").readText().substringAfter("result.fold(onSuccess = { frame ->")
            .substringBefore("showMarker(frame.tree)")
        assertTrue(success.substringAfter("if (learningMode) {").contains("return@captureMarkedFrame"))
        assertTrue(success.contains("open_learning_snapshot"))
        val editor = dir.resolve("ui/pages/SavedLearningControls.kt").readText()
        assertTrue(editor.contains("decodeByteArray(") && editor.contains("canvas.drawBitmap(screenshot"))
        assertTrue(dir.resolve("ui/pages/RulesPage.kt").readText().contains("SavedLearningControls("))
    }

    @Test fun snapshotMetadataAndScrollPositionSurviveEditorNavigation() {
        val root = File("src/main/java/com/sheepskip/app")
        val main = root.resolve("MainActivity.kt").readText()
        val parent = main.substringBefore("AnimatedContent(")
        assertTrue(parent.contains("val learningList = rememberLazyListState()"))
        assertTrue(parent.contains("val snapshotList = remember {") && main.contains("snapshotList = snapshotList"))
        val controls = root.resolve("ui/pages/SavedLearningControls.kt").readText()
        assertTrue(controls.contains("list.entries(revision)") && controls.contains("list.refresh(revision)"))
        assertTrue(controls.contains("ready && frames.isEmpty()"))
    }

    @Test fun consecutiveSnapshotIntentsDoNotReuseTheFirstEditor() {
        val main = File("src/main/java/com/sheepskip/app/MainActivity.kt").readText()
        val first = MainDestination(null, false, 13, 101L)
        val second = first.copy(snapshotAt = 102L)
        assertNotEquals(first, second)
        assertEquals(101L, first.snapshotAt)
        assertEquals(102L, second.snapshotAt)
        val editor = main.substringAfter("else if (extraPage == 13)").substringBefore("else if (extraPage == 12)")
        assertFalse(editor.contains("remember { snapshotAt }"))
        assertTrue(main.contains("snapshotAt = snapshotAt") && main.contains("(detail, splashLabels, extraPage, savedAt, manualPkg)"))
        assertTrue(editor.contains("isCurrent = snapshotAt == savedAt"))
        assertTrue(editor.contains("if (snapshotAt != savedAt) return@"))
    }

    @Test fun committedLearningPairDoesNotRecheckTheLivePageAndPngFailureKeepsNodes() {
        val service = File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
            .substringAfter("private fun captureLearningFrame(").substringBefore("internal fun markedEvidenceAllowed(")
        val detachedCallback = service.substringAfter("savedAt, ::requestScreenshot)").substringBefore("}, onFailure = {")
        assertTrue(detachedCallback.contains("page = it") && detachedCallback.contains("complete()"))
        assertFalse(detachedCallback.contains("directMarkPageGeneration") || detachedCallback.contains("bitmap?.recycle()"))
        val imageCommit = service.substringAfter("var imageSaved = false").substringBefore("val explanation")
        assertTrue(imageCommit.contains("owned != null && tree.complete"))
        assertTrue(imageCommit.contains("runCatching {") && imageCommit.contains("imageReason = \"save_failed\""))
        assertTrue(imageCommit.contains("check(archive.load(savedAt) == saved)"))
        assertTrue(service.contains("if (!finished && !imageReady)"))
        val completion = service.substringAfter("fun complete()")
        assertTrue(completion.indexOf("finished = true") < completion.indexOf("session.endRead()"))
        val nodes = File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
            .substringAfter("internal fun captureMarkedPage(").substringBefore("internal fun captureMarkedFrame(")
        assertTrue(nodes.contains("if (onValidated == null) learningWindow?.endRead()"))
    }

    @Test fun snapshotEditorUsesTheSharedPageAndKeepsActionsOutsideTheWeightedPicture() {
        val root = File("src/main/java/com/sheepskip/app")
        val editor = root.resolve("ui/pages/SavedLearningControls.kt").readText()
        assertTrue(editor.contains("SubpageHeader(\"快照选点\", onClose, scroll"))
        assertTrue(editor.contains("SubpageIntro("))
        assertTrue(editor.contains("LazyColumn(Modifier.weight(1f).fillMaxWidth()"))
        assertTrue(editor.contains("fillMaxWidth(.92f)") && editor.contains("aspectRatio(frame.width.toFloat()/frame.height)"))
        assertFalse(editor.contains("height(pictureHeight)"))
        assertTrue(editor.contains("CustomRuleFields(original, checkNotNull(edit), !saving)"))
        assertTrue(editor.contains("保存的快照可以点击对应按钮，确认下面智能生成的规则内容、自定义延时、执行动作等操作是否正确。"))
        val snapshotEditor = editor.substringAfter("private fun SnapshotEditor(")
        assertTrue(snapshotEditor.indexOf("// 固定在滚动内容之外") < snapshotEditor.indexOf("else \"确认保存\""))
        assertFalse(editor.contains("保存草稿"))
        assertTrue(editor.indexOf("layer.verify(id, edited)") in 0 until editor.indexOf("store.saveSnapshotRule(edited.copy(appName = name), mode, expected)"))
        assertTrue(editor.contains("validation?.isSuccess == true"))
        assertTrue(editor.contains("validation = withContext(Dispatchers.Default)"))
        assertTrue(editor.contains("LaunchedEffect(frame, picked, original, edit)"))
        assertTrue(editor.contains("frame.verify(target.first, changed)"))
        assertFalse(editor.contains("archive.verifyWindow(saved, windowIndex, id, candidate"))
        assertTrue(editor.contains("navigationBarsPadding().imePadding()"))
        assertFalse(editor.contains("SecureFlagPolicy") || editor.contains("DialogProperties") || editor.contains("    Dialog("))
        val main = root.resolve("MainActivity.kt").readText()
        assertTrue(main.contains("SnapshotLearningPage("))
        assertTrue(main.contains("onOpenSnapshot = { snapshotAt = it }"))
        val page = root.resolve("ui/pages/RulesPage.kt").readText()
        assertTrue(page.contains("LSSwitch(checked = marking"))
        assertTrue(page.contains("if (!enabled) service?.stopDirectMark()"))
        assertFalse(page.contains("学习 · 规则推荐") || page.contains("items(learned.size)"))
        assertTrue(page.indexOf("SectionHeader(\"本机快照\"") > page.indexOf("SectionHeader(\"规则草稿\""))
        for (name in listOf("SavedLearningControls", "CustomRulesPage")) {
            val source = root.resolve("ui/pages/$name.kt").readText()
            assertTrue(source.contains("Icons.Outlined.Delete"))
            assertTrue(source.contains(".padding(11.dp), tint = c.textTertiary"))
        }
    }

    @Test fun snapshotImageLoaderIsReachableWithoutTappingAndKeepsNativeVerification() {
        val editor = File("src/main/java/com/sheepskip/app/ui/pages/SavedLearningControls.kt").readText()
        val fixed = editor.substringAfter("// 固定在滚动内容之外")
        assertFalse(fixed.contains("OutlinePill("))
        assertFalse(fixed.contains("分享快照"))
        assertEquals(2, Regex("""Button\(enabled""").findAll(fixed).count())
        assertTrue(fixed.contains("if (anchor) loadImageMarker()"))
        assertTrue(editor.contains("SnapshotLearning.imageMarkers(frame.tree,target.first,frame.width,frame.height)"))
        assertTrue(editor.contains("choices.singleOrNull()?.takeIf { it.selector != null }"))
        assertTrue(editor.contains("LsAlertDialog(onDismissRequest = { imageChoices = null }"))
        assertTrue(editor.contains("candidate.selector != null && !selecting"))
        val model = File("src/main/java/com/sheepskip/app/engine/LearningSnapshotStore.kt").readText()
        val loader = model.substringAfter("fun withImageMarker(").substringBefore("companion object")
        assertTrue(loader.contains("SnapshotLearning.imageMarkers"))
        assertTrue(loader.contains("SnapshotLearning.verify(tree,targetId,updated)"))
        val modelSource = File("src/main/java/com/sheepskip/app/engine/SnapshotLearning.kt").readText()
        val hitTest = modelSource.substringAfter("fun pick(tree: AiSnapshot,").substringBefore("fun anchor(")
        assertTrue(hitTest.contains("ancestorContainers"))
        assertTrue(hitTest.contains("branchContainers"))
        assertTrue(hitTest.contains("outer.pid in ancestors(inner.id)"))
        assertFalse(hitTest.contains("sortedByDescending { it.attr.int(\"index\")"))
        assertFalse(modelSource.contains("structuralPath("))
        assertTrue(loader.contains("MarkedRegion(marker.targetSelector,guard,item.activity)"))
    }

    @Test fun snapshotListSharesSavedFilesDirectlyWithoutEditorButtonsOrExtraConsent() {
        val root = File("src/main/java/com/sheepskip/app")
        val source = root.resolve("ui/pages/SavedLearningControls.kt").readText()
        val list = source.substringAfter("internal fun SavedLearningControls(").substringBefore("private sealed interface SnapshotView")
        val editor = source.substringAfter("private fun SnapshotEditor(")
        assertTrue(list.contains("onShare = if (saved.recording) null else ({ share(saved) })"))
        assertTrue(list.contains("if (!idle || sharing != null || saved.recording) return"))
        assertTrue(list.contains("archive.load(saved.savedAt)"))
        assertTrue(list.contains("archive.load(saved.savedAt) == snapshot"))
        assertTrue(list.contains("SnapshotShareFiles.write(context.cacheDir, snapshot"))
        assertTrue(list.contains("includeScreenshot = snapshot.screenshotPng != null"))
        assertTrue(list.contains("withContext(Dispatchers.IO)"))
        assertTrue(list.contains("if (currentIdle)"))
        assertTrue(list.contains("FileProvider.getUriForFile"))
        assertTrue(list.contains("Intent.ACTION_SEND"))
        assertTrue(list.contains("Intent.EXTRA_STREAM"))
        assertTrue(list.contains("ClipData.newRawUri"))
        assertTrue(list.contains("FLAG_GRANT_READ_URI_PERMISSION"))
        assertFalse(list.contains("FLAG_GRANT_WRITE_URI_PERMISSION") || list.contains("startRecording"))
        assertFalse(list.contains("validation?.isSuccess") || list.contains("SnapshotLearning.verify"))
        assertFalse(source.contains("shareDialog") || source.contains("shareScreenshot"))
        assertFalse(source.contains("分享快照？") || source.contains("继续分享"))
        assertFalse(editor.contains("分享快照") || editor.contains("SnapshotShareFiles"))
        val paths = File("src/main/res/xml/file_paths.xml").readText()
        assertTrue(paths.contains("<cache-path name=\"snapshot_shares\" path=\"snapshot-shares/\" />"))
        assertFalse(paths.contains("<root-path") || paths.contains("path=\".\""))
    }

    @Test fun snapshotCardAlignsIconMarginsWithoutShrinkingDeleteTouchTarget() {
        val source = File("src/main/java/com/sheepskip/app/ui/pages/SavedLearningControls.kt").readText()
        val card = source.substringAfter("internal fun LearningCard(").substringBefore("internal fun SavedLearningControls(")
        assertTrue(card.contains("LSCard(padding = 0.dp)"))
        assertTrue(card.contains("start = LsSpace.card, end = LsSpace.card - 11.dp"))
        assertTrue(card.contains("Icons.Outlined.Share, \"分享快照\""))
        assertTrue(card.contains("Icons.Outlined.Delete, deleteLabel, Modifier.size(44.dp)"))
        assertTrue(card.contains(".clickable(enabled = enabled, onClick = onDelete).padding(11.dp)"))
    }

    @Test fun snapshotEditorHighlightsTheNextActionAndAlignsNodeCountWithPictureTitle() {
        val editor = File("src/main/java/com/sheepskip/app/ui/pages/SavedLearningControls.kt").readText()
            .substringAfter("private fun SnapshotEditor(").substringBefore("private fun ControlsCanvas(")
        assertTrue(editor.contains("val canChooseMarker = isCurrent && picked != null && !saving && !selecting"))
        assertTrue(editor.contains("picked?.second?.region?.evidence?.isBlank() == true"))
        assertTrue(editor.contains("original?.contextSelectors?.isEmpty() == true && validation?.isFailure == true"))
        assertTrue(editor.contains("val highlightMarker = canChooseMarker && restored == null && !anchor && missingMarker"))
        val save = editor.substringAfter("val canSave =").substringBefore("val missingMarker =")
        assertTrue(save.contains("!anchor && !saving && !selecting"))
        assertTrue(save.contains("validation?.isSuccess == true"))
        assertTrue(save.contains("restored == null || edit != original?.let(GkdRuleDocument::customEdit)"))
        assertTrue(editor.contains("Button(enabled = canChooseMarker"))
        assertTrue(editor.contains("Button(enabled = canSave"))
        assertTrue(editor.contains("if (highlightMarker) androidx.compose.foundation.BorderStroke(2.dp, c.accentText) else null"))
        assertTrue(editor.contains("if (canSave) androidx.compose.foundation.BorderStroke(2.dp, c.accentText) else null"))
        val title = editor.substringAfter("Text(if (screenshot == null)")
            .substringBefore("Spacer(Modifier.height(4.dp))")
        assertTrue(title.contains("已保存画面"))
        assertTrue(title.contains("Modifier.weight(1f)"))
        assertTrue(title.contains("个节点"))
        assertTrue(title.contains("maxLines = 1"))
        assertFalse(editor.substringAfter("// 由宽度决定高度").contains("个节点"))
    }

    @Test fun snapshotReopenRestoresNativeFieldsAndDoesNotSaveAgainUntilEdited() {
        val root = File("src/main/java/com/sheepskip/app")
        val source = root.resolve("ui/pages/SavedLearningControls.kt").readText()
        assertTrue(source.contains("SnapshotRuleRestore.restore(layer, store.nativeRuleSnapshot().models"))
        assertTrue(source.contains("restored?.rule ?: run"))
        assertTrue(source.contains("mutableStateOf(restored?.markerId)"))
        assertTrue(source.contains("store.changeCustomRule(previous, GkdRuleDocument.customEdit(edited))"))
        assertTrue(source.contains("edit != original?.let(GkdRuleDocument::customEdit)"))
        assertTrue(source.contains("\"已保存\" else \"确认保存\""))
        assertTrue(source.contains("val rulesByApp = learned.groupBy"))
        val page = root.resolve("ui/pages/RulesPage.kt").readText()
        assertTrue(page.contains("repo.localDocuments.collectAsState()"))
        assertTrue(page.contains("localDocument?.models.orEmpty().filter { it.source == RuleSource.LEARNED }"))
        val restore = root.resolve("engine/SnapshotRuleRestore.kt").readText()
        assertTrue(restore.contains("frame.verify(targetId, rule)"))
        assertFalse(restore.contains("saveSnapshot") || restore.contains("setRuleDisabled"))
    }

    @Test fun ruleCoverageEntryDoesNotClaimAutomaticLearning() {
        val source = File("src/main/java/com/sheepskip/app/ui/pages/RulesPage.kt").readText()
        assertTrue(source.contains("AddActionButton(\"规则覆盖应用\")"))
        assertTrue(source.contains("Text(\"规则覆盖应用\""))
        assertTrue(source.contains("控制应用总开关（也影响自定义规则），不会自动学习或生成规则"))
        assertFalse(source.contains("通过规则库学习"))
        assertTrue(source.contains("settings.setAppEnabled(e.pkg, it)"))
    }

    @Test fun floatingControlsShareTheSameSurface() {
        val dir = File("src/main/java/com/sheepskip/app")
        for (path in listOf("LearningControlOverlay.kt", "data/LogControlOverlay.kt", "ai/DirectMarkOverlay.kt")) {
            val source = dir.resolve(path).readText()
            assertTrue(path, source.contains("recordingSurface("))
            assertFalse(source.contains("heroEnd") || source.contains("heroMid"))
        }
    }

    @Test fun topGlassFollowsPositionIncludingReverseScrollAndRestoration() {
        fun alpha(index: Int, offset: Int) = topGlassAlpha(index, offset, 60f)
        assertEquals(0f, alpha(0, 0), 0f)
        assertEquals(.5f, alpha(0, 30), .001f)
        assertEquals(1f, alpha(0, 60), 0f)
        // 首项离屏后，反向滚动跨过多个列表项，局部 offset 会多次归零。
        for ((index, offset) in listOf(15 to 0, 12 to 0, 2 to 6, 1 to 0, 0 to 90)) {
            assertEquals(1f, alpha(index, offset), 0f)
        }
        assertEquals(1f, alpha(0, 1800 - 400), 0f)
        assertTrue((0 until 60).all { alpha(0, it) < alpha(0, it + 1) })
        assertEquals(alpha(0, 30), topGlassAlpha(0, 60, 120f), .001f)
    }

    @Test fun headerTintFadesAcrossTheWholeBarIndependentlyOfBlur() {
        val ui = File("src/main/java/com/sheepskip/app/ui")
        val header = ui.resolve("CollapsingHeader.kt").readText()
        val tint = header.substringAfter("if (blur) Brush.verticalGradient(").substringBefore(") else Brush")
        val stops = listOf("fill.alpha * .90f", "fill.alpha * .65f", "fill.alpha * .30f", "1f to fill.copy(alpha = 0f)")
        assertTrue(stops.map { tint.indexOf(it) }.zipWithNext().all { (a, b) -> a >= 0 && b > a })
        assertTrue(header.contains("fadeStart to Color.Black") && header.contains("fadeStart to fill"))
    }

    @Test fun searchTracksItsSlotAndStopsAtTheCompactTitle() {
        // LazyColumn 的 item.offset 不含顶部 contentPadding。
        fun position(slot: Int?, top: Int = 160) = com.sheepskip.app.ui.pages.pinnedSearchY(slot, 115, top)
        assertEquals(284, position(169))
        assertEquals(161, position(46))
        assertEquals(160, position(45))
        assertEquals(160, position(-30))
        assertEquals(160, position(null))
        assertEquals(190, position(46, 190))
        assertEquals((160..284).toList(), (45..169).map { position(it) })
    }

    @Test fun appsSearchIsOneInputAboveTheSharedGlass() {
        val root = File("src/main/java/com/sheepskip/app")
        val page = root.resolve("ui/pages/AppsPage.kt").readText().substringAfter("fun AppsPage(").substringBefore("private fun AppRow(")
        assertEquals(1, Regex("AppSearchArea\\(").findAll(page).count())
        assertFalse(page.contains("searchScrolledAway") || page.contains("108.dp"))
        assertTrue(page.indexOf(".compatHazeSource(contentHaze)") in 0 until page.indexOf("CollapsingTitle("))
        assertTrue(page.indexOf("CollapsingTitle(") < page.indexOf("AppSearchArea("))
        assertTrue(page.contains("pinnedHeight = ") && page.contains(".onSizeChanged"))
        assertTrue(root.resolve("MainActivity.kt").readText().contains("if (mainPage && !appsTab)"))
    }

    @Test fun singleTitleStaysOutsideBlurAndSubpagesUseTheirOwnScroll() {
        val root = File("src/main/java/com/sheepskip/app")
        val header = root.resolve("ui/CollapsingHeader.kt").readText()
        assertTrue(header.indexOf(".hazeBlur(") in 0 until header.indexOf("Text(title,"))
        assertTrue(header.contains("state.progress(travel.toPx())"))
        assertTrue(header.contains("LocalBlurEnabled.current"))
        assertFalse(header.contains("onPreScroll") || header.contains("InfiniteTransition"))
        val main = root.resolve("MainActivity.kt").readText()
        assertTrue(main.contains("CollapsingTitle(") && !main.contains("onPreScroll("))
        for (page in listOf("FaqPage", "StatementPage", "AppDetailPage", "PrivilegePage", "AppsPage",
            "ReleaseNotesPage", "SplashLabelsPage", "DiagnosticsPage", "AiRuleAssistantDialog", "DirectMarkCard")) {
            val body = root.resolve("ui/pages/$page.kt").readText().substringAfter("SubpageHeader(", "")
            assertTrue(page, body.substringBefore('\n').contains("scroll"))
            assertTrue(page, body.contains("verticalScroll(scroll)") || body.contains("state = scroll"))
            assertTrue(page, body.contains("top = top"))
        }
    }

    @Test fun mainHeadersShareOneGapWithoutAnExtraHomeSpacer() {
        val ui = File("src/main/java/com/sheepskip/app/ui")
        val header = ui.resolve("Components.kt").readText().substringAfter("fun PageHeader(")
        assertTrue(header.contains("bottom = LsSpace.headerAfter - itemGap"))
        for (page in listOf("Home", "About", "Apps", "Rules", "Records")) {
            val source = ui.resolve("pages/${page}Page.kt").readText()
            val after = source.substringAfter("PageHeader(\"")
            if (page == "Home" || page == "About") {
                assertFalse(after.substringBefore("GreenGradientCard").contains("Spacer("))
                if (page == "About") assertTrue(after.startsWith("个性设置更顺手\""))
            } else {
                val gap = if (page == "Rules") "LsSpace.rulesGap" else "LsSpace.listGap"
                assertTrue(source.contains(if (page == "Rules") "Arrangement.spacedBy(if (learningPage) LsSpace.card else LsSpace.rulesGap)" else "Arrangement.spacedBy($gap)"))
                assertTrue(after.substringBefore('\n').contains("itemGap = $gap"))
            }
        }
    }

    @Test fun sharedScopeKeepsAutomationRulesActiveAndOneSettingsEntry() {
        val source = File("src/main/java/com/sheepskip/app/priv/ScopedServiceController.kt").readText()
        val reconcile = source.substringAfter("private suspend fun reconcile(ticket: Long)").substringBefore("private suspend fun suspendCurrent")
        assertTrue(reconcile.indexOf("if (AutomationRuntime.isSelected(context))") < reconcile.indexOf("val configured ="))
        assertFalse(source.contains("AutomationRuntime.stop("))
        assertTrue(source.contains("!AutomationRuntime.isSelected(context) && state(context)"))
        val page = File("src/main/java/com/sheepskip/app/ui/pages/AppsPage.kt").readText()
        assertTrue(page.contains("settings.setServiceScopeApp(pkg, next)"))
        assertTrue(page.contains("settings.serviceScopeApps()"))
        assertTrue(page.contains("自动化规则继续运行"))
        val about = File("src/main/java/com/sheepskip/app/ui/pages/AboutPage.kt").readText()
        assertTrue(about.contains("title = if (automationMode) \"暂停伴生\" else \"局部关闭\""))
        assertFalse(about.contains("SettingRow(title = \"暂停伴生\""))
    }

    @Test fun compactNotificationUsesSharedAppSwitchAndNeverWeeklyMonthlyText() {
        val service = File("src/main/java/com/sheepskip/app/KeepAliveService.kt").readText()
        assertTrue(service.contains("今日跳过"))
        assertTrue(service.contains("已启用"))
        assertTrue(service.contains("settings.isAppSwitchOn(it)"))
        assertTrue(service.contains("private var installedPackages: Set<String>? = null"))
        assertTrue(service.contains("preferences.unregisterOnSharedPreferenceChangeListener"))
        assertTrue(service.contains("main.post { refreshNotificationForPreference(key, { appCountDirty = true }, ::queueStats) }"))
        assertFalse(service.contains(".notificationText()"))
        assertFalse(service.contains("本周"))
        assertFalse(service.contains("本月"))
        val page = File("src/main/java/com/sheepskip/app/ui/pages/AppsPage.kt").readText()
        assertTrue(page.contains("fun appSwitchOn(app: AppEntry): Boolean = settings.isAppSwitchOn(app.pkg)"))
    }

    @Test fun logDescriptionStatesSpecificRedactionWithoutClaimingCompleteRedaction() {
        val about = File("src/main/java/com/sheepskip/app/ui/pages/AboutPage.kt").readText()
        val log = File("src/main/java/com/sheepskip/app/data/RunLog.kt").readText()
        assertTrue(about.contains("onClick = onOpenDiagnostics"))
        val page = File("src/main/java/com/sheepskip/app/ui/pages/DiagnosticsPage.kt").readText()
        assertTrue(page.contains("包含已读界面文字，分享前请自行检查"))
        assertFalse(about.contains("隐私已脱敏"))
        assertTrue(about.contains("SectionHeader(\"日志\")"))
        assertFalse(about.contains("SectionHeader(\"运行日志\")"))
        assertFalse(about.contains("学习与测试版本"))
        assertTrue(about.contains("LsSpace.navClearance"))
        assertFalse(about.contains("日志完全脱敏"))
        assertTrue(log.contains("旧文本格式仅按已知字段脱敏"))
        assertTrue(log.contains("matchFields.replace(s)"))
        assertTrue(log.contains("labelField.replace(s,"))
    }

    @Test fun permissionReminderHasRequestedTextFaqRouteAndBackDismissal() {
        val home = File("src/main/java/com/sheepskip/app/ui/pages/HomePage.kt").readText()
        for (text in listOf("请确保如下权限完整", "1、解除权限限制", "2、完全允许后台和自启动",
            "3、开启羊跳跳无障碍服务", "详细使用说明，可前往常见问题自查", "前往常见问题", "开启无障碍")) {
            assertTrue("Missing $text", home.contains(text))
        }
        assertFalse(home.contains("还差这些设置："))
        assertFalse(home.contains("返回后，状态会自动更新。"))
        assertTrue(home.contains("BackHandler(enabled = showPermDialog && missingPerms.isNotEmpty())"))
        assertTrue(home.contains("onOpenFaq()"))
        val panel = home.substringAfter("if (showPermDialog && missingPerms.isNotEmpty()) {")
            .substringBefore("/** 修改跳过提示语 */")
        assertTrue(panel.contains("openAccessibilitySettings(context)"))
        assertFalse(panel.contains("requestBatteryWhitelist(context)"))
        val main = File("src/main/java/com/sheepskip/app/MainActivity.kt").readText()
        assertTrue(main.contains("onOpenFaq = { showHomeFaq = true }"))
        assertTrue(main.contains("!showHomeFaq"))
        assertTrue(main.contains("FaqPage(onBack = { showHomeFaq = false })"))
    }

    @Test fun onlyConfirmedMissingAccessibilityShowsHomePrompt() {
        for (authorized in listOf(true, false, null)) for (bound in listOf(true, false)) {
            fun missing(auto: Boolean, silent: Boolean) = com.sheepskip.app.ui.pages.homeMissingPermissions(
                auto, authorized, bound, silent).isNotEmpty()
            assertFalse(missing(true, false))
            assertFalse(missing(false, true))
            assertEquals(authorized == false && !bound, missing(false, false))
        }
    }

    @Test fun mondayWeekKeysHandleYearAndMonthBoundaries() {
        val zone = TimeZone.getTimeZone("Asia/Shanghai")
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).apply { timeZone = zone }
        assertEquals("2026-12-07", skipPeriodKeys(format.parse("2026-12-13 23:59")!!.time, zone).week)
        assertEquals("2026-12-14", skipPeriodKeys(format.parse("2026-12-14 00:00")!!.time, zone).week)
        val jan = skipPeriodKeys(format.parse("2027-01-01 00:00")!!.time, zone)
        assertEquals("2026-12-28", jan.week)
        assertEquals("2027-01", jan.month)
    }
    @Test fun projectLinkUsesSystemDefaultThenChooserAndCopyFallback() {
        var opened = 0
        var chooser = 0
        var failed = 0
        launchExternalLink({ opened++ }, { chooser++ }, { failed++ })
        assertEquals(1, opened)
        assertEquals(0, chooser)
        assertEquals(0, failed)

        launchExternalLink(
            { throw IllegalStateException("No default handler") }, { chooser++ }, { failed++ }
        )
        assertEquals(1, opened)
        assertEquals(1, chooser)
        assertEquals(0, failed)

        launchExternalLink(
            { throw IllegalStateException("No default handler") },
            { throw IllegalStateException("No chooser") },
            { failed++ }
        )
        assertEquals(1, opened)
        assertEquals(1, chooser)
        assertEquals(1, failed)

        val about = File("src/main/java/com/sheepskip/app/ui/pages/AboutPage.kt").readText()
        assertTrue(about.contains("title = \"本项目Github源码\""))
        assertTrue(about.contains("Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))"))
        assertTrue(about.contains("Intent.createChooser(intent, \"使用浏览器打开\")"))
        assertFalse(about.contains("CATEGORY_APP_BROWSER"))
        assertFalse(about.contains("resolveActivity(context.packageManager)"))
        assertTrue(about.contains("无法打开链接，地址已复制"))
    }

    @Test fun statementPagesKeepLicensesAndSharedNavigation() {
        val about = File("src/main/java/com/sheepskip/app/ui/pages/AboutPage.kt").readText()
        assertTrue(about.contains("title = \"本项目Github源码\""))
        assertFalse(about.contains("title = \"无障碍快捷键\""))
        assertFalse(about.contains("始终使用浅色界面"))
        assertTrue(about.contains("onOpenStatement(kind)"))
        assertTrue(about.indexOf("SectionHeader(\"常见问题\"") < about.indexOf("KeepAliveSettings(settings,"))
        assertTrue(about.indexOf("KeepAliveSettings(settings,") < about.indexOf("SectionHeader(\"外观\""))
        assertTrue(about.contains("subtitle = \"解锁更多权限，保活更稳定\""))
        val statement = File("src/main/java/com/sheepskip/app/ui/pages/StatementPage.kt").readText()
        assertTrue(statement.contains("SubpageHeader(title, onBack, scroll)"))
        assertTrue(statement.contains("SubpageIntro("))
        assertEquals(9, Regex("LicenseEntry\\(\\\"").findAll(statement).count())
        assertTrue(statement.contains("羊跳跳自2.1版本之后，在规则执行层直接内联了 GKD 规则引擎的相关源码"))
        assertTrue(statement.contains("license = OpenSourceLicense.AUXILIARY"))
        val asset = "open_source/Auxiliary-Rules.txt"
        assertTrue(about.contains(asset))
        val notices = File("src/main/assets", asset).readText()
        for (source in com.sheepskip.app.engine.AuxSourceModels.BUILTIN_SOURCES) {
            assertTrue(source.config.key, notices.contains("github.com/${source.config.attribution}/"))
        }
        assertTrue(notices.contains("尚未核实再分发许可"))
    }
    @Test fun measuredNavigationIncludesSystemBarsAcrossMainPages() {
        val root = File("src/main/java/com/sheepskip/app")
        val main = root.resolve("MainActivity.kt").readText()
        assertTrue(main.contains("LocalNavHeight provides navHeight"))
        assertTrue(main.indexOf(".onSizeChanged { navHeightPx = it.height }") in 0 until main.lastIndexOf(".navigationBarsPadding()"))
        assertTrue(root.resolve("ui/theme/LsSpace.kt").readText().contains("LocalNavHeight.current + card"))
        for (page in listOf("Home", "Apps", "Rules", "Records", "About")) {
            assertTrue(page, root.resolve("ui/pages/${page}Page.kt").readText().contains("LsSpace.navClearance"))
        }
    }

    @Test fun recordingEndsOnLostOwnershipAndNeverUsesAnEmptyTarget() {
        val root = File("src/main/java/com/sheepskip/app")
        val service = root.resolve("SkipService.kt").readText()
        val engine = root.resolve("engine/RuleEngine.kt").readText()
        for (reason in listOf("息屏", "服务断连")) assertTrue(service.contains("learning.cancel(\"$reason\")"))
        assertFalse(service.contains("learning.cancel(\"支付保护\")"))
        assertTrue(service.contains("generation == eventGeneration") && service.contains("connectionGeneration == connection"))
        assertTrue(engine.contains("pkg.isBlank() || settings.capturePkg != pkg"))
        assertTrue(engine.contains("src.isPassword || src.isEditable"))
        assertTrue(engine.contains("child.isPassword || child.isEditable"))
        assertTrue(engine.contains("event.eventTime < captureStartUptime"))
        assertTrue(engine.contains("learning?.ended(id, reason)"))
        assertFalse(root.resolve("data/Settings.kt").readText().contains("getBoolean(\"capture_enabled\""))
    }

    @Test fun emptyRecordingReturnsToRecordingInsteadOfSwitchingModes() {
        val root = File("src/main/java/com/sheepskip/app")
        val overlay = root.resolve("LearningControlOverlay.kt").readText()
        assertTrue(overlay.contains("text = \"▶ 重新录制\""))
        assertFalse(overlay.contains("captureCurrentPage") || overlay.contains("startSnapshotLearning("))
        assertTrue(overlay.contains("else -> start(this)"))
        assertTrue(overlay.contains("AppState.pendingLearns.value.none { it.batch == id }"))
        assertFalse(overlay.contains("dispatchGesture(") || overlay.contains("performGlobalAction("))
        val fields = root.resolve("ui/pages/CustomRulesPage.kt").readText()
        assertTrue(fields.contains("GkdRuleDocument.changeType(edit, original.skipType, type)"))
    }

    @Test fun stopBeforeTargetConfirmationDisarmsWithoutSavingAnEmptyBatch() {
        val overlay = File("src/main/java/com/sheepskip/app/LearningControlOverlay.kt").readText()
        assertFalse(overlay.contains("待命 · 取消") || overlay.contains("等待目标应用，点击取消"))
        assertTrue(overlay.contains("batch != 0L || owner.engine?.waitingForApp != null -> finish()"))
        val home = overlay.substringAfter("if (pkg == null) {").substringBefore("engine.waitingForApp = { target")
        assertTrue(home.contains("■ 停止") && home.contains("停止录制"))
        val stop = overlay.substringAfter("fun finish()").substringBefore("engine.finishCapture(id)")
        assertTrue(stop.contains("if (id == 0L)") && stop.contains("hide()") && stop.contains("未确认目标应用"))
        val hide = overlay.substringAfter("private fun hide()")
        assertTrue(hide.contains("clearProbe()") && hide.contains("main.removeCallbacks(expire)") &&
            hide.contains("owner.engine?.waitingForApp = null"))
    }

    @Test fun standbyRechecksAnonymousWindowRemovalAndDiscardsLateResults() {
        val root = File("src/main/java/com/sheepskip/app")
        val service = root.resolve("SkipService.kt").readText().substringAfter("if (e.waitingForApp != null && windowEvent")
            .substringBefore("e.enqueueNativeEvent(event, callbackId)")
        assertTrue(service.contains("WINDOWS_CHANGE_REMOVED") && service.contains("learning.windowChanged()"))
        assertFalse(service.contains("evPkg != null") || service.contains("rootInActiveWindow"))
        val overlay = root.resolve("LearningControlOverlay.kt").readText()
        val probe = overlay.substringAfter("fun windowChanged()").substringBefore("private fun start(")
        assertTrue(probe.contains("ticket == transition") && probe.contains("engine.waitingForApp === waiting"))
        assertTrue(probe.contains("if (!current()) return@resolveLearningTarget"))
        assertTrue(probe.contains("if (probe != null) return") && !probe.substringBefore("val ticket").contains("clearProbe()"))
        assertTrue(probe.indexOf("probe = null") > probe.indexOf("if (!current()) return@resolveLearningTarget"))
        val direct = overlay.substringAfter("private fun start(").substringBefore("private fun begin(")
        assertTrue(direct.contains("previous == null && target != null && !target.pageReady"))
        assertTrue(direct.contains("target?.requireReady(previous)") && direct.contains("previous != null && target == null"))
        assertTrue(probe.contains("!retry -> schedule(true)") && probe.contains("未录制 · 重试"))
        assertTrue(overlay.substringAfter("private fun hide()").contains("clearProbe()"))
        assertTrue(overlay.substringAfter("private fun begin(").substringBefore("fun finish()").contains("clearProbe()"))
        val target = root.resolve("engine/RuleEngine.kt").readText().substringAfter("internal fun captureTarget()")
            .substringBefore("@Volatile internal var waitingForApp")
        assertTrue(target.contains("window.root ?: service.rootInActiveWindow") && target.contains("RecordingWindow.select"))
        assertTrue(target.contains("snapshotActivity(pkg, id)") && target.contains("learningPageAllowed"))
        assertFalse(target.contains("getChild(") || target.contains("event.source"))
    }

    @Test fun desktopArmsUntilTheFirstAllowedConfirmedAppWithoutReadingItsTree() {
        val root = File("src/main/java/com/sheepskip/app")
        val engine = root.resolve("engine/RuleEngine.kt").readText()
        val overlay = root.resolve("LearningControlOverlay.kt").readText()
        val start = engine.substringAfter("internal fun captureTarget()").substringBefore("private var captureScene")
        assertTrue(start.contains("gkdHost.capturePackage(id)") && start.contains("if (isLauncher(pkg)) return null"))
        assertTrue(start.contains("rootInActiveWindow") && start.contains("check(root.windowId == id)"))
        assertFalse(start.contains("event.source"))
        assertTrue(start.contains("waitingForApp === waiting") && start.contains("gkdHost.captureActivity(pkg, windowId) == activity"))
        assertTrue(engine.contains("!settings.isWhitelisted(pkg)") && engine.contains("require(recordable(pkg))"))
        assertTrue(overlay.contains("engine.waitingForApp = { target") && overlay.contains("owner.engine?.waitingForApp = null"))
        assertTrue(overlay.contains("SkipType.SPLASH.key") && overlay.contains("owner.engine === engine && owner.learningAllowed()"))
    }

    @Test fun selfLearningIsExplicitRecordingWithConfirmationBeforeRulePersistence() {
        val page = File("src/main/java/com/sheepskip/app/ui/pages/RulesPage.kt").readText()
        val overlay = File("src/main/java/com/sheepskip/app/LearningControlOverlay.kt").readText()
        assertTrue(page.contains("LSSwitch(checked = marking"))
        assertFalse(page.contains("showLearningSetup") || page.contains("startCapture("))
        assertTrue(page.contains("CustomRuleFields(original, checkNotNull(edit), !saving)"))
        assertTrue(page.contains("GkdRuleDocument.changeCustom("))
        assertTrue(page.contains("saveRecording(latest, rule)"))
        assertTrue(page.indexOf("saveRecording(latest, rule)") < page.indexOf("store.removePending(cand)"))
        assertTrue(page.contains("val recording = remember(settings.revision.intValue) { settings.captureEnabled }"))
        assertTrue(page.contains("drafts.isNotEmpty() && !recording"))
        assertTrue(page.contains("pending.filter { it.batch == focusedBatch }.sortedBy { it.step }"))
        assertTrue(page.contains("rulesList.scrollToItem(0)") && !page.contains("totalItemsCount - tail"))
        assertTrue(page.contains("LearnedRuleFactory.fromRecording(cand)") && page.contains("enabled = !saving && original != null && edit != null"))
        assertTrue(page.contains("LaunchedEffect(review, recording)"))
        assertFalse(overlay.substringAfter("fun show(").substringBefore("private fun start(").contains("startCapture("))
        assertTrue(overlay.contains("owner.resolveLearningTarget") && overlay.contains("engine.startCapture(pkg)"))
        assertTrue(overlay.contains("if (button !== control) return@resolveLearningTarget"))
        assertTrue(overlay.contains("else if (control.isEnabled) control.performClick()"))
        val finish = overlay.substringAfter("fun finish()").substringBefore("private fun review(")
        assertTrue(finish.contains("engine.finishCapture(id)") && !finish.contains("reviewBatch = id"))
        assertFalse(finish.contains("cancel(\"用户停止\")"))
        val ended = overlay.substringAfter("fun ended(").substringBefore("private fun hide(")
        assertTrue(ended.indexOf("hide()") in 0 until ended.indexOf("review(id)"))
        assertTrue(ended.contains("reason == \"用户停止\" && owner.learningAllowed()"))
        assertTrue(overlay.contains("owner.startActivity(Intent(owner, MainActivity::class.java)"))
        assertTrue(page.contains("SectionHeader(\"规则草稿\"") && page.contains("本次未录到可识别的点击"))
        assertTrue(page.contains("Text(\"放弃草稿\")"))
        assertTrue(page.contains("else \"确认保存\""))
        assertTrue(page.contains("store.upsertLearnedRule(rule)"))
        assertTrue(page.indexOf("store.upsertLearnedRule(rule)") in 0 until page.indexOf("store.removePending(cand)"))
        val save = page.substringAfter("store.upsertLearnedRule(rule)").substringBefore("finally { saving = false }")
        assertTrue(save.indexOf("repo.localLearned()") in 0 until save.indexOf("store.removePending(cand)"))
        assertTrue(save.contains("settings.isRuleGroupEnabled(saved.pkg, saved)") && save.contains("settings.isWhitelisted(saved.pkg)"))
        assertTrue(save.contains("Toast.makeText(context, message,") && !save.contains("backupMsg ="))
        assertTrue(page.contains("ActionKind.BACK -> \"返回\""))
        assertTrue(page.contains("SubpageHeader(\"自定义规则\""))
        val customEntry = page.indexOf("SettingRow(\"自定义规则\"")
        val listEntry = page.indexOf("SettingRow(title = \"自定义名单\"")
        assertTrue(customEntry >= 0 && listEntry > customEntry)
        val custom = File("src/main/java/com/sheepskip/app/ui/pages/CustomRulesPage.kt").readText()
        assertTrue(custom.contains("page?.let(::label) ?: \"自定义名单\""))
        assertTrue(custom.contains("subpageTransition(targetState != null)") && custom.contains("groups[page]"))
        val main = File("src/main/java/com/sheepskip/app/MainActivity.kt").readText()
        assertTrue(main.contains("showLearning = true") && main.contains("learningPage = true"))
        assertTrue(main.contains("subpageTransition(") && main.contains("initialState.extraPage == 13 && targetState.extraPage == 12"))
        assertTrue(custom.contains("selectableGroup()") && custom.contains("ChoiceChip(label, resetMatch == key"))
        val reset = custom.substringAfter("ChoiceChip(label, resetMatch == key").substringBefore("Text(\"留空表示继承")
        assertTrue(reset.contains("Modifier.weight(1f), enabled = !saving)"))
        assertFalse(reset.contains("!original.learnedRegion"))
        assertFalse(reset.contains("heightIn("))
        val components = File("src/main/java/com/sheepskip/app/ui/Components.kt").readText()
        assertTrue(components.contains(".selectable(selected, enabled = enabled") && components.contains("Role.RadioButton"))
        assertTrue(main.contains("AddRulePage(manualPkg, detail?.name ?: manualPkg"))
        assertFalse(page.contains("2026-12-09：暂时隐藏学习模式录制"))
        val engine = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        assertTrue(engine.contains("settings.captureEnabled"))
        val store = File("src/main/java/com/sheepskip/app/data/Store.kt").readText()
        assertTrue(store.contains("o.optInt(\"step\", 0) <= 0 || o.optLong(\"batch\", 0L) <= 0L"))
        assertTrue(store.contains("if (legacy) runCatching { savePending(list) }"))
    }

    @Test fun missingPageNameDoesNotDisableSnapshotPickingOrRegionEditing() {
        val editor = File("src/main/java/com/sheepskip/app/ui/pages/SavedLearningControls.kt").readText()
            .substringAfter("private fun SnapshotEditor(")
        assertFalse(editor.contains("frame.tree.complete && frame.tree.activityId != null"))
        assertFalse(editor.contains("系统未提供页面名") || editor.contains("暂不能生成规则"))
        assertTrue(editor.contains("本次未能确认页面名，仍可选择控件或图片标识生成规则"))
        val region = File("src/main/java/com/sheepskip/app/engine/GkdRuleDocument.kt").readText()
            .substringAfter("if (current.learnedRegion)").substringBefore("val raw =")
        assertFalse(region.contains("!before.activityIds.isNullOrBlank()"))
        val engine = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
            .substringAfter("internal fun markedActivity(").substringBefore("private var captureScene")
        assertFalse(engine.contains("learning.rejection in setOf("))
    }

    @Test fun snapshotImageGuardAndContentCancellationAreWiredToLiveHost() {
        val root = File("src/main/java/com/sheepskip/app")
        val host = root.resolve("engine/GkdExecutionHost.kt").readText()
        val guard = host.substringAfter("if (model.position != null && model.source == RuleSource.LEARNED")
            .substringBefore("val action = rule.parameters.action")
        assertTrue(guard.contains("SnapshotTapPolicy.rejects(model"))
        assertTrue(guard.contains("snapshot_image_surface") && guard.contains("ActionResult(\"none\", false)"))
        val service = root.resolve("SkipService.kt").readText()
        val invalidation = service.substringAfter("val textRefresh = t == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED")
            .substringBefore("if (com.sheepskip.app.engine.GkdExecutionHost.READY_FOR_DEVICE")
        assertTrue(invalidation.contains("snapshotWindow?.ignoresContentRefresh(event.windowId, evPkg)"))
        assertTrue(invalidation.contains("snapshot.invalidated"))
        val capture = service.substringAfter("fun targetAllowed(): Boolean").substringBefore("val tree =")
        assertTrue(capture.contains("directMarkPageGeneration == generation"))
        assertTrue(capture.contains("connectionGeneration == connection"))
        assertTrue(capture.contains("snapshotWindow === learningWindow"))
    }

    @Test fun coordinateActionsUseTheSameNamesAsExecutionRecords() {
        assertEquals("坐标点击", com.sheepskip.app.ui.pages.ruleActionLabel(com.sheepskip.app.engine.ActionKind.CLICK_CENTER))
        assertEquals("坐标长按", com.sheepskip.app.ui.pages.ruleActionLabel(com.sheepskip.app.engine.ActionKind.LONG_CLICK_CENTER))
        val summary = File("src/main/java/com/sheepskip/app/ui/pages/CustomRulesPage.kt").readText()
            .substringAfter("val actionLabel = when (fields.action)").substringBefore("Text(\"动作：")
        assertTrue(summary.contains("\"clickCenter\" -> \"坐标点击\""))
        assertTrue(summary.contains("\"longClickCenter\" -> \"坐标长按\""))
        assertFalse(summary.contains("中心点击") || summary.contains("中心长按"))
    }

    @Test fun coordinateChoiceRemainsAvailableAndExplainsLiveTargetPosition() {
        val page = File("src/main/java/com/sheepskip/app/ui/pages/RulesPage.kt").readText()
        val choices = page.substringAfter("internal fun RuleActionChoices(").substringBefore("internal fun LearnedTapFields(")
        assertTrue(choices.contains("if (region) listOf(ActionKind.CLICK_CENTER, ActionKind.BACK)"))
        assertTrue(choices.contains("else listOf(ActionKind.CLICK, ActionKind.CLICK_NODE, ActionKind.CLICK_CENTER"))
        assertTrue(choices.contains("ChoiceChip(ruleActionLabel(action)"))
        assertTrue(choices.contains("坐标点击 / 坐标长按：默认触摸匹配控件的当前中心；有相对选点时按选点位置执行，不是固定屏幕坐标。"))
        val fields = File("src/main/java/com/sheepskip/app/ui/pages/CustomRulesPage.kt").readText()
            .substringAfter("internal fun CustomRuleFields(")
        assertTrue(fields.contains("ActionKind.CLICK_CENTER -> \"clickCenter\""))
        val snapshot = File("src/main/java/com/sheepskip/app/ui/pages/SavedLearningControls.kt").readText()
        assertTrue(snapshot.contains("CustomRuleFields(original, checkNotNull(edit), !saving)"))
    }

    @Test fun launcherRetainsBackgroundArtWithoutChangingNotificationIcon() {
        val res = File("src/main/res")
        val legacy = javax.imageio.ImageIO.read(File(res, "drawable-nodpi/yangtiaotiao_icon_legacy.png"))
        val adaptive = javax.imageio.ImageIO.read(File(res, "drawable-nodpi/yangtiaotiao_icon_foreground.png"))
        assertEquals(512, legacy.width); assertEquals(512, legacy.height)
        assertEquals(768, adaptive.width); assertEquals(768, adaptive.height)
        // The artwork remains pixel-identical away from the 5px rounded-edge extension.
        for (y in 8 until 504 step 8) for (x in 8 until 504 step 8) {
            if (x in 128..383 || y in 128..383)
                assertEquals(legacy.getRGB(x, y), adaptive.getRGB(x + 128, y + 128))
        }
        assertTrue(File(res, "mipmap-anydpi/ic_launcher.xml").readText().contains("@drawable/yangtiaotiao_icon_legacy"))
        assertTrue(File(res, "mipmap-anydpi-v26/ic_launcher.xml").readText().contains("@drawable/yangtiaotiao_icon_foreground"))
        assertTrue(File("src/main/java/com/sheepskip/app/KeepAliveService.kt").readText().contains(".setSmallIcon(R.drawable.ic_sheep_notification)"))
    }

    @Test fun statsNotificationCoalescesEventsWithoutPollingOrExtraPersistence() {
        val service = File("src/main/java/com/sheepskip/app/KeepAliveService.kt").readText()
        assertTrue(service.contains("main.postDelayed(updateStats, 1_500L)"))
        assertTrue(service.contains("if (!refreshQueued)"))
        assertTrue(service.contains("if (text != lastStatsText)"))
        assertTrue(service.contains("main.removeCallbacks(updateStats)"))
        assertFalse(service.contains("while (true)"))
        assertFalse(service.contains("TIME_TICK"))
        assertFalse(service.contains("putInt("))
        val recorder = File("src/main/java/com/sheepskip/app/engine/RuleActionRecorder.kt").readText()
        assertTrue(recorder.contains("settings.recordAdSkip(now)"))
        assertTrue(recorder.contains("KeepAliveService.refreshStats()"))
        assertFalse(recorder.contains("settings.todayCount +="))
    }
}
