package com.sheepskip.app.engine

import li.gkd.app.model.AppInfo
import li.gkd.app.rule.AppRule
import li.gkd.app.rule.GlobalRule
import li.gkd.app.rule.ResolvedAppGroup
import li.gkd.app.rule.ResolvedGlobalGroup
import li.gkd.app.rule.ResolvedRule
import li.gkd.app.rule.RuleRuntime
import li.gkd.app.rule.RuleSummary
import li.gkd.app.subscription.RawSubscription
import li.gkd.db.SubsItem

/** Content without matching demand may still carry unresolved foreground evidence. */
internal enum class GkdContentAdmission {
    IGNORE, CONFIRM, MATCH;

    companion object {
        fun decide(demand: Boolean?, foregroundConfirmed: Boolean, snapshotDemand: Boolean? = null): GkdContentAdmission =
            when (snapshotDemand ?: demand) {
                true -> MATCH
                false -> if (foregroundConfirmed) IGNORE else CONFIRM
                null -> CONFIRM
            }
    }
}

/** One definition graph per configuration, not per foreground package. */
internal class GkdExecutionCatalog(
    /**
     * 来源感知的原生定义。既兼容既有的 `List<RawSubscription>`（全部当作 sourceKey="main"），
     * 也接受 `List<RuleRepository.SourceSubscription>`（含辅助源）。
     * 主来源共享空槽位以保留 features 覆盖同名组的语义；辅助源按 sourceKey 分槽，槽内同名应用组按编号区分。
     */
    sources: List<Any>,
    metadata: List<Rule>,
    private val runtime: RuleRuntime,
    private val appInfo: (String) -> AppInfo?,
    private val enabled: (String, Rule) -> Boolean,
    private val nativeDocuments: List<GkdRuleDocument.Loaded> = emptyList(),
    private val globalSplashEnabledApps: Set<String> = emptySet(),
    private val customSplashLabels: Set<String> = emptySet(),
    private val launchableSystemApps: Set<String> = emptySet(),
) {
    private val supplementRules = java.util.Collections.newSetFromMap(
        java.util.IdentityHashMap<ResolvedRule, Boolean>())
    fun isSupplement(rule: ResolvedRule) = rule in supplementRules
    private data class AppEntry(val subscription: RawSubscription, val app: RawSubscription.RawApp,
        val group: RawSubscription.RawAppGroup, val sourceKey: String)
    private data class GlobalEntry(val subscription: RawSubscription, val group: RawSubscription.RawGlobalGroup,
        val sourceKey: String)
    /** 来源覆盖完成后，同名的不同编号仍是独立分组。 */
    private val apps = linkedMapOf<Triple<String, String, String>, AppEntry>()
    private val globals = linkedMapOf<Pair<String, String>, GlobalEntry>()
    private val documentIds = nativeDocuments.mapTo(hashSetOf()) { it.subscription.id }
    /** 模型索引首段加 sourceKey，防止两个来源 id 相同（如主 667 与用户自建 667）互相污染。 */
    private val modelIndex = (metadata.filter { it.nativeSubscriptionId !in documentIds } +
        nativeDocuments.flatMap { it.models }).filter { it.nativeScopeId != null }.groupBy {
        listOf(it.nativeSourceKey ?: "main", it.nativeSubscriptionId, it.pkg, it.groupKey, it.groupName, it.nativeRuleIndex)
    }
    private val diagnosticModels = modelIndex.values.flatten().groupBy { it.pkg }
    fun diagnosticModelsFor(pkg: String): List<Rule> = diagnosticModels[pkg].orEmpty()
    private val modelsByRule = java.util.IdentityHashMap<ResolvedRule, List<Rule>>()
    val identities = java.util.IdentityHashMap<ResolvedRule, Rule>()
    private val snapshotAlternatives = java.util.IdentityHashMap<ResolvedRule, String>()
    fun snapshotAlternative(rule: ResolvedRule): String? = snapshotAlternatives[rule]

    init {
        // 归一化：RawSubscription 视为 main；SourceSubscription 原样使用（含辅助源槽位）。
        val effectiveSources = sources.map { item ->
            when (item) {
                is RuleRepository.SourceSubscription -> item
                is RawSubscription -> RuleRepository.SourceSubscription("main", item)
                else -> throw IllegalArgumentException("Unsupported source type: ${item?.javaClass}")
            }
        }
        for (source in RuleRepository.resolvedSources(effectiveSources)) {
            val sub = source.subscription
            val slot = source.sourceKey
            for (app in sub.apps) for (group in app.groups) {
                val key = Triple(app.id, "${sub.id}:${group.key}", slot)
                apps.getOrPut(key) { AppEntry(sub, app, group, slot) }
            }
            for (group in sub.globalGroups)
                globals.getOrPut("${sub.id}:${group.key}" to slot) { GlobalEntry(sub, group, slot) }
        }
        // 品牌/本机：沿用 "<subId>:<groupKey>" 作为组名键，主来源空槽位不与之相撞。
        for (document in nativeDocuments) {
            val subscription = document.subscription
            for (app in subscription.apps) for (group in app.groups)
                apps[Triple(app.id, "${subscription.id}:${group.key}", "")] =
                    AppEntry(subscription, app, group, "main")
            for (group in subscription.globalGroups)
                globals["${subscription.id}:${group.key}" to ""] = GlobalEntry(subscription, group, "main")
        }
    }

    private fun identify(rule: ResolvedRule, sourceKey: String, subscription: RawSubscription, pkg: String,
        group: RawSubscription.RawGroupProps, index: Int) {
        val models = modelIndex[listOf(sourceKey, subscription.id, pkg, group.key, group.name, index)].orEmpty()
        modelsByRule[rule] = models
        models.firstOrNull()?.let {
            identities[rule] = it
            if (subscription.id == GkdRuleDocument.LOCAL_ID)
                GkdRuleDocument.snapshotKey(it)?.let { key -> snapshotAlternatives[rule] = key }
        }
        if (subscription.id == GkdRuleDocument.BUILTIN_ID) supplementRules.add(rule)
    }

    // 仅在建表时比较已通过版本和开关检查的规则。保留完整绑定，不能拆开有依赖的步骤。
    private fun preferLocal(rules: MutableList<AppRule>) {
        if (rules.none { isSupplement(it) }) return
        val locals = rules.filter { it.subsItem.id == GkdRuleDocument.LOCAL_ID }
        if (locals.isEmpty()) return
        val dependencies = rules.flatMapTo(hashSetOf()) { it.executionDependencies() }
        fun independent(rule: AppRule) = rule.parameters.preKeys.isEmpty() &&
            rule.executionDependencies().isEmpty() && rule !in dependencies
        rules.removeAll { builtin ->
            isSupplement(builtin) && locals.any { local ->
                val own = identities.getValue(local)
                val bundled = identities.getValue(builtin)
                // 提升为内置的快照保留原始 ID。其它独立规则按 GKD 生效定义比较。
                independent(local) && independent(builtin) &&
                    ((own.id == bundled.id && !own.id.startsWith("local:")) ||
                        (own.category == bundled.category && own.skipType == bundled.skipType && local.sameDefinition(builtin)))
            }
        }
    }

    private fun selected(pkg: String, rule: ResolvedRule): Boolean =
        modelsByRule[rule].orEmpty().let { models -> models.isNotEmpty() && models.all { model ->
            // Pause the main Moments recovery Back without removing its text or prerequisite binding.
            !(model.source == RuleSource.GKD && model.nativeSourceKey == null &&
                model.nativeSubscriptionId == 667L && pkg == "com.tencent.mm" && model.pkg == pkg &&
                model.groupKey == 0 && model.groupName == "分段广告-朋友圈广告" &&
                model.key == 100 && rule.parameters.action == "back") &&
                enabled(pkg, model)
        } }

    // The construction/binding order follows GKD RuleSummaryBuilder.build(groups, appInfo, runtime).
    // SheepSkip's existing group-name layer replacement and per-rule switches are UI adapters only.
    val definitions: RuleSummary by lazy {
        val appRules = linkedMapOf<String, MutableList<AppRule>>()
        val appGroups = linkedMapOf<String, MutableList<ResolvedAppGroup>>()
        val globalRules = arrayListOf<GlobalRule>()
        val globalGroups = arrayListOf<ResolvedGlobalGroup>()
        val installed = (apps.keys.map { it.first } + globals.values.flatMap { entry ->
            entry.group.apps.orEmpty().map { it.id } + entry.group.rules.flatMap { raw -> raw.apps.orEmpty().map { it.id } }
        } + launchableSystemApps).distinct().mapNotNull { pkg -> appInfo(pkg)?.let { pkg to it } }.toMap()
        // Scope keys are local to an app AND subscription. Global rules have a separate domain.
        val domains = linkedMapOf<Pair<RawSubscription, String?>,
            MutableMap<RawSubscription.RawGroupProps, List<ResolvedRule>>>()
        for ((key, entry) in apps) {
            val pkg = key.first
            if (!entry.group.valid) continue
            // Keep the same raw objects for resolution, indexing and shared action state.
            val limited = entry.sourceKey == "main" && entry.subscription.id == 667L && entry.group.key == 4 &&
                SplashTargetGuard.isBili(pkg) && entry.group.name == "功能类-自动[关闭]弹幕"
            // Only supply group defaults. Preserve the original rule identities and selectors.
            val effective = if (!limited) entry.group else entry.group.copy(actionMaximum = 1, resetMatch = "app")
            val group = ResolvedAppGroup(effective, entry.subscription, SubsItem(entry.subscription.id), null, entry.app, true)
            val rules = effective.rules.mapIndexedNotNull { index, raw ->
                AppRule(raw, group, installed[pkg], runtime).takeIf { it.enable }?.also { rule ->
                    identify(rule, entry.sourceKey, entry.subscription, pkg, entry.group, index)
                }
            }
            appGroups.getOrPut(pkg) { arrayListOf() }.add(group)
            appRules.getOrPut(pkg) { arrayListOf() }.addAll(rules.filter { selected(pkg, it) })
            // Non-selected prerequisites remain bound; disabling a first step must not
            // turn a successor into an unconditional action.
            domains.getOrPut(entry.subscription to pkg) { linkedMapOf() }[effective] = rules
        }
        for (entry in globals.values) {
            if (!entry.group.valid) continue
            val manualApps = if (GkdJson5Converter.ruleType(entry.group.name, "") == SkipType.SPLASH.key)
                globalSplashEnabledApps else emptySet()
            val config = manualApps.takeIf { it.isNotEmpty() }?.let { apps ->
                li.gkd.db.SubsGlobalGroupConfig(exclude = apps.sorted().joinToString("\n") { "!$it" })
            }
            // 667 特例护栏：仅主来源（sourceKey == "main"）可命中自定义开屏文案。
            val labelSelector = if (entry.sourceKey == "main" && entry.subscription.id == 667L &&
                entry.group.key == 0 &&
                GkdJson5Converter.ruleType(entry.group.name, "") == SkipType.SPLASH.key)
                GlobalSplashPolicy.customLabelSelector(customSplashLabels) else null
            // 扩展原规则本身的候选条件，共享同一配额/冷却/排除，不创建第二执行器。
            val effectiveGroup = if (labelSelector == null) entry.group else entry.group.copy(
                rules = entry.group.rules.mapIndexed { index, raw ->
                    if (index != 0) raw else if (raw.matches.isNullOrEmpty())
                        raw.copy(anyMatches = raw.anyMatches.orEmpty() + labelSelector)
                    else raw.copy(matches = raw.matches.dropLast(1) + "(${raw.matches.last()}) || ($labelSelector)")
                })
            // 辅助全局组不派生系统应用范围（AC-058）：defaultApps 恒为空，只在用户显式开启的包上生效。
            val defaultApps = if (entry.sourceKey == "main" &&
                GkdJson5Converter.ruleType(entry.group.name, "") == SkipType.SPLASH.key)
                launchableSystemApps.filter { pkg ->
                    GlobalSplashPolicy.defaultSystemAppAllowed(entry.group, pkg, true,
                        entry.subscription.globalGroupAppGroupNameDisableMap[entry.group.key].orEmpty())
                } else emptyList()
            // 仅派生运行时逐包范围；不改源文档，也不用 !app 覆盖订阅的页面/版本限制。
            val scopedGroup = if (defaultApps.isEmpty()) effectiveGroup else effectiveGroup.copy(
                apps = effectiveGroup.apps.orEmpty() + defaultApps.map {
                    RawSubscription.RawGlobalApp(it, null, null, null, null, null) })
            // 宿主默认与 manualApps 分离：只解除已知同名组让位，仍由原生核对逐包/页面/版本限制。
            val defaultSubscription = GlobalSplashPolicy.localDefaultSubscription(
                entry.subscription, entry.group, entry.sourceKey)
            val group = ResolvedGlobalGroup(scopedGroup, defaultSubscription, SubsItem(entry.subscription.id), config)
            val rules = scopedGroup.rules.mapIndexed { index, raw ->
                GlobalRule(raw, group, installed, runtime).also { rule ->
                    identify(rule, entry.sourceKey, entry.subscription, "", entry.group, index)
                }
            }
            globalGroups.add(group)
            globalRules.addAll(rules.filter { identities.containsKey(it) })
            domains.getOrPut(entry.subscription to null) { linkedMapOf() }[scopedGroup] = rules
        }
        for (domain in domains.values) domain.values.flatten().forEach { it.bindGroupRules(domain) }
        appRules.values.forEach(::preferLocal)
        RuleSummary(globalRules = globalRules, globalGroups = globalGroups,
            appIdToRules = appRules, appIdToGroups = appGroups.mapValues { (_, groups) -> groups.map { it.group } },
            appIdToAllGroups = appGroups)
    }

    fun tier(snapshot: li.gkd.app.matching.ForegroundRuleSnapshot, extra: Boolean): li.gkd.app.matching.ForegroundRuleSnapshot =
        li.gkd.app.matching.ForegroundRuleSnapshot(snapshot.topActivity, snapshot.blockMatch,
            snapshot.ruleSummary.copy(
                globalRules = snapshot.ruleSummary.globalRules.filter { isSupplement(it) == extra },
                appIdToRules = mapOf(snapshot.topActivity.appId to snapshot.appRules.filter { isSupplement(it) == extra })))

    /** Uses the execution graph, not a second rule list; runtime cooldown/preKeys are not switches. */
    fun hasMatchDemand(pkg: String, activity: String? = null): Boolean =
        definitions.appIdToRules[pkg].orEmpty().any { it.matchActivity(pkg, activity) } ||
            definitions.globalRules.any { selected(pkg, it) && it.matchActivity(pkg, activity) }

    fun summary(pkg: String): RuleSummary {
        val all = definitions
        // Global switches are package-specific, but their native state and scope are not rebuilt.
        return RuleSummary(globalRules = all.globalRules.filter { selected(pkg, it) },
            globalGroups = all.globalGroups, appIdToRules = all.appIdToRules,
            appIdToGroups = all.appIdToGroups, appIdToAllGroups = all.appIdToAllGroups)
    }
}
