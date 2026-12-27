package com.sheepskip.app.ui.pages

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.automirrored.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.widget.Toast
import com.sheepskip.app.SkipService
import com.sheepskip.app.data.AppState
import com.sheepskip.app.data.RunLog
import com.sheepskip.app.data.Settings
import com.sheepskip.app.data.Store
import com.sheepskip.app.data.SkipHitStats
import com.sheepskip.app.data.hitStatsByType
import com.sheepskip.app.data.hitStatsByRule
import com.sheepskip.app.data.hitStatsByGroup
import com.sheepskip.app.engine.Rule
import com.sheepskip.app.engine.RuleEngine
import com.sheepskip.app.engine.RuleRepository
import com.sheepskip.app.engine.SkipType
import com.sheepskip.app.ui.*
import com.sheepskip.app.ui.theme.ls
import com.sheepskip.app.ui.theme.LsSpace
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import com.sheepskip.app.engine.GkdRuleDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 详情页大图标的**进程级缓存**。
 *
 * 为什么不直接每次 `getApplicationIcon`：每次点进详情页都会重新组合本页，
 * 解码一次大图标（跨进程取 Drawable + 栅格化）压在首帧上，实测"进入瞬间"
 * 99 分位 73ms / 10 次丢帧。挪到 IO 线程也不够 —— 解完回填那一下仍会整页重组，
 * 正好撞在 320ms 转场里，反而更差（实测 113ms）。
 *
 * 与列表页同一思路：解码结果按包名留在进程里，只解一次。之后每次进详情
 * 首帧直接从缓存取到位图，无异步、无回填、无重组。
 * 用 ConcurrentHashMap 而非 Compose state：详情页离开组合时 remember 会丢，
 * 但缓存要跨页面存活。上限 24 个，够覆盖常点开的应用。
 */
private object DetailIconCache {
    private val map = java.util.concurrent.ConcurrentHashMap<String, ImageBitmap>()
    fun get(pkg: String): ImageBitmap? = map[pkg]
    fun put(pkg: String, bmp: ImageBitmap) {
        // 上限 64 → 24：144px 位图每张约 80KB，64 张就是 5.3MB；
        // 详情页一次只显示一个图标，24 张足够覆盖来回翻的应用。
        if (map.size > 24) map.clear()
        map[pkg] = bmp
    }
}

/**
 * 应用详情页：总开关、独立全局开屏和专属类型开关。
 *
 * 无规则的项目、白名单和硬排除应用不可操作。总开关只暂停应用，保留类别与分组选择；
 * 有内容的类别仍可主动开启，并解除应用暂停。全局开屏与专属开屏分别保存选择。
 */
@Composable
fun AppDetailPage(
    pkg: String,
    appName: String,
    settings: Settings,
    repo: RuleRepository,
    onBack: () -> Unit,
    /**
     * 2.0 共享元素转场的作用域。
     *
     * 由 MainActivity 的 SharedTransitionLayout 提供。传进来是为了让
     * 应用图标能被列表那边「接住」—— 两边共用同一个 scope 和同一个 key，
     * 图标才会从列表位置飞到详情页头部，而不是两处各自画一份。
     */
    sharedScope: androidx.compose.animation.SharedTransitionScope? = null,
    /**
     * AnimatedContent 的作用域。sharedElement 需要它来标记元素的进出可见性。
     */
    animScope: androidx.compose.animation.AnimatedVisibilityScope? = null
) {
    val c = ls
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    SubscribeSettings(settings)
    // 自学习 / 自定义规则也要算进「这个应用支持什么」—— 开屏自动固化的规则就存在这里
    val learned by AppState.learnedRules.collectAsState()
    val userRules by AppState.userRules.collectAsState()
    val manualRules = remember(pkg, userRules) {
        userRules.filter { it.pkg == pkg && Store.isManualRule(it) }
    }
    val applicationContext = context.applicationContext
    val store = remember(applicationContext) { Store(applicationContext) }
    var pendingDelete by remember(pkg) { mutableStateOf<Rule?>(null) }
    var ruleQuery by rememberSaveable(pkg) { mutableStateOf("") }
    var searchOpen by rememberSaveable(pkg) { mutableStateOf(false) }
    val typeRevision by repo.typeRevision.collectAsState()
    val types = remember(
        pkg,
        typeRevision,
        settings.revision.intValue,
        settings.gkdSplash,
        settings.gkdPopup,
        settings.gkdInapp,
        settings.lttEnabled,
        learned,
        userRules
    ) {
        repo.typesFor(
            pkg,
            true, true, true, true,   // 大类开关已隐藏（2026-11-19），计数不再按分类开关过滤，有规则就数
            learned, userRules
        )
    }
    // 「这个应用在规则库里有没有任何规则」不看分类开关: 关掉全局弹窗规则不该让所有应用都变成灰色
    val hasAnyRule = remember(pkg, settings.revision.intValue, learned, userRules) {
        repo.hasAnyRule(pkg, learned, userRules)
    }
    /*
     * 白名单状态。
     *
     * 上面那个 remember 已经读了 settings.revision, 所以任何设置变更都会让本页重组,
     * 这里直接读当前值即可 (不需要再包一层 remember —— 包了反而会读到旧值)。
     */
    val whitelisted = settings.isWhitelisted(pkg)
    val defaultSystemWhitelist = repo.isDefaultWhitelistedSystemApp(pkg)
    /*
     * 这个应用已经有的「专属适配规则」(固化出来的)。
     *
     * 有规则就视为已适配 —— 用户看到的开关必须和文件里的实际情况一致,
     * 否则会出现"明明有一条规则在跑, 开关却显示没开"。
     */
    val adaptedRules = remember(pkg, userRules) {
        userRules.filter { it.pkg == pkg && it.note.startsWith("开屏自动固化") }
    }
    /*
     * 内置「全屏品牌广告」专属规则（rules_brand.json 里的非坐标特调规则）。
     * 它们跟应用一起发版，只读展示；与本机学习得到的 GKD 选择器规则一起计入条数，
     * 界面上不再提供清除入口（2026-11-09 按用户要求去掉）。
     */
    val builtInBrand = remember(pkg) {
        repo.gkdByApp[pkg].orEmpty().filter { it.groupName == RuleEngine.BRAND_GROUP }
    }
    val brandRuleCount = builtInBrand.size + adaptedRules.size
    val enabled = settings.isAppEnabled(pkg)
    val hasDedicatedSplash = repo.hasDedicatedSplashRule(pkg)
    val globalSplashRules = repo.globalSplashRulesFor(pkg)
    val hasGlobalSplash = globalSplashRules.isNotEmpty()
    /*
     * 大图标：命中 [DetailIconCache] 就直接画，没命中才在 IO 线程解一次并存进缓存。
     *
     * 原来 `remember(pkg) { getApplicationIcon(pkg) }` 每次进详情都在主线程同步解码，
     * 是"进入瞬间卡"的主因。这里解到 144px（详情页显示 52dp，足够锐利）；
     * 不复用 AppIconCache 的 72px 小图，放大到 52dp 会糊。
     */
    var icon by remember(pkg) { mutableStateOf(DetailIconCache.get(pkg)) }
    if (icon == null) {
        LaunchedEffect(pkg) {
            val loaded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val d = context.packageManager.getApplicationIcon(pkg)
                    val size = 144
                    val bmp = android.graphics.Bitmap.createBitmap(
                        size, size, android.graphics.Bitmap.Config.ARGB_8888
                    )
                    val cv = android.graphics.Canvas(bmp)
                    d.setBounds(0, 0, size, size)
                    d.draw(cv)
                    bmp.asImageBitmap()
                } catch (_: Exception) { null }
            }
            if (loaded != null) {
                DetailIconCache.put(pkg, loaded)
                icon = loaded
            }
        }
    }


    val scroll = rememberScrollState()
    SubpageHeader("$appName 规则", onBack, scroll, trailing = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (searchOpen) {
                OutlinedTextField(
                    value = ruleQuery,
                    onValueChange = { ruleQuery = it },
                    modifier = Modifier.width(190.dp).height(48.dp),
                    singleLine = true,
                    placeholder = { Text("搜索规则", fontSize = 12.sp) },
                    trailingIcon = null,
                    shape = RoundedCornerShape(18.dp)
                )
            }
            IconButton(onClick = {
                if (searchOpen) ruleQuery = ""
                searchOpen = !searchOpen
            }, modifier = Modifier.size(40.dp)) {
                Icon(if (searchOpen) Icons.Filled.Close else Icons.Filled.Search,
                    contentDescription = if (searchOpen) "关闭搜索并清空" else "搜索规则", tint = c.textPrimary)
            }
        }
    }) { top ->
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(scroll)
                .padding(top = top)
                .padding(horizontal = 16.dp)
        ) {
            Spacer(Modifier.height(20.dp))

            // 应用图标 + 总开关
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AppIconLarge(icon, appName, sharedScope, animScope, pkg)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(appName, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = c.textPrimary,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val appVersion = remember(pkg) {
                            runCatching { context.packageManager.getPackageInfo(pkg, 0).versionName }
                                .getOrNull().orEmpty()
                        }
                        if (appVersion.isNotBlank()) {
                            Spacer(Modifier.width(6.dp))
                            Text("v$appVersion", fontSize = 10.sp, color = c.textTertiary, maxLines = 1)
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(pkg, fontSize = 12.5.sp, color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (whitelisted) {
                    LSSwitch(checked = false, interactive = false, onCheckedChange = {})
                } else {
                    // 总开关只暂停此应用，不改类别和分组的持久选择。
                    LSSwitch(checked = enabled) { settings.setAppEnabled(pkg, it) }
                }
            }

            Spacer(Modifier.height(LsSpace.card))

            // 白名单优先于所有规则；系统默认免扫描与原生全局 scope 例外沿用仓库判定。
            LSCard {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "加入白名单",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = c.textPrimary
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            when {
                                defaultSystemWhitelist && whitelisted ->
                                    "系统应用默认加入白名单，不扫描界面、不执行规则、不学习；带有专属规则的应用例外。关闭此开关可移出白名单。"
                                defaultSystemWhitelist ->
                                    "已移出系统应用默认白名单，可按需启用现有规则；开启此开关可恢复免扫描。"
                                else ->
                                    "加入后不扫描界面、不执行规则、不学习，可随时移出。系统应用默认加入白名单，带有专属规则的应用例外。"
                            },
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            color = c.textSecondary
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    LSSwitch(checked = whitelisted) { settings.setWhitelisted(pkg, it) }
                }
            }

            Spacer(Modifier.height(LsSpace.card))

            if (manualRules.isNotEmpty()) {
                SectionHeader("自定义规则")
                Spacer(Modifier.height(LsSpace.groupAfter))
                manualRules.forEachIndexed { index, rule ->
                    if (index > 0) Spacer(Modifier.height(LsSpace.listGap))
                    LSCard(padding = LsSpace.listGap) {
                        Row(Modifier.fillMaxWidth().padding(start = LsSpace.listGap),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(customRuleTitle(rule.note.ifBlank { rule.matchSelector }),
                                modifier = Modifier.weight(1f), fontSize = 14.sp, lineHeight = 20.sp,
                                color = c.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            IconButton(onClick = { pendingDelete = rule }) {
                                Icon(Icons.Outlined.Delete,
                                    contentDescription = "删除自定义规则：${rule.note.ifBlank { rule.matchSelector }}",
                                    tint = c.textSecondary)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(LsSpace.card))
            }

            // 逐类型设置
            Row(
                Modifier.fillMaxWidth().padding(start = 4.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("跳过类型", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = c.textPrimary)
                Spacer(Modifier.weight(1f))
                if (settings.appEnabledOverride(pkg) != null) {
                    TextButton(
                        onClick = { settings.resetAppToDefault(pkg) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) { Text("恢复默认规则", color = c.accentText, fontSize = 14.sp, fontWeight = FontWeight.Medium) }
                }
            }
            // 一个应用什么广告都没有时, 先把结论说在卡片上面, 免得用户逐行去数「暂无」
            val allEmpty = !hasAnyRule
            if (whitelisted) {
                Text(
                    "已加入白名单，下面的类型开关暂时不参与运算。\n" +
                        "把上面的「加入白名单」关掉，就能恢复按类型跳过。",
                    fontSize = 12.sp,
                    color = c.textTertiary,
                    lineHeight = 18.sp,
                    modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
                )
            } else if (!enabled || !hasDedicatedSplash || allEmpty) {
                Text(
                    when {
                        settings.appEnabledOverride(pkg) == false -> "已手动暂停此应用，专属规则和全局兜底均不执行。"
                        settings.isDefaultDisabled(pkg) ->
                            "此应用默认未启用：界面里有较多「跳过 / 关闭」流程按钮，自动点击容易误触。需要时可在上方手动开启。"
                        hasGlobalSplash && !hasDedicatedSplash ->
                            "暂无专属开屏规则，可使用「开屏广告-全局」进行通用匹配。开启仅表示允许匹配，不代表已检测出广告。"
                        !hasDedicatedSplash -> "暂无专属开屏规则，当前应用也不在通用开屏规则的默认范围内。"
                        else -> "此应用的专属规则暂未启用。"
                    },
                    fontSize = 12.sp,
                    color = c.textTertiary,
                    lineHeight = 18.sp,
                    modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
                )
            }

            /*
             * 订阅规则细类（GKD 的分组），**按类型归组、嵌在类型行里展开**。
             *
             * 上面那一排是**粗分类**（开屏 / 全屏 / 局部…），订阅真正的粒度在分组上：
             * 同一个「功能类」底下可能有「自动领取红包」「自动查看原图」，
             * 有的该开有的不该开 —— 只按类型开关就分不出来。
             *
             * 交互（2026-11-17 按用户要求改版）：不再是页面底部单独一张「订阅规则细类」卡，
             * 而是点某个类型行（如「全屏广告」），它**正下方直接下推**展开该类型的分组；
             * 同一时刻只展开一个类型，再点一下收起。
             *   - 开关写的是 `disabled_groups`（组名），与引擎的过滤判据一致；
             *   - 组所属的**类型**开关关着时，组开关灰着（组开着也不生效）。
             */
            val groupRows = remember(pkg, userRules, settings.revision.intValue, typeRevision) {
                (repo.gkdByApp[pkg].orEmpty() + repo.auxByApp[pkg].orEmpty())
                    .filter { it.groupName.isNotEmpty() && !it.isHiddenSubscriptionGroup }
                    .groupBy { it.nativeSourceKey to it.groupName }
                    .map { (key, rs) ->
                        Triple(key.second, rs.first().groupDesc, rs)
                    }
                    .sortedBy { it.first }
            }
            fun setDisplayedGroup(name: String, rules: List<Rule>, on: Boolean) {
                val source = rules.first().nativeSourceKey
                if (source == null) settings.setGroupEnabled(pkg, name, on)
                else settings.setAuxGroupEnabled(pkg, source, name, on)
            }
            val auxiliaryNames = remember(settings.revision.intValue) {
                settings.runtimeAuxSources().associate { "aux:${it.config.key}" to it.config.name }
            }
            val customByType = remember(pkg, userRules, learned) {
                (userRules + learned).filter { it.pkg == pkg }.distinctBy { it.id }
                    .groupBy { SkipType.normalize(it.skipType).ifBlank { SkipType.OTHER.key } }
            }
            val groupsByType = remember(groupRows) {
                // 没带类型标记的组归进「其他」，保证不丢
                groupRows.groupBy {
                    it.third.first().skipType.ifEmpty { SkipType.OTHER.key }
                }
            }
            var expandedTypes by remember(pkg) { mutableStateOf<Set<String>>(emptySet()) }
            /*
             * 每个分组**最近一次命中**的时间（2026-11-22 用户要求「不要发现一个修一个」）。
             *
             * 规则库直接沿用 GKD，/app 改版后规则绑定的页面或控件可能已经变了 ——
             * 这类失效在界面上完全看不出来（开关是开的，就是不动作）。
             * 所有组别读取独立命中汇总，不从广告跳过明细倒推。
             * 广告和自动点击都显示最近命中/累计次数，便于判断规则是否生效。
             */
            val allHits by AppState.ruleHits.collectAsState()
            val typeStats = remember(pkg, allHits) { hitStatsByType(pkg, allHits) }
            val customStats = remember(pkg, allHits) { hitStatsByRule(pkg, allHits) }
            val groupStats = remember(pkg, allHits, groupRows) {
                hitStatsByGroup(pkg, allHits, repo.gkdByApp[pkg].orEmpty())
            }

            val auxiliaryGroupStats = remember(pkg, allHits, groupRows) {
                repo.auxByApp[pkg].orEmpty().groupBy { it.nativeSourceKey }.mapValues { (_, rules) ->
                    val ids = rules.mapTo(hashSetOf()) { it.id }
                    hitStatsByGroup(pkg, allHits.filter { it.ruleId in ids }, rules)
                }
            }

            LSHorizontalDivider()
            val globalSplashUsable = hasGlobalSplash && !whitelisted
            val globalSplashOn = settings.isGlobalSplashEnabled(pkg) &&
                globalSplashRules.any { settings.isRuleGroupEnabled(pkg, it) }
            Row(
                Modifier.fillMaxWidth().padding(start = 4.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "开屏广告-全局",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (globalSplashUsable) c.textPrimary else c.textTertiary
                    )
                    Text(
                        when {
                            !hasGlobalSplash -> "不在通用规则范围"
                            whitelisted -> "白名单中，不参与跳过"
                            settings.typeEnabledOverride(pkg, Settings.GLOBAL_SPLASH_TYPE) == false ->
                                "已手动关闭 · 可随时开启"
                            globalSplashOn && settings.typeEnabledOverride(pkg, Settings.GLOBAL_SPLASH_TYPE) == true ->
                                if (hasDedicatedSplash) "已手动开启 · 专属完整未命中时兜底"
                                else "已手动开启 · 通用开屏匹配"
                            settings.isTypeDefaultDisabled(pkg, Settings.GLOBAL_SPLASH_TYPE) ->
                                "默认未启用 · 共 ${globalSplashRules.size} 条规则，需要时可手动开启"
                            !repo.hasGlobalSplashRule(pkg) ->
                                "订阅默认关闭 · 可手动开启，聊天文字等场景可能误触"
                            hasDedicatedSplash -> "订阅默认开启 · 专属未命中时兜底"
                            else -> "共 ${globalSplashRules.size} 条规则 · 通用开屏匹配"
                        },
                        fontSize = 12.sp,
                        color = c.textSecondary
                    )
                    TypeHitHistory(typeStats[Settings.GLOBAL_SPLASH_TYPE])
                }
                Spacer(Modifier.width(10.dp))
                LSSwitch(
                    checked = globalSplashUsable && globalSplashOn,
                    interactive = globalSplashUsable,
                    onCheckedChange = { on ->
                        globalSplashRules.map { it.groupName }.distinct().forEach { name ->
                            settings.setGroupEnabled(pkg, name, on)
                        }
                        settings.setGlobalSplashEnabledFromAppDetail(pkg, on)
                    }
                )
            }
            LSHorizontalDivider()

                SkipType.entries.forEachIndexed { i, t ->
                    // 搜索按类型、子类别、规则备注和辅助源名称模糊匹配；命中后自动展开。
                    val tGroups = groupsByType[t.key].orEmpty()
                    val tCustom = customByType[t.key].orEmpty()
                    val queryLower = ruleQuery.trim().lowercase()
                    val matchesQuery = queryLower.isBlank() || t.label.lowercase().contains(queryLower) ||
                        tGroups.any { (name, desc, rules) ->
                            name.lowercase().contains(queryLower) || desc.lowercase().contains(queryLower) ||
                                rules.any { it.note.lowercase().contains(queryLower) || it.matchSelector.lowercase().contains(queryLower) }
                        } || tCustom.any { it.note.lowercase().contains(queryLower) || it.matchSelector.lowercase().contains(queryLower) }
                    if (!matchesQuery) return@forEachIndexed
                    // 这个类型底下挂了几个订阅分组, 行就可点下推展开
                    // 计数 = 该类别**总**规则数，不受开关影响（用户 2026-11-19 定）。
                    // typesFor 与分组各算一次，取较大者兜住「types 里漏掉分组规则」的情况。
                    val totalCount = maxOf(types[t.key] ?: 0, tGroups.sumOf { it.third.size } + tCustom.size)
                    val enabledCount = tGroups.sumOf { (_, _, rules) -> rules.count { settings.isRuleGroupEnabled(pkg, it) } } +
                        tCustom.count { !settings.isRuleDisabled(pkg, it.id) && settings.isRuleGroupEnabled(pkg, it) }
                    val count = totalCount
                    // 类型「有内容」= 有规则数，或有分组（分组里的规则也算这条类型的内容，
                    // 否则「更新提示」类型 0 条、但下面挂着「更新提示-以后再说」组时，
                    // 类型开关会灰着点不动 —— 用户没法单独开更新提示）
                    val hasContent = count > 0 || tGroups.isNotEmpty()
                    // 只要这个类型有内容、且不在白名单，开关就一直可点 ——
                    // 总闸关着时也要能点，用户开一个类别/子类就该联动把总闸打开
                    // （2026-11-23 录屏反馈：总开关关着时类别和子类都点不动，卡死了）。
                    val usable = hasContent && !whitelisted
                    val expandable = tGroups.isNotEmpty() || tCustom.isNotEmpty()
                    val tExpanded = ruleQuery.isNotBlank() && matchesQuery || t.key in expandedTypes
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        /*
                         * 展开点击只挂在**左侧文字区**（图标 + 标题 + 箭头）上，右侧开关独立
                         * （2026-11-23 录屏反馈：点类别开关会误触展开/收缩）。
                         * 之前 clickable 挂在整行上，手指落在 Switch 边缘会连带到行级点击。
                         */
                        Row(
                            Modifier
                                .weight(1f)
                                .then(
                                    if (expandable) Modifier.clickable {
                                        expandedTypes = if (t.key in expandedTypes) expandedTypes - t.key else expandedTypes + t.key
                                    } else Modifier
                                ),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val typeIcon = when (t) {
                                SkipType.SPLASH -> Icons.Outlined.PlayArrow
                                SkipType.TEEN -> Icons.Outlined.Park
                                SkipType.UPDATE -> Icons.Outlined.SystemUpdate
                                SkipType.REVIEW -> Icons.Outlined.StarBorder
                                SkipType.NOTIFY -> Icons.Outlined.NotificationsNone
                                SkipType.LOCATION -> Icons.Outlined.LocationOn
                                SkipType.PERMISSION -> Icons.Outlined.Lock
                                SkipType.LOCAL_AD -> Icons.AutoMirrored.Outlined.ViewList
                                SkipType.FULL_AD -> Icons.Outlined.Fullscreen
                                SkipType.SEGMENT_AD -> Icons.Outlined.ViewCarousel
                                SkipType.FEATURE -> Icons.Outlined.Tune
                                SkipType.OTHER -> Icons.Outlined.MoreHoriz
                            }
                            Icon(typeIcon, contentDescription = t.label,
                                tint = if (usable) c.accentText else c.textTertiary,
                                modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(t.label, fontSize = 15.sp, fontWeight = FontWeight.Medium,
                                        color = if (usable) c.textPrimary else c.textTertiary)
                                    Spacer(Modifier.width(LsSpace.listGap))
                                    if (hasContent) Text(
                                        if (whitelisted) "白名单" else "$enabledCount/$count",
                                        fontSize = 12.sp, color = c.accentText,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                                if (hasContent) TypeHitHistory(typeStats[t.key])
                            }
                        if (expandable) {
                            /*
                             * 展开指示（2026-11-20 用户反馈「三角标换一个显眼一点的箭头」）。
                             * 原来是 12sp 的字符 "▾"，在灰底上几乎看不见；
                             * 换成 18dp 的线条箭头（ChevronDown/Up），着色提一档到 textSecondary。
                             */
                            Icon(
                                if (tExpanded) Icons.Outlined.KeyboardArrowUp
                                else Icons.Outlined.KeyboardArrowDown,
                                contentDescription = if (tExpanded) "收起" else "展开",
                                tint = c.textSecondary,
                                modifier = Modifier
                                    .padding(horizontal = 4.dp)
                                    .size(20.dp)
                            )
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        if (usable) {
                            val typeOn = settings.isTypeEnabled(pkg, t.key) || tCustom.any {
                                !settings.isRuleDisabled(pkg, it.id) && settings.isRuleGroupEnabled(pkg, it)
                            }
                            LSSwitch(checked = typeOn) { on ->
                                if (on) {
                                    // 类别开关打开 => 一并打开底下所有子项分组（用户 2026-11-19 定）
                                    tGroups.forEach { (name, _, rules) ->
                                        // 类别批量开启不授权辅助功能和订阅标为慎用的默认关闭组。
                                        if (rules.first().nativeSourceKey == null && rules.none { it.defaultEnabled == false } &&
                                            rules.none { it.requiresDanmuConsent })
                                            setDisplayedGroup(name, rules, true)
                                    }
                                    settings.markGroupTypeInited(pkg, t.key)
                                } else {
                                    /*
                                     * 关类别 = 连同底下所有子项一起关（2026-11-23 用户要求）。
                                     * 之前只关类型开关、不动子项黑名单：再点任一子项时类型一开，
                                     * 黑名单里没有兄弟项 → 所有子项一起亮起来，看起来像「全开了」。
                                     * 这里先把子项全写进黑名单，之后点哪个就只解开哪个。
                                     */
                                    tGroups.forEach { (name, _, rules) ->
                                        setDisplayedGroup(name, rules, false)
                                    }
                                }
                                tCustom.forEach {
                                    if (on) settings.setGroupEnabled(pkg, it.groupName, true)
                                    settings.setRuleDisabled(pkg, it.id, !on)
                                }
                                settings.setTypeEnabledFromAppDetail(pkg, t.key, on)
                            }
                        } else {
                            // 无规则、整包排除或白名单时，类别不可操作。
                            LSSwitch(
                                checked = false,
                                interactive = false,
                                onCheckedChange = {}
                            )
                        }
                    }
                    /*
                     * 该类型的订阅分组，**下推**展开在类型行正下方。
                     * 组开关语义与引擎一致：写 disabled_groups（组名黑名单），
                     * 类型开关关着时组开关灰着（开着也不参与）。
                     */
                    AnimatedVisibility(visible = tExpanded) {
                        Column {
                            tCustom.forEach { rule ->
                                val ruleOn = !settings.isRuleDisabled(pkg, rule.id) && settings.isRuleGroupEnabled(pkg, rule)
                                Row(Modifier.fillMaxWidth().padding(vertical = LsSpace.listGap), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f).padding(start = LsSpace.listGap, end = LsSpace.listGap)) {
                                        Text(customRuleTitle(rule.note.ifBlank { rule.matchSelector }), color = c.textPrimary, fontSize = 14.sp,
                                            lineHeight = 20.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        Text("自定义 · ${if (rule.source == com.sheepskip.app.engine.RuleSource.LEARNED) "快照/录制" else "手动创建"}",
                                            color = c.textSecondary, fontSize = 12.sp, lineHeight = 18.sp)
                                        TypeHitHistory(customStats[rule.id])
                                    }
                                    LSSwitch(checked = ruleOn, interactive = !whitelisted, onCheckedChange = { on ->
                                        if (on) {
                                            settings.enableConfirmedRule(rule,
                                                repo.gkdByApp[pkg].orEmpty() + repo.auxByApp[pkg].orEmpty() + customByType.values.flatten())
                                            settings.setTypeEnabledFromAppDetail(pkg, t.key, true)
                                        } else {
                                            settings.setRuleDisabled(pkg, rule.id, true)
                                            if (tCustom.none { !settings.isRuleDisabled(pkg, it.id) && settings.isRuleGroupEnabled(pkg, it) } &&
                                                tGroups.none { (_, _, rs) -> rs.any { settings.isRuleGroupEnabled(pkg, it) } })
                                                settings.setTypeEnabledFromAppDetail(pkg, t.key, false)
                                        }
                                    })
                                }
                                LSHorizontalDivider()
                            }
                            tGroups.forEach { (name, desc, rs) ->
                                val groupOn = rs.any { rule -> settings.isRuleGroupEnabled(pkg, rule) }
                                val usableGroup = !whitelisted
                                // 组名是「类型-描述」，拆开显示更像一条条人话
                                val dash = name.indexOf('-')
                                val catName = if (dash > 0) name.substring(0, dash) else name
                                val subName = if (dash > 0) name.substring(dash + 1) else ""
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp, bottom = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f).padding(start = LsSpace.listGap, end = LsSpace.listGap)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            TinyBadge(
                                                catName,
                                                color = c.actionPillBg,
                                                textColor = c.accentText
                                            )
                                            if (subName.isNotEmpty()) {
                                                Spacer(Modifier.width(6.dp))
                                                Text(
                                                    subName,
                                                    fontSize = 14.sp,
                                                    lineHeight = 20.sp,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f, fill = false),
                                                    color = if (groupOn) c.textPrimary
                                                    else c.textTertiary
                                                )
                                            }
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                "${rs.size}",
                                                fontSize = 10.5.sp,
                                                color = c.textTertiary
                                            )
                                            /*
                                             * 每组最近命中与累计次数在下一行展示，避免长组名挤压统计。
                                             */
                                        }
                                        if (desc.isNotEmpty()) {
                                            Text(desc, fontSize = 12.sp, lineHeight = 18.sp,
                                                color = c.textSecondary,
                                                modifier = Modifier.padding(start = LsSpace.listGap, top = 4.dp))
                                        }
                                        val source = rs.first().nativeSourceKey
                                        if (source != null) {
                                            TinyBadge(
                                                "辅助源 · ${auxiliaryNames[source] ?: source.removePrefix("aux:")}",
                                                modifier = Modifier.padding(top = 4.dp),
                                                color = c.actionPillBg,
                                                textColor = c.accentText
                                            )
                                        }
                                        val stats = if (source == null) groupStats[name] else auxiliaryGroupStats[source]?.get(name)
                                        if (stats != null) {
                                            Text(
                                                "${relAgoShort(stats.lastTime)}命中 · 累计 ${stats.count} 次",
                                                fontSize = 11.sp, lineHeight = 16.sp,
                                                color = c.accentText,
                                                modifier = Modifier.padding(top = 4.dp)
                                            )
                                        }
                                    }
                                    Spacer(Modifier.width(10.dp))
                                    LSSwitch(
                                        checked = groupOn,
                                        interactive = usableGroup,
                                        onCheckedChange = { on ->
                                            // 按应用存（2026-11-18）：只影响这个 App，不再全局连坐
                                            if (rs.any { it.requiresDanmuConsent })
                                                settings.setGroupEnabled(pkg, name, on, individualDanmu = true)
                                            else setDisplayedGroup(name, rs, on)
                                            if (on) {
                                                /*
                                                 * 只在**首次配置这个类别**时把兄弟分组关掉
                                                 * （2026-11-22 修「子项只能打开一个」）。
                                                 *
                                                 * 分组是黑名单模型（不在 disabled_groups 里就生效），
                                                 * 所以第一次打开某一项时必须把同类型其它项写进黑名单，
                                                 * 否则它们会"没被禁用"而一起跑起来（误触）。
                                                 *
                                                 * 但原实现是**每次**打开子项都遍历关掉兄弟 ——
                                                 * 于是开 B 就把刚开的 A 关掉，永远只能有一个生效。
                                                 *
                                                 * 用独立的 groups_inited_<pkg> 标记记录"这个类别初始化过"，
                                                 * 而不是用「黑名单是否为空」判断 —— 只有两个子组的类别里，
                                                 * 开完第二个后黑名单会变空，那个判据会把第一个又关掉。
                                                 *
                                                 * 老数据兼容：该类别里已有任何一项在黑名单里，
                                                 * 视为历史上配置过，直接补上标记、不再关兄弟。
                                                 */
                                                val inited = settings.initedGroupTypes(pkg)
                                                if (t.key !in inited) {
                                                    val legacyConfigured = tGroups.any { (n, _, rules) ->
                                                        val source = rules.first().nativeSourceKey
                                                        if (source == null) settings.groupEnabledOverride(pkg, n) == false
                                                        else settings.auxGroupEnabledOverride(pkg, source, n) == false
                                                    }
                                                    if (!legacyConfigured) {
                                                        tGroups.forEach { (n, _, rules) ->
                                                            if (n != name || rules.first().nativeSourceKey != rs.first().nativeSourceKey)
                                                                setDisplayedGroup(n, rules, false)
                                                        }
                                                    }
                                                    settings.markGroupTypeInited(pkg, t.key)
                                                }
                                                settings.setTypeEnabledFromAppDetail(pkg, t.key, true)
                                            } else {
                                                // 最后一组关闭时，类别也关闭；总开关由剩余类别决定。
                                                val allOff = tGroups.all { (_, _, rules) ->
                                                    rules.none { rule -> settings.isRuleGroupEnabled(pkg, rule) }
                                                } && tCustom.none { !settings.isRuleDisabled(pkg, it.id) && settings.isRuleGroupEnabled(pkg, it) }
                                                if (allOff) settings.setTypeEnabledFromAppDetail(pkg, t.key, false)
                                            }
                                        }
                                    )
                                }
                                LSHorizontalDivider()
                            }
                        }
                    }
                    if (i != SkipType.entries.lastIndex) LSHorizontalDivider()
                }


            Spacer(Modifier.height(90.dp))
        }
    }

    pendingDelete?.let { rule ->
        val confirmDelete: () -> Unit = {
            if (pendingDelete != null) {
                pendingDelete = null
                val deleted = try {
                    store.deleteManualRule(pkg, rule.id)
                } catch (e: Exception) {
                    RunLog.w("MANUAL_RULE delete failed pkg=$pkg id=${rule.id}", e)
                    null
                }
                val message = when (deleted) {
                    true -> {
                        repo.reloadLocal()
                        com.sheepskip.app.priv.AutomationRuntime.reloadCurrentRules()
                        val currentUserRules = store.loadUserRules()
                        val currentLearnedRules = store.loadLearnedRules()
                        AppState.userRules.value = currentUserRules
                        AppState.learnedRules.value = currentLearnedRules
                        AppState.ruleDirty.value = true
                        "规则已删除"
                    }
                    false -> "未找到可删除的手动规则"
                    null -> "删除失败：无法读取或保存本机规则，请重试"
                }
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }
        }
        LsAlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除手动规则？") },
            text = {
                Text(
                    "将删除 $appName 的这一条手动规则：\n${rule.matchSelector}",
                    maxLines = 5,
                    overflow = TextOverflow.Ellipsis
                )
            },
            confirmButton = { Text("删除", color = MaterialTheme.colorScheme.error) },
            dismissButton = { Text("取消") },
            onConfirm = confirmDelete
        )
    }

    // 参考李跳跳：简洁的新增规则窗口，示例可逐次填充，字段仍可直接编辑。
    var showAddDialog by remember(pkg) { mutableStateOf(false) }
    if (showAddDialog) {
        // 本次弹窗重试复用身份，避免写入后重载失败时重复创建规则。
        val createdAt = remember(pkg) { System.currentTimeMillis() }
        var sampleIndex by remember { mutableIntStateOf(0) }
        val samples = listOf(
            "关闭弹窗" to "[vid=\"btn_close\"]",
            "跳过广告" to "跳过",
            "稍后提醒" to "稍后再说",
            "关闭提示" to "我知道了",
            "关闭推荐" to "不感兴趣"
        )
        var titleInput by remember { mutableStateOf("") }
        var targetInput by remember { mutableStateOf("") }
        var backClose by remember { mutableStateOf(false) }
        var activityInput by remember { mutableStateOf("") }
        var scopeAcknowledged by remember(activityInput) { mutableStateOf(false) }
        var saving by remember { mutableStateOf(false) }
        var saveError by remember { mutableStateOf<String?>(null) }
        LsAlertDialog(
            onDismissRequest = { if (!saving) showAddDialog = false },
            title = { Text("新增弹窗规则", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.textPrimary) },
            text = {
                Column(Modifier.fillMaxWidth().heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(LsSpace.rulesGap)) {
                    Text(
                        "仅用于快捷创建简易规则，如果无法满足需求，请至规则》自定义规则》快照学习。",
                        fontSize = 12.sp, lineHeight = 18.sp, color = c.textSecondary
                    )
                    val fieldShape = RoundedCornerShape(14.dp)
                    val fieldTextStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp, color = c.textPrimary)
                    val fieldColors = OutlinedTextFieldDefaults.colors(focusedBorderColor = c.accent,
                        unfocusedBorderColor = c.accent.copy(alpha = .35f), cursorColor = c.accent)
                    OutlinedTextField(titleInput, { titleInput = it; saveError = null },
                        label = { Text("窗口文案或控件id", fontSize = 13.sp) }, enabled = !saving, singleLine = true,
                        textStyle = fieldTextStyle,
                        modifier = Modifier.fillMaxWidth(), shape = fieldShape, colors = fieldColors)
                    OutlinedTextField(targetInput, { targetInput = it; saveError = null },
                        label = { Text("要关闭的弹窗文案、控件id", fontSize = 13.sp) }, enabled = !saving, singleLine = true,
                        textStyle = fieldTextStyle,
                        modifier = Modifier.fillMaxWidth(), shape = fieldShape, colors = fieldColors)
                    OutlinedTextField(activityInput, { activityInput = it; saveError = null },
                        label = { Text("限定页面 ActivityId（每行一个）", fontSize = 13.sp) },
                        textStyle = fieldTextStyle, shape = fieldShape,
                        enabled = !saving, modifier = Modifier.fillMaxWidth(), maxLines = 3, colors = fieldColors)
                    if (activityInput.isBlank()) {
                        Text("未限定页面会在应用各页面响应事件并重复查询，未匹配一次不会永久休眠。建议用快照学习获取 ActivityId。",
                            fontSize = 12.sp, lineHeight = 18.sp, color = c.textSecondary)
                        Row(Modifier.fillMaxWidth()
                            .toggleable(value = scopeAcknowledged, enabled = !saving, role = Role.Checkbox) { scopeAcknowledged = it },
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(scopeAcknowledged, onCheckedChange = null, enabled = !saving,
                                modifier = Modifier.size(48.dp))
                            Text("我确认需要全应用范围匹配", modifier = Modifier.weight(1f),
                                fontSize = 13.sp, lineHeight = 18.sp, color = c.textPrimary)
                        }
                    }
                    Row(Modifier.fillMaxWidth().clickable(enabled = !saving) { backClose = !backClose },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = backClose, onClick = null, enabled = !saving,
                            modifier = Modifier.size(48.dp),
                            colors = RadioButtonDefaults.colors(selectedColor = c.accentText))
                        Text("能否通过“返回”关闭弹窗", modifier = Modifier.weight(1f),
                            fontSize = 13.sp, lineHeight = 18.sp, color = c.textPrimary)
                    }
                    Text("第一项既是窗口文案/控件 ID，也是自定义规则标题；第二项填写要关闭的弹窗文案或控件 ID。选中返回后，命中时直接执行系统返回，不点击 X 按钮。",
                        fontSize = 11.sp, lineHeight = 16.sp, color = c.textSecondary)
                    saveError?.let { Text(it, fontSize = 12.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.error) }
                }
            },
            onConfirm = {
                if (!saving) {
                    saving = true
                    saveError = null
                    val title = titleInput
                    val target = targetInput
                    val useBack = backClose
                    val pages = activityInput.lines().map { it.trim() }.filter { it.isNotEmpty() }
                    val broadScopeConfirmed = scopeAcknowledged
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                require(pages.isNotEmpty() || broadScopeConfirmed) { "请填写限定页面，或确认全应用范围匹配" }
                                val rule = GkdRuleDocument.quickPopupRule(pkg, appName, title, target, createdAt, useBack, pages)
                                store.upsertUserRule(rule, confirmed = true)
                                repo.reloadLocal()
                                check(repo.localRulesError == null) { "规则已写入，但重新加载失败；请重试或关闭后到自定义规则检查" }
                                AppState.userRules.value = repo.localUser()
                                AppState.learnedRules.value = repo.localLearned()
                                AppState.ruleDirty.value = true
                                com.sheepskip.app.priv.AutomationRuntime.reloadCurrentRules()
                            }
                            showAddDialog = false
                            Toast.makeText(context,
                                if (settings.isWhitelisted(pkg)) "已保存；该应用在白名单中，暂不执行"
                                else Store.CONFIRMED_RULE_MESSAGE, Toast.LENGTH_LONG).show()
                            scroll.animateScrollTo(0)
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (e: Exception) { saveError = e.message ?: "保存失败，请检查规则后重试" }
                        finally { saving = false }
                    }
                }
            },
            confirmButton = { Text(if (saving) "保存中…" else "新增", fontSize = 15.sp, color = c.accentText) },
            dismissButton = { Text("取消", fontSize = 15.sp) },
            extraButton = {
                TextButton(enabled = !saving, onClick = {
                    val sample = samples[sampleIndex % samples.size]
                    titleInput = sample.first
                    targetInput = sample.second
                    backClose = false
                    saveError = null
                    sampleIndex++
                }) { Text("示例 (${samples.size})", fontSize = 15.sp, color = c.accentText) }
            }
        )
    }
    Box(Modifier.fillMaxSize()) {
        FloatingActionButton(
            onClick = { showAddDialog = true },
            modifier = Modifier.align(Alignment.BottomEnd).padding(20.dp),
            containerColor = c.accent, contentColor = Color.White,
            shape = RoundedCornerShape(18.dp)
        ) { Icon(Icons.Filled.Add, contentDescription = "添加规则") }
    }
}

@Composable
fun AppIconLarge(
    icon: ImageBitmap?,
    appName: String,
    /**
     * 2.0 共享元素：详情页的大图标要与列表里的小图标联动飞行。
     */
    sharedScope: androidx.compose.animation.SharedTransitionScope? = null,
    animScope: androidx.compose.animation.AnimatedVisibilityScope? = null,
    pkg: String = ""
) {
    val c = ls
    Box(
        Modifier
            .size(64.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFFF1F2F5)),
        contentAlignment = Alignment.Center
    ) {
        if (icon != null) {
            Image(
                bitmap = icon,
                contentDescription = appName,
                modifier = Modifier
                    .size(52.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .then(
                        if (sharedScope != null && animScope != null) {
                            Modifier.sharedAppIcon(sharedScope, animScope, pkg)
                        } else Modifier
                    ),
                contentScale = ContentScale.Fit
            )
        } else {
            Text(appName.take(1), fontSize = 24.sp, fontWeight = FontWeight.Bold, color = c.accent)
        }
    }
}

@Composable
private fun TypeHitHistory(stats: SkipHitStats?) {
    val c = ls
    val date = remember(stats?.lastTime) {
        stats?.let { java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(it.lastTime)) }
    }
    Text(
        if (stats == null) "暂无命中 · 累计 0 次" else "最近命中 $date · 累计 ${stats.count} 次",
        fontSize = 11.sp,
        lineHeight = 16.sp,
        color = if (stats == null) c.textTertiary else c.accentText,
        modifier = Modifier.padding(top = 3.dp)
    )
}

/** 相对时间（简版，用于分组命中状态） */
internal fun relAgoShort(t: Long): String {
    val d = System.currentTimeMillis() - t
    return when {
        d < 60_000L -> "刚刚"
        d < 3_600_000L -> "${d / 60_000} 分钟前"
        d < 86_400_000L -> "${d / 3_600_000} 小时前"
        else -> "${d / 86_400_000} 天前"
    }
}
