package com.sheepskip.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.data.AppIconCache
import com.sheepskip.app.data.AppState
import com.sheepskip.app.data.Settings
import com.sheepskip.app.data.Store
import com.sheepskip.app.engine.Rule
import com.sheepskip.app.engine.RuleCategory
import com.sheepskip.app.engine.RuleRepository
import com.sheepskip.app.engine.RuleSource
import com.sheepskip.app.engine.ActionKind
import com.sheepskip.app.ui.LsAlertDialog
import com.sheepskip.app.ui.FloatingNavBar
import com.sheepskip.app.ui.theme.LocalNavHeight
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import com.sheepskip.app.ui.LSGradientBackdrop
import com.sheepskip.app.ui.LocalHazeState
import com.sheepskip.app.ui.NavTab
import androidx.compose.runtime.CompositionLocalProvider
import dev.chrisbanes.haze.rememberHazeState
import com.sheepskip.app.ui.pages.AboutPage
import com.sheepskip.app.ui.pages.AppDetailPage
import com.sheepskip.app.ui.pages.AppEntry
import com.sheepskip.app.ui.pages.AppsListHolder
import com.sheepskip.app.ui.pages.AppsPage
import com.sheepskip.app.ui.pages.appListStamp
import com.sheepskip.app.ui.pages.buildAppEntries
import com.sheepskip.app.ui.pages.scanAppBases
import com.sheepskip.app.ui.pages.toAppEntries
import com.sheepskip.app.ui.pages.HomePage
import com.sheepskip.app.ui.pages.RecordsPage
import com.sheepskip.app.ui.pages.RulesPage
import com.sheepskip.app.ui.pages.SplashLabelsPage
import com.sheepskip.app.ui.pages.AiRuleAssistantPage
import com.sheepskip.app.ui.pages.ReleaseNotesPage
import com.sheepskip.app.ui.theme.SheepSkipTheme
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.height
import androidx.compose.ui.graphics.Color
import com.sheepskip.app.ui.compatHazeSource
import com.sheepskip.app.ui.UiCompatibility
import androidx.compose.foundation.rememberScrollState
import com.sheepskip.app.ui.CollapsingTitle
import androidx.compose.foundation.shape.RoundedCornerShape

private val keepAliveDispatcher = Dispatchers.IO.limitedParallelism(1)

class MainActivity : ComponentActivity() {
    private var foregroundUpdateJob: kotlinx.coroutines.Job? = null
    private fun syncKeepAlive(retryFailed: Boolean = false) {
        val context = applicationContext
        // Re-read the preference on the serial worker so an older resume cannot win over a toggle.
        lifecycleScope.launch(keepAliveDispatcher) {
            val enabled = context.getSharedPreferences("sheepskip_settings", MODE_PRIVATE)
                .getBoolean("foreground_service", false)
            KeepAliveService.sync(context, enabled, retryFailed = retryFailed && enabled)
        }
    }

    private fun setKeepAliveEnabled(settings: Settings, enabled: Boolean) {
        settings.foregroundService = enabled
        syncKeepAlive(retryFailed = enabled)
        if (enabled && android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1002)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readDirectMarkDestination(intent)
        enableEdgeToEdge()
        setContent {
            SheepSkipTheme {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
                    contentAlignment = Alignment.Center) {
                    Text("正在准备本地设置…", color = MaterialTheme.colorScheme.onBackground)
                }
            }
        }
        lifecycleScope.launch {
            val settings = try {
                (application as SkipApp).settingsReady.await()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                setContent {
                    SheepSkipTheme {
                        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
                            .padding(24.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center) {
                            Text("本地设置读取失败，请退出后重新打开。", color = MaterialTheme.colorScheme.onBackground)
                            TextButton(onClick = { finish() }) { Text("退出") }
                        }
                    }
                }
                return@launch
            }
            showMainContent(settings)
        }
    }

    private fun showMainContent(settings: Settings) {
        applyWindowBackground(settings)
        val store = Store(applicationContext)
        val repo = (application as SkipApp).repo
        /*
         * 应用列表预热 —— 放在 onCreate，不放在组合里的 LaunchedEffect。
         *
         * `LaunchedEffect(Unit)` 要等组合完成之后再排一次主线程调度才会执行；
         * 而启动那两三秒主线程正忙着组合、布局、把规则回填进界面，实测被推迟到
         * 进程起来 3 秒后才开始扫应用 —— 于是「先给名字」这一步也跟着晚了。
         * 这里直接从 onCreate 起协程，只做查询、不碰 UI，能早两秒多拿到结果。
         *
         * 扫到的数据写进进程级单例 [AppsListHolder]，列表页切过去直接命中。
         */
        lifecycleScope.launch {
            kotlinx.coroutines.delay(80)
            withContext(Dispatchers.IO) {
                if (!AppsListHolder.scanLock.tryLock()) return@withContext
                try {
                    if (AppsListHolder.base.isNotEmpty()) return@withContext
                    val packageRevision = AppsListHolder.packageRevision
                    AppsListHolder.scanning = true
                    val base = scanAppBases(applicationContext) { quick ->
                        /*
                         * 扫描过程中的中间结果：可能是「上回的缓存」（已带图标），
                         * 也可能是「只有名字」（缓存作废、正在重扫）。
                         * 两种都先把列表撑起来 —— 用户切过去立刻能看见、能滑、能搜。
                         * 回调在 IO 线程，这里只写状态，不碰 UI。
                         */
                        if (AppsListHolder.data.isEmpty()) {
                            // 预览不是已核验的扫描结果；预热取消时下一个页面仍须完成扫描。
                            AppsListHolder.data = toAppEntries(quick, settings, repo)
                        }
                    }
                    AppsListHolder.base = base
                    /*
                     * 这里就算规则还没加载好也先跑一遍：算出来的 types 可能是空的，
                     * 但「名字 + 图标」已经能上屏了。空角标比空列表好得多 ——
                     * 用户至少能立刻看到自己装了什么、能开始滑。
                     */
                    val (stamp, list) = buildAppEntries(applicationContext, settings, repo, base)
                    AppsListHolder.data = list
                    AppsListHolder.stamp = stamp
                    AppsListHolder.scannedRevision = packageRevision
                    /*
                     * 把全部图标预热进内存 LRU（详见 AppIconCache.prewarmAll）。
                     *
                     * 这是「首次快速滑动发涩」的根治点：内存缓存原本只有 96 项 < 164 个应用，
                     * 冷启动后第一次 fling 会边滑边淘汰、每行进场都起一个协程读磁盘 + 建 Bitmap，
                     * 主线程跟不上（实测 90 分位 32ms / 33 次丢 vsync）。这里在后台把图标一次性
                     * 读满，用户进应用页时 `getCached` 全命中，首次滑动就和缓存热了一样顺。
                     *
                     * 时机：列表数据刚上屏、用户此刻多半还在首页，预热不挡首帧；
                     * 只读已编码字节、不调 getApplicationIcon，全程 IO 线程。
                     */
                    AppIconCache.prewarmAll(applicationContext)
                } finally {
                    AppsListHolder.scanning = false
                    AppsListHolder.scanLock.unlock()
                }
            }
        }
        setContent {
            /*
             * 主题切换实时生效的修复（2026-11-20 用户反馈「点外观不能实时切换」）。
             *
             * 原来这里直接 `SheepSkipTheme(themeMode = settings.themeMode)`：
             * themeMode 是普通 getter（SharedPreferences 读），Compose 无法感知它变了，
             * 所以切换后主题不动，要等下一次无关重组才刷新。
             *
             * 修法：在组合里先读一次 `settings.revision.intValue`（MutableIntState）。
             * Settings 的所有 setter 都会 bump revision（见 Settings.kt 顶部注释），
             * 这一读就在「主题所在的重组作用域」建立了订阅 ——
             * settings.themeMode = "dark" 写入 → revision +1 → 这里重组 → 主题立即切换。
             */
            settings.revision.intValue
            SheepSkipTheme(themeMode = settings.themeMode) {
                MainScreen(settings, store, repo) { enabled -> setKeepAliveEnabled(settings, enabled) }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        AppState.mainActivityVisibility.started(this)
    }

    override fun onStop() {
        AppState.mainActivityVisibility.stopped(this)
        super.onStop()
    }

    override fun onPause() {
        foregroundUpdateJob?.cancel()
        foregroundUpdateJob = null
        (application as? SkipApp)?.uiForeground = false
        /*
         * 这里原来会调 setSelfExcluded(false)，把监听范围从「除自己外全部应用」
         * 改回「全部」。**2026-11-17 删除**，理由是和 GKD 对齐：
         *
         * 写一次 `serviceInfo.packageNames` 就是一次跨进程调用进 system_server，
         * 它要在自己的锁里重建监听集合、重算事件投递，慢的时候主线程同步等上几秒。
         * 而且改回「全部」再在 onResume 改回「除自己」，一次前台往返 = 两写。
         * GKD 全仓库一次都不写 serviceInfo（它靠 XML 静态配置），实测没有任何
         * 「切前后台卡住」的问题 —— 我们没有理由比它多做这一步。
         *
         * 监听范围现在在 onServiceConnected 里设定一次，之后不再变。
         * 自己的界面靠 onAccessibilityEvent 入口早退，不靠收缩监听范围。
         */
        super.onPause()
    }

    /**
     * singleTask：从后台切回时复用已有实例，不再重建。
     *
     * 重建的代价是实打实的：界面卡一下、输入法被收起（输入法绑在 Activity 上），
     * 状态也丢一次。2026-11-16 用户反馈「后台切回界面还会卡一下，输入法都被收回了」。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readDirectMarkDestination(intent)
    }

    private fun readDirectMarkDestination(intent: Intent?) {
        intent?.getLongExtra("open_learning_snapshot", 0L)?.takeIf { it > 0 }?.let { savedAt ->
            com.sheepskip.app.engine.LearningSnapshotStore.openSnapshot.value = savedAt
            intent.removeExtra("open_learning_snapshot")
        }
        val app = intent?.getStringExtra("direct_mark_app") ?: return
        val draft = intent.getStringExtra("direct_mark_draft") ?: return
        if (runCatching { com.sheepskip.app.ai.AiRecording(app).validate() }.isSuccess &&
            draft.matches(Regex("[A-Za-z0-9_-]{1,64}"))) {
            com.sheepskip.app.ai.DirectMarkNavigation.destination.value = app to draft
        }
        intent.removeExtra("direct_mark_app"); intent.removeExtra("direct_mark_draft")
    }

    override fun onResume() {
        super.onResume()
        foregroundUpdateJob?.cancel()
        foregroundUpdateJob = lifecycleScope.launch {
            try {
                (application as SkipApp).settingsReady.await()
                // settingsReady 可能已完成；onResume 返回后才会分发 RESUMED。
                lifecycle.currentStateFlow.first { it == androidx.lifecycle.Lifecycle.State.RESUMED }
                com.sheepskip.app.engine.ForegroundUpdateChecks.onForeground(applicationContext)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                com.sheepskip.app.data.RunLog.i("UPDATE foreground probe failed ${error.javaClass.simpleName}")
            }
        }
        KeepAliveRuntime.check("activity_resume")
        val t0 = android.os.SystemClock.elapsedRealtime()
        (application as? SkipApp)?.uiForeground = true
        val t1 = android.os.SystemClock.elapsedRealtime()
        try {
            lifecycleScope.launch(Dispatchers.IO) {
                com.sheepskip.app.data.RecentsVisibility.sync(applicationContext)
            }
            val t2 = android.os.SystemClock.elapsedRealtime()
            // 恢复已有配置；设置页开关走同一个后台通道，不等 Activity 再次 onResume。
            syncKeepAlive()
            val t3 = android.os.SystemClock.elapsedRealtime()
            // 只统计主线程提交后台任务的耗时。
            if (com.sheepskip.app.data.DebugGate.allowed()) {
                android.util.Log.i(
                    "SheepSkip",
                    "RESUME ui=${t1 - t0}ms recents=${t2 - t1}ms " +
                        "keepalive=${t3 - t2}ms total=${t3 - t0}ms"
                )
            }
        } catch (_: Exception) {}
    }
}

@Composable
private fun MainScreen(
    settings: Settings,
    store: Store,
    repo: RuleRepository,
    onForegroundServiceChange: (Boolean) -> Unit
) {
    /*
     * 2.0：整屏共享的 HazeState。
     *
     * 背景层用它标记自己（hazeSource），各页面的玻璃组件用它抓取（hazeBlur）。
     * 必须整屏一个 —— 各页面各建一个的话，玻璃抓不到别处的背景。
     */
    val hazeState = rememberHazeState()
    /*
     * 整屏共享同一个 HazeState。
     *
     * 用 CompositionLocal 下发，而不是给每个页面函数加参数 ——
     * 玻璃卡片分布在六个页面里，逐个加参数既啰嗦又容易漏。
     */
    CompositionLocalProvider(LocalHazeState provides hazeState) {
        MainScreenContent(settings, store, repo, hazeState, onForegroundServiceChange)
    }
}

internal fun subpageTransition(forward: Boolean): androidx.compose.animation.ContentTransform =
    if (forward) {
        ((slideInHorizontally { it } + fadeIn()) togetherWith
            (fadeOut() + slideOutHorizontally { -it / 10 })).apply { targetContentZIndex = 1f }
    } else {
        (fadeIn() + slideInHorizontally { -it / 10 }) togetherWith
            (slideOutHorizontally { it } + fadeOut())
    }

// 同一 Activity 可连续收到不同快照。进出动画各自持有自己的副本编号。
internal data class MainDestination(
    val detail: AppEntry?,
    val splashLabels: Boolean,
    val extraPage: Int,
    val snapshotAt: Long?,
    val manualPkg: String? = null
)

/**
 * 主界面内容。
 *
 * 单独拆出来是为了让 [CompositionLocalProvider] 包住整棵树 ——
 * 如果 Provider 写在 MainScreen 内部，HomePage 等子组件虽然能读到，
 * 但 Provider 的重组范围会小很多。
 */
@Composable
private fun MainScreenContent(
    settings: Settings,
    store: Store,
    repo: RuleRepository,
    hazeState: dev.chrisbanes.haze.HazeState,
    onForegroundServiceChange: (Boolean) -> Unit
) {
    /*
     * 内容层的独立 HazeState（2026-11-20，顶部玻璃用）。
     *
     * 主 hazeState 只抓「背景渐变」，玻璃卡片模糊它 —— 那是"玻璃后面的底色"。
     * 但顶部状态栏那一层要模糊的是**滚动内容本身**（参考图里「相机界面」
     * 滚上去被糊掉的效果）。内容不能混进主 state，否则卡片会连带模糊到别的卡片。
     * 单独注册一份：内容 → contentHaze，只有顶部玻璃条读它。
     */
    val contentHaze = rememberHazeState()
    val scrollScope = rememberCoroutineScope()
    // 与页面共用真实滚动状态，切回标签、返回二级页或程序定位时不丢失玻璃进度。
    val homeScroll = rememberScrollState()
    val settingsScroll = rememberScrollState()
    val rulesList = rememberLazyListState()
    val recordsList = rememberLazyListState()
    /*
     * 模糊总闸（2026-11-20，修「从其他应用切回卡 2 秒」）。
     *
     * 数据：切回后 4 帧里 3 帧 janky、90 分位单帧 500ms、`Slow issue draw commands: 3`；
     * 进程没被杀、Activity 是 HOT 启动（60ms）—— 卡在**绘制**：
     * 界面上每层毛玻璃都是独立 RenderEffect，窗口恢复时要在首帧全部重建。
     * 这里让 resume 后先关 300ms，之后自动打开：切回升效是「先清晰、随即玻璃浮现」。
     */
    // blurOn 见下方：恒 true（不做 resume 切换，见那段注释）

    /*
     * ⚠️ 这里原来有一段「resume 时先关模糊 300ms 再开」的逻辑（v023），
     * 用来规避「切回前台重建全部 RenderEffect」的 500ms 卡顿。
     *
     * 但它在部分设备上会**让窗口的 Surface 销毁后不再重建 —— 直接黑屏**
     * （2026-11-20 实测 logcat：`state from READY_TO_SHOW to NO_SURFACE;
     * reason: destroySurface` + `SkiaOpenGLPipeline::setSurface: surface=NULL`
     * + `onWindowVisibilityChanged: visibility changes to 8`）。
     * 切回时窗口本就在重建 surface，此时再把整屏模糊链的 modifier 换掉，
     * 渲染线程拿不到有效 surface 就不再画了。
     *
     * 现在改为**不切换**：模糊常开，改用降半径（16→12 / 18→14 / 22→16 / 26→20）
     * 与 noiseFactor(0f) 来压首帧重建成本 —— 没有状态翻转就没有这个崩溃面。
     */
    /*
     * 毛玻璃总开关（2026-11-22 实时化）。
     *
     * 原来这里 `Settings(ctx)` 新建了一个实例读取 —— revision 是实例字段，
     * 新实例与 onCreate 建的主实例不是同一个 MutableIntState，设置页切换
     * glassBlur 时主实例 bump 通知不到它，blurOn 永远是启动时的快照，
     * 用户要杀掉应用重开才能生效。
     *
     * 现在读参数里的主实例，并显式订阅 revision：设置页写入 → bump →
     * setContent 顶层订阅重组 → 这里重读 → LocalBlurEnabled 翻转 →
     * 全部玻璃组件实时切换（无需重启）。
     */
    settings.revision.intValue
    val blurOn = UiCompatibility.blurEnabled(android.os.Build.VERSION.SDK_INT, settings.glassBlur)

    var tab by rememberSaveable { mutableStateOf(0) }
    var showCustom by rememberSaveable { mutableStateOf(false) }
    var showLearning by rememberSaveable { mutableStateOf(false) }
    var snapshotAt by rememberSaveable { mutableStateOf<Long?>(null) }
    val learningList = rememberLazyListState()
    val snapshotList = remember { com.sheepskip.app.ui.pages.SnapshotListState() }
    var showSources by rememberSaveable { mutableStateOf(false) }
    var showSplashLabels by rememberSaveable { mutableStateOf(false) }
    var showCompanionScope by rememberSaveable { mutableStateOf(false) }
    var showScopedService by rememberSaveable { mutableStateOf(false) }
    var showDiagnostics by rememberSaveable { mutableStateOf(false) }
    var showHomeFaq by rememberSaveable { mutableStateOf(false) }
    var statementKind by rememberSaveable { mutableStateOf<String?>(null) }
    var settingsNestedPage by remember { mutableStateOf(false) }
    var showAiAssistant by rememberSaveable { mutableStateOf(false) }
    val directMarkDestination by com.sheepskip.app.ai.DirectMarkNavigation.destination.collectAsState()
    LaunchedEffect(directMarkDestination) { if (directMarkDestination != null) showAiAssistant = true }
    var showReleaseNotes by rememberSaveable { mutableStateOf(false) }
    var detailApp by remember { mutableStateOf<AppEntry?>(null) }
    var addRulePkg by remember { mutableStateOf<String?>(null) }
    var addRulePrefill by remember { mutableStateOf<Pair<String, String>?>(null) }
    val reviewLearning = LearningControlOverlay.reviewBatch
    val openSnapshot by com.sheepskip.app.engine.LearningSnapshotStore.openSnapshot.collectAsState()
    LaunchedEffect(reviewLearning, openSnapshot) {
        if (reviewLearning != null || openSnapshot != null) {
            addRulePkg = null; detailApp = null; statementKind = null
            showScopedService = false; showDiagnostics = false; showHomeFaq = false
            showCompanionScope = false; showAiAssistant = false; showSplashLabels = false; showSources = false; showCustom = false
            showReleaseNotes = false; settingsNestedPage = false
            tab = 2
            showLearning = true
            if (openSnapshot != null) {
                snapshotAt = openSnapshot
                com.sheepskip.app.engine.LearningSnapshotStore.openSnapshot.value = null
            } else snapshotAt = null
        }
    }
    /*
     * 应用列表的滚动位置与搜索词, 放在这一层存。
     *
     * 打开某个应用的详情页时, 应用列表整个从组合里被摘掉 (详情页顶替了它),
     * 列表自己的 remember 状态就跟着没了 —— 返回时回到最上面。
     * 145 个应用翻到第 80 个, 点进去看一眼再退回来又得从头找, 很烦。
     *
     * 状态提到这一层, 列表离开屏幕时状态还留着, 回来时原地不动;
     * 搜索词同理 (rememberSaveable, 转屏、进程被杀都还在)。
     */
    val appsListState = rememberLazyListState()
    var appsQuery by rememberSaveable { mutableStateOf("") }
    // 进程级单例: 界面重建不再丢列表数据（见 AppsListHolder 的说明）
    val appsHolder = AppsListHolder
    // 应用列表预热要用的 Context（在 composition 里取，LaunchedEffect 内部拿不到 this@MainActivity）
    val preloadCtx = androidx.compose.ui.platform.LocalContext.current
    val tabs = listOf(
        NavTab("首页", Icons.Filled.Home),
        NavTab("应用", Icons.Filled.Apps),
        NavTab("规则", Icons.Filled.Tune),
        NavTab("记录", Icons.Filled.History),
        /*
         * 「关于我」→「设置」（设计文档 12.8.4 方案 A，2026-11-20 用户定板）：
         * 原关于我页升级为设置页，合并首页迁出的外观 / 跳过提示；
         * 图标从人形改齿轮。tab 数量与页面映射不动。
         */
        NavTab("设置", Icons.Filled.Settings)
    )

    /*
     * 系统返回 / 全局手势返回。
     *
     * 页面切换是自己用 state 做的, 没有 Navigation 的返回栈, 所以手势返回默认直接
     * finish() 掉 Activity —— 在应用详情页往右一滑就回到桌面, 而不是退回应用列表。
     * 这里按层补上返回栈：对话框 → 二级页 → 首页 tab → 交给系统退出。
     */
    androidx.activity.compose.BackHandler(
        enabled = showLearning || addRulePkg != null || detailApp != null || showCustom || showSources || showSplashLabels || showReleaseNotes || showAiAssistant || showCompanionScope || showScopedService || showDiagnostics || showHomeFaq || statementKind != null || tab != 0
    ) {
        when {
            snapshotAt != null -> snapshotAt = null
            addRulePkg != null -> addRulePkg = null
            detailApp != null -> detailApp = null
            statementKind != null -> statementKind = null
            showScopedService -> showScopedService = false
            showDiagnostics -> showDiagnostics = false
            showHomeFaq -> showHomeFaq = false
            showCompanionScope -> showCompanionScope = false
            showAiAssistant -> showAiAssistant = false
            showLearning -> showLearning = false
            showCustom -> showCustom = false
            showSources -> showSources = false
            showSplashLabels -> showSplashLabels = false
            showReleaseNotes -> showReleaseNotes = false
            else -> tab = 0
        }
    }
    val rulesLoaded by AppState.rulesLoaded.collectAsState()

    fun refreshCounts() = store.publishLocalRules()

    LaunchedEffect(rulesLoaded) {
        if (rulesLoaded) {
            // 初始加载全是磁盘 IO（规则文件 + 记录 JSON），一次性挪 IO 线程（2026-11-22）
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                refreshCounts()
                store.publishRuleHits()
                store.publishRecords()
                store.publishPending()
            }
        }
    }

    /*
     * 应用列表预热只补一次 types。
     *
     * 扫描本身已经挪到 `onCreate` 里（见那边的注释）：名称、图标跟规则库无关，
     * 越早开扫越好，而且要赶在组合完成后的主线程繁忙期之外。
     * 这里只处理「规则库晚于扫描就绪」的情况 —— 那时列表已经有名字和图标，
     * 但类型角标是空的，补一遍就完整了。纯 HashMap 查询，一两帧的事。
     */
    LaunchedEffect(rulesLoaded, AppsListHolder.base, AppsListHolder.scanning) {
        if (!rulesLoaded || AppsListHolder.scanning) return@LaunchedEffect
        val base = AppsListHolder.base
        if (base.isEmpty() || (AppsListHolder.data.isNotEmpty() &&
                AppsListHolder.stamp == appListStamp(repo.typeRevision.value))) return@LaunchedEffect
        val (stamp, list) = buildAppEntries(preloadCtx, settings, repo, base)
        if (base !== AppsListHolder.base || stamp != appListStamp(repo.typeRevision.value)) return@LaunchedEffect
        /*
         * 只有类型角标真的变了才替换列表。
         * 145 个新 AppEntry 实例会让 LazyColumn 把可见行全部重组一遍，
         * 用户正好在滑动时那两帧就掉了。
         */
        val same = list.size == AppsListHolder.data.size &&
            list.indices.all { list[it].types == AppsListHolder.data[it].types &&
                list[it].systemApp == AppsListHolder.data[it].systemApp &&
                list[it].firstInstallTime == AppsListHolder.data[it].firstInstallTime }
        if (!same) AppsListHolder.data = list
        AppsListHolder.stamp = stamp
    }

    // 服务已推送跳过事件；前台仅在恢复、计数重置或日期切换时校准，不定时重读列表。
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, settings, store) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            fun syncCounts() {
                val period = settings.periodCounts(System.currentTimeMillis())
                AppState.todayCount.value = period.today
                AppState.monthCount.value = period.month
                AppState.totalCount.value = settings.totalCount
            }
            val prefs = preloadCtx.getSharedPreferences("sheepskip_settings", 0)
            val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                when (key) {
                    null, "today_count", "month_count", "total_count", "stat_date", "stat_month" -> syncCounts()
                }
            }
            val clock = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: android.content.Context, intent: Intent) = syncCounts()
            }
            val filter = android.content.IntentFilter(Intent.ACTION_DATE_CHANGED).apply {
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            }
            androidx.core.content.ContextCompat.registerReceiver(preloadCtx, clock, filter,
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            prefs.registerOnSharedPreferenceChangeListener(listener)
            try {
                syncCounts()
                AppState.ruleDirty.collect { dirty ->
                    if (dirty) withContext(Dispatchers.IO) {
                        if (AppState.ruleDirty.compareAndSet(true, false)) refreshCounts()
                    }
                }
            } finally {
                prefs.unregisterOnSharedPreferenceChangeListener(listener)
                preloadCtx.unregisterReceiver(clock)
            }
        }
    }

    /*
     * 底部导航做成真正的覆盖层, 不再交给 Scaffold 的 bottomBar。
     *
     * 用 bottomBar 时, 那块高度会被 Scaffold 从内容区里切走并填成 containerColor,
     * 于是胶囊左右和下方永远是一块纯背景色 (浅色主题下就是「浅白底」), 看着像贴了一张白纸。
     * 现在把内容铺满整屏, 导航以 Box 覆盖在底部, 滚动内容会从胶囊下方穿过去,
     * 胶囊缝隙里透出的就是页面本身 —— 这才是悬浮。
     *
     * 2.0：这一层现在是**渐变背景**（而不是纯色），底部导航也换成毛玻璃 ——
     * 胶囊能透出背景的光斑，层次比实色胶囊好得多。
     */
    val navDensity = LocalDensity.current
    val statusHeightPx = WindowInsets.statusBars.getTop(navDensity)
    var navHeightPx by remember { mutableIntStateOf(0) }
    val navHeight = if (navHeightPx == 0) 96.dp else with(navDensity) { navHeightPx.toDp() }
    androidx.compose.runtime.CompositionLocalProvider(
        LocalNavHeight provides navHeight,
        com.sheepskip.app.ui.LocalBlurEnabled provides blurOn
    ) {
    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .pointerInput(tab, detailApp, showLearning, showCustom, showSources, showSplashLabels, showReleaseNotes, showAiAssistant, showCompanionScope, showScopedService, showDiagnostics, showHomeFaq, statementKind) {
                detectTapGestures(onDoubleTap = { offset ->
                    if (offset.y <= statusHeightPx + 4.dp.toPx()) {
                        scrollScope.launch {
                            when {
                                detailApp != null -> Unit
                                tab == 0 -> homeScroll.animateScrollTo(0)
                                tab == 2 -> rulesList.animateScrollToItem(0)
                                tab == 3 -> recordsList.animateScrollToItem(0)
                                tab == 4 -> settingsScroll.animateScrollTo(0)
                                tab == 1 -> appsListState.animateScrollToItem(0)
                            }
                        }
                    }
                })
            }
    ) {
        /*
         * 背景层：渐变 + 光斑，并标记为 hazeSource。
         *
         * 这一层是 2.0 所有玻璃效果的底 —— 没有它，毛玻璃抓到的
         * 只是一块纯色，模糊出来还是纯色，看不出玻璃感。
         */
        // 应用页在搜索框下方注册同一个正文源，避免把输入框本身采样进顶栏。
        val appsTab = tab == 1
        Box(
            /*
             * 不再 .statusBarsPadding()：内容要能滚进状态栏区域
             * （2026-11-20 用户反馈「顶部和状态栏截断很割裂」）。
             * 各页面自己用 WindowInsets.statusBars 把标题让下来，
             * 顶部的玻璃条负责模糊穿过去的内容。
             */
            Modifier
                .fillMaxSize()
                .then(if (appsTab) Modifier else Modifier.compatHazeSource(contentHaze))
                .background(MaterialTheme.colorScheme.background),
            contentAlignment = Alignment.TopCenter
        ) {
            // 内容采样必须包含不透明的渐变底：搜索结果短时不能让导航模糊透明空白。
            if (!appsTab) LSGradientBackdrop(hazeState = hazeState)
            // 与设置 → 常见问题一致：子页从右侧进出，母页向左退 1/10；不单独移动图标。
            val tabStateHolder = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            AnimatedContent(
                targetState = MainDestination(detailApp, showSplashLabels,
                    extraPage = if (showHomeFaq) 9 else if (showDiagnostics) 8 else if (statementKind == "privacy") 5 else if (statementKind == "testing") 6 else if (statementKind != null) 7 else if (showScopedService) 4 else if (showCompanionScope) 3 else if (showAiAssistant) 2 else if (showReleaseNotes) 1 else if (showSources) 10 else if (showCustom) 11 else if (snapshotAt != null) 13 else if (showLearning) 12 else 0,
                    snapshotAt = snapshotAt, manualPkg = addRulePkg),
                transitionSpec = {
                    subpageTransition((targetState.manualPkg != null || targetState.detail != null || targetState.splashLabels || targetState.extraPage != 0) &&
                        !(initialState.manualPkg != null && targetState.manualPkg == null) &&
                        !(initialState.extraPage == 13 && targetState.extraPage == 12))
                },
                modifier = Modifier.fillMaxSize()
            ) { (detail, splashLabels, extraPage, savedAt, manualPkg) ->
                if (manualPkg != null) {
                    com.sheepskip.app.ui.pages.AddRulePage(manualPkg, detail?.name ?: manualPkg, settings, store, repo,
                        isCurrent = addRulePkg == manualPkg, prefill = addRulePrefill,
                        onBack = { addRulePkg = null; addRulePrefill = null })
                } else if (detail != null) {
                    AppDetailPage(
                        pkg = detail.pkg,
                        appName = detail.name,
                        settings = settings,
                        repo = repo,
                        onBack = { detailApp = null }
                    )
                } else if (extraPage == 13) {
                    if (savedAt != null) com.sheepskip.app.ui.pages.SnapshotLearningPage(
                        settings, store, savedAt, isCurrent = snapshotAt == savedAt,
                        onBack = { if (snapshotAt == savedAt) snapshotAt = null }, onSaved = saved@{
                            if (snapshotAt != savedAt) return@saved
                            snapshotAt = null
                            LearningControlOverlay.reviewBatch = null
                            showLearning = false
                            showCustom = true
                        })
                } else if (extraPage == 12) {
                    RulesPage(settings, repo, store, learningList,
                        onOpenSplashLabels = {}, onOpenSources = {}, onOpenCustom = {}, onOpenAiAssistant = {},
                        onOpenSnapshot = { snapshotAt = it }, snapshotList = snapshotList,
                        learningPage = true, onBack = { showLearning = false; LearningControlOverlay.reviewBatch = null })
                } else if (extraPage == 11) {
                    com.sheepskip.app.ui.pages.CustomRulesPage(settings, repo, store, showCustom) { showCustom = false }
                } else if (extraPage == 10) {
                    com.sheepskip.app.ui.pages.SourcesPage(settings) { showSources = false }
                } else if (splashLabels) {
                    SplashLabelsPage(
                        settings = settings,
                        isCurrent = showSplashLabels,
                        onBack = { showSplashLabels = false }
                    )
                } else if (extraPage == 9) {
                    com.sheepskip.app.ui.pages.FaqPage(onBack = { showHomeFaq = false })
                } else if (extraPage == 8) {
                    com.sheepskip.app.ui.pages.DiagnosticsPage(settings, showDiagnostics, onBack = { showDiagnostics = false })
                } else if (extraPage in 5..7) {
                    com.sheepskip.app.ui.pages.StatementPage(when (extraPage) { 5 -> "privacy"; 6 -> "testing"; else -> "open_source" }, statementKind != null,
                        onBack = { statementKind = null })
                } else if (extraPage == 4) {
                    com.sheepskip.app.ui.pages.CompanionScopePage(settings, showScopedService,
                        onBack = { showScopedService = false }, scopedService = true)
                } else if (extraPage == 3) {
                    com.sheepskip.app.ui.pages.CompanionScopePage(settings, showCompanionScope,
                        onBack = { showCompanionScope = false })
                } else if (extraPage == 2) {
                    AiRuleAssistantPage(store = store, isCurrent = showAiAssistant,
                        onImported = {
                            val learned = store.loadLearnedRules()
                            val user = store.loadUserRules()
                            AppState.learnedRules.value = learned
                            AppState.userRules.value = user
                            com.sheepskip.app.priv.AutomationRuntime.reloadCurrentRules()
                        }, onBack = { showAiAssistant = false })
                } else if (extraPage == 1) {
                    ReleaseNotesPage(onBack = { showReleaseNotes = false })
                } else {
                    tabStateHolder.SaveableStateProvider("tab$tab") {
                        when (tab) {
                            0 -> HomePage(settings, hazeState, homeScroll, onOpenFaq = { showHomeFaq = true })
                            1 -> AppsPage(
                                settings, repo,
                                onOpenDetail = { detailApp = it },
                                listState = appsListState,
                                query = appsQuery,
                                onQueryChange = { appsQuery = it },
                                holder = appsHolder,
                                title = tabs[tab].label,
                                contentHaze = contentHaze,
                                backdropHaze = hazeState
                            )
                            2 -> RulesPage(
                                settings, repo, store, rulesList,
                                onOpenCustom = { showCustom = true },
                                onOpenSources = { showSources = true },
                                onOpenSplashLabels = { showSplashLabels = true },
                                onOpenAiAssistant = { showAiAssistant = true },
                                onOpenLearning = { showLearning = true }
                            )
                            3 -> RecordsPage(settings, store, recordsList)
                            else -> AboutPage(settings, settingsScroll, onForegroundServiceChange = onForegroundServiceChange,
                                onOpenReleaseNotes = { showReleaseNotes = true },
                                onOpenCompanionScope = { showCompanionScope = true },
                                onOpenScopedService = { showScopedService = true },
                                onOpenStatement = { statementKind = it },
                                onNestedPageChange = { settingsNestedPage = it },
                                onOpenDiagnostics = { showDiagnostics = true })
                        }
                    }
                }
            }
        }

        val mainPage = addRulePkg == null && !showLearning && detailApp == null && !showCustom && !showSources && !showSplashLabels && !showReleaseNotes && !showAiAssistant &&
            !showCompanionScope && !showScopedService && !showDiagnostics && !showHomeFaq &&
            statementKind == null && !settingsNestedPage
        androidx.compose.runtime.SideEffect {
            com.sheepskip.app.data.LastCrash.destination = when {
                addRulePkg != null -> "add_rule"
                detailApp != null -> "app_detail"
                snapshotAt != null -> "snapshot"
                showLearning -> "learning"
                showCustom -> "custom_rules"
                showSources -> "sources"
                showSplashLabels -> "splash_labels"
                !mainPage -> "subpage"
                else -> tabs[tab].label
            }
        }
        if (mainPage) {
            FloatingNavBar(
                tabs = tabs,
                current = tab,
                onSelect = {
                    com.sheepskip.app.data.LastCrash.destination = "opening_${tabs[it].label}"
                    tab = it
                },
                /*
                 * 用 contentHaze（内容层）而不是背景层（2026-11-22 用户反馈「顶部和悬浮岛
                 * 不是同一种材质、有割裂」）。两处现在糊的都是同一层内容 → 质感一致，
                 * 浮岛底下有列表时也能糊到列表，不再只糊一层纯色渐变。
                 */
                hazeState = contentHaze,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .onSizeChanged { navHeightPx = it.height }
                    .navigationBarsPadding()
            )
        }

        if (mainPage && !appsTab) {
            val scroll = when (tab) {
                0 -> homeScroll
                2 -> rulesList
                3 -> recordsList
                else -> settingsScroll
            }
            CollapsingTitle(if (tab == 0) "羊跳跳" else tabs[tab].label, scroll, contentHaze)
        }
    }
    }  // CompositionLocalProvider(LocalBlurEnabled)

}
