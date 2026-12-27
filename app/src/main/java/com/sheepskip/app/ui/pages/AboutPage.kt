package com.sheepskip.app.ui.pages

import android.app.ActivityManager
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.A11yRestore
import com.sheepskip.app.R
import com.sheepskip.app.data.FluidCloudNotification
import com.sheepskip.app.data.FluidCloudPolicy
import com.sheepskip.app.data.RecentsVisibility
import com.sheepskip.app.data.Settings
import com.sheepskip.app.engine.UpdateChecker
import com.sheepskip.app.ui.LsAlertDialog
import com.sheepskip.app.ui.ChoiceChip
import com.sheepskip.app.ui.GreenGradientCard
import com.sheepskip.app.ui.GreenPill
import com.sheepskip.app.ui.StatusDot
import com.sheepskip.app.ui.NeutralPill
import com.sheepskip.app.ui.isBatteryWhitelisted
import com.sheepskip.app.ui.openAccessibilitySettings
import com.sheepskip.app.ui.openAutoStartSettings
import com.sheepskip.app.ui.requestBatteryWhitelist
import com.sheepskip.app.ui.openPaymentGuard
import com.sheepskip.app.ui.hasPaymentGuard
import com.sheepskip.app.ui.openAppDetails
import com.sheepskip.app.ui.LSCard
import com.sheepskip.app.ui.LSHorizontalDivider
import com.sheepskip.app.ui.LSSwitch
import com.sheepskip.app.ui.PageHeader
import com.sheepskip.app.ui.SettingRow
import com.sheepskip.app.ui.SectionHeader
import com.sheepskip.app.ui.theme.LsSpace
import com.sheepskip.app.ui.theme.ls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal inline fun launchExternalLink(
    openDefault: () -> Unit,
    openChooser: () -> Unit,
    onFailure: () -> Unit
) {
    try {
        openDefault()
    } catch (_: Exception) {
        try {
            openChooser()
        } catch (_: Exception) {
            onFailure()
        }
    }
}

/** 设置页（原关于我）: 外观、提示、版本、整合人、使用说明与声明 */
@Composable
fun AboutPage(
    /**
     * 复用 Activity 传入的 Settings；同一份偏好文件的版本号也与服务共享。
     */
    settings: Settings,
    settingsScroll: androidx.compose.foundation.ScrollState,
    onForegroundServiceChange: (Boolean) -> Unit,
    onOpenReleaseNotes: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenCompanionScope: () -> Unit = {},
    onOpenScopedService: () -> Unit = {},
    onOpenStatement: (String) -> Unit = {},
    onNestedPageChange: (Boolean) -> Unit = {},
    onOpenDiagnostics: () -> Unit = {}
) {
    val c = ls
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    fun openLink(url: String, label: String) {
        val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        val chooser = Intent.createChooser(intent, "使用浏览器打开")
        launchExternalLink(
            openDefault = { context.startActivity(intent) },
            openChooser = { context.startActivity(chooser) },
            onFailure = {
                val copied = runCatching {
                    val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                        ?: return@runCatching false
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText(label, url))
                    true
                }.getOrDefault(false)
                Toast.makeText(
                    context,
                    if (copied) "无法打开链接，地址已复制" else "无法打开链接，也无法复制地址",
                    Toast.LENGTH_SHORT
                ).show()
            }
        )
    }
    fun openProject() = openLink("https://github.com/Daoqingjun/SheepSkip", "本项目Github源码")
    fun followAuthor() = openLink("https://www.coolapk.com/u/54937", "作者酷安主页")

    settings.revision.intValue
    /*
     * 外观 / 提示两个卡的本地状态（2026-11-20 自首页迁入）。
     *
     * themeMode 变化会触发 MainActivity 根部的重组（那里读了 settings.revision），
     * 整棵树立即换主题 —— 首页那版「切了不生效」的 bug 根因就是根部没订阅 revision。
     */
    var themeMode by remember { mutableStateOf(settings.themeMode) }
    var toastText by remember { mutableStateOf(settings.toastText) }
    var showToastDialog by remember { mutableStateOf(false) }
    var showFluidCloudPermission by remember { mutableStateOf(false) }
    var fluidCloudHint by remember { mutableStateOf<String?>(null) }
    var bannerHintVisible by remember { mutableStateOf(false) }
    val fluidCloudScope = rememberCoroutineScope()
    LaunchedEffect(bannerHintVisible) {
        if (bannerHintVisible) {
            kotlinx.coroutines.delay(FluidCloudPolicy.BANNER_HINT_MS)
            bannerHintVisible = false
        }
    }
    fun refreshFluidCloudHint(showPermission: Boolean = false) {
        fluidCloudScope.launch {
            fluidCloudHint = FluidCloudNotification.permissionHint(context)
            if (showPermission && settings.fluidCloudEnabled) {
                if (FluidCloudNotification.usesBanner()) {
                    showFluidCloudPermission = fluidCloudHint != null
                    bannerHintVisible = true
                } else {
                    showFluidCloudPermission = fluidCloudHint != null
                    FluidCloudNotification.show(context, settings.toastText) { result ->
                        Toast.makeText(context.applicationContext, result, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }
    val notificationPermission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) {
        refreshFluidCloudHint(showPermission = settings.fluidCloudEnabled)
    }
    fun setFluidCloudEnabled(enabled: Boolean) {
        settings.fluidCloudEnabled = enabled
        if (!enabled) {
            bannerHintVisible = false
            showFluidCloudPermission = false
            refreshFluidCloudHint()
            return
        }
        if (FluidCloudNotification.usesBanner()) bannerHintVisible = true
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else refreshFluidCloudHint(showPermission = true)
    }
    if (showFluidCloudPermission) {
        LsAlertDialog(
            onDismissRequest = { showFluidCloudPermission = false },
            title = { Text("流体云上岛", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = { Text("$fluidCloudHint。通知设置只能调整系统权限，实际展示由系统决定", color = c.textSecondary, fontSize = 13.sp) },
            confirmButton = { Text("去设置", color = c.accentText) },
            onConfirm = {
                showFluidCloudPermission = false
                if (!FluidCloudNotification.openSettings(context)) {
                    Toast.makeText(context, "请在应用通知设置中开启相关权限", Toast.LENGTH_SHORT).show()
                }
            },
            dismissButton = { Text("稍后") }
        )
    }

    // 运行时读取版本名, 保证与应用实际版本一致
    val versionName = remember {
        try {
            val pm = context.packageManager
            val info = if (android.os.Build.VERSION.SDK_INT >= 33)
                pm.getPackageInfo(context.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
            else
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            info.versionName ?: "1.0"
        } catch (_: Exception) {
            "1.0"
        }
    }

    /*
     * ---- 检查更新（2026-11-22）----
     *
     * 版本号只留名片角标；版本行右侧显示更新状态与检查更新胶囊。
     * 前台低频检查只更新状态；用户主动检查发现新版时才打开下载确认框。
     *
     * 状态机：
     *   idle        —— 还没查过 / 已查完且无新版（胶囊写「检查更新」）
     *   checking    —— 正在请求（胶囊写「检查中…」，点击无效）
     *   hasUpdate   —— 有新版，弹窗让用户选择「去下载 / 稍后」
     *   downloading —— 正在下 APK
     *
     * 全在后台线程跑，UI 只收结果 —— 与 v79/v81 定下的「主线程不做 IO」一致。
     */
    var updateState by remember { mutableStateOf(UpdateUiState.IDLE) }
    var updateMsg by remember { mutableStateOf("") }
    val updateInfo by com.sheepskip.app.engine.ForegroundUpdateChecks.appResult.collectAsState()
    val checkingUpdate by com.sheepskip.app.engine.ForegroundUpdateChecks.appChecking.collectAsState()
    LaunchedEffect(updateInfo, checkingUpdate) {
        if (updateState != UpdateUiState.DOWNLOADING) {
            updateState = if (checkingUpdate) UpdateUiState.CHECKING
                else if (updateInfo?.hasUpdate == true) UpdateUiState.HAS_UPDATE else UpdateUiState.IDLE
            updateMsg = updateInfo?.takeIf { !it.ok }?.message.orEmpty()
        }
    }
    var showUpdateDialog by remember { mutableStateOf(false) }
    var downloadMsg by remember { mutableStateOf("") }
    var downloadProgress by remember { mutableStateOf<UpdateChecker.DownloadProgress?>(null) }
    /*
     * 等待用户去系统页开「安装未知应用」的那个 APK（2026-11-22）。
     *
     * 流程：点「去下载」→ 下载完成 → 发现没有安装权限 → 跳系统设置 →
     * 用户打开开关返回 → 这里在 ON_RESUME 时自动续上安装，不用再点一遍。
     * 不这样做的话用户要「返回 → 再点检查更新 → 再点去下载」两次，很容易以为卡住了。
     */
    var pendingInstall by remember { mutableStateOf<java.io.File?>(null) }

    /** 调起系统安装器；Android 8+ 要先确认「安装未知应用」权限。 */
    fun installApk(file: java.io.File) {
        try {
            val canInstall = if (android.os.Build.VERSION.SDK_INT >= 26)
                context.packageManager.canRequestPackageInstalls()
            else true
            if (!canInstall) {
                // 记住它，等用户从系统页返回时自动继续
                pendingInstall = file
                val intent = android.content.Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    android.net.Uri.parse("package:${context.packageName}")
                ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                updateMsg = "请在系统页打开「允许安装未知应用」，返回后会自动继续"
                updateState = UpdateUiState.IDLE
                return
            }
            pendingInstall = null
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", file
            )
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            updateMsg = "调起安装器失败：${e.message ?: e.javaClass.simpleName}"
            updateState = UpdateUiState.IDLE
        }
    }

    /*
     * 从系统「安装未知应用」页返回时，自动把刚才的 APK 交给安装器。
     *
     * 用 ON_RESUME 而不是轮询：用户可能在系统页里犹豫很久，轮询白耗电；
     * 回到前台这一个时机正好就是「他刚授完权」。
     */
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                refreshFluidCloudHint()
                val f = pendingInstall
                if (f != null && f.exists()) {
                    val ok = if (android.os.Build.VERSION.SDK_INT >= 26)
                        context.packageManager.canRequestPackageInstalls() else true
                    if (ok) installApk(f)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    /*
     * 常见问题作为本页的子页面：点进去整页替换，返回即回关于我。
     * 没有再往 MainActivity 里加导航状态 —— 它只从这一处进入，没必要扩大改动面。
     */
    var showFaq by remember { mutableStateOf(false) }
    LaunchedEffect(showFaq) { onNestedPageChange(showFaq) }
    DisposableEffect(Unit) { onDispose { onNestedPageChange(false) } }

    /* 点「特权服务」先弹一段说明，确认后再进那一页。 */
    var showPrivilegeIntro by remember { mutableStateOf(false) }

    /*
     * 两个页面叠在同一个 Box 里做转场：
     * 关于我向左退、常见问题从右侧滑进来，返回时反过来。
     * 用 AnimatedVisibility 而不是 if/else，是为了**退场**也能看到动画 ——
     * 直接 return 的话旧页面会瞬间消失。
     */
    Box(modifier.fillMaxSize()) {
        if (!showFaq && bannerHintVisible) {
            Surface(
                modifier = Modifier.align(Alignment.BottomCenter).zIndex(1f).navigationBarsPadding()
                    .padding(horizontal = LsSpace.page).padding(bottom = LsSpace.navClearance),
                shape = RoundedCornerShape(20.dp),
                color = androidx.compose.material3.MaterialTheme.colorScheme.inverseSurface,
                contentColor = androidx.compose.material3.MaterialTheme.colorScheme.inverseOnSurface
            ) {
                Text(FluidCloudPolicy.BANNER_HINT, fontSize = 14.sp,
                    modifier = Modifier.padding(horizontal = LsSpace.page, vertical = LsSpace.groupAfter))
            }
        }
        AnimatedVisibility(
            visible = !showFaq,
            enter = fadeIn() + slideInHorizontally { -it / 10 },
            exit = fadeOut() + slideOutHorizontally { -it / 10 }
        ) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(settingsScroll)
            .padding(horizontal = 16.dp)
    ) {
        // 版本号只显示在名片角标，设置行展示更新状态。
        /*
         * 页头改名「设置」（2026-11-20 用户定板）。
         *
         * 原关于我页升级为设置页：首页迁来的「外观」「跳过提示」落在这里，
         * 底部导航第五项同步改名 + 齿轮图标（MainActivity）。
         * 原页面的版本 / 使用说明 / 信息 / 声明一条不丢（设计文档 12.8.8）。
         */

        PageHeader("个性设置更顺手")

        // ---- 应用名片 ----
        GreenGradientCard(horizontalPadding = 14.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                com.sheepskip.app.ui.SheepMascot(size = 60.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "羊跳跳",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = c.heroCardTitle
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "开屏广告，一跳即走",
                        style = androidx.compose.material3.LocalTextStyle.current.copy(
                            lineBreak = androidx.compose.ui.text.style.LineBreak.Heading
                        ),
                        fontSize = 12.sp,
                        color = c.heroCardMuted
                    )
                }
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(50),
                    color = c.heroBadgeTint,
                    border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.30f))
                ) {
                    Text(
                        versionName,
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = c.heroCardTitle
                    )
                }
            }
        }

        Spacer(Modifier.height(LsSpace.groupBefore))


        // ---- 版本信息（原「信息」，2026-11-20 改名）----
        SectionHeader("版本信息")
        Spacer(Modifier.height(LsSpace.groupAfter))
        LSCard(padding = 14.dp) {
            // 状态靠右展示；副标题仅保留检查中、下载进度和异常操作信息。
            SettingRow(
                title = "版本",
                subtitle = when {
                    updateState == UpdateUiState.CHECKING -> "正在检查…"
                    updateState == UpdateUiState.DOWNLOADING -> downloadMsg
                    updateMsg.isNotEmpty() -> updateMsg
                    else -> null
                },
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(UpdateChecker.versionStatus(updateInfo), fontSize = 14.sp,
                            color = if (updateInfo?.hasUpdate == true) c.accentText else c.textSecondary)
                        Spacer(Modifier.width(LsSpace.groupAfter))
                        GreenPill(
                            text = when (updateState) {
                                UpdateUiState.CHECKING -> "检查中…"
                                UpdateUiState.DOWNLOADING -> "下载中…"
                                else -> "检查更新"
                            },
                            onClick = {
                                if (updateState != UpdateUiState.CHECKING &&
                                    updateState != UpdateUiState.DOWNLOADING
                                ) {
                                    updateMsg = ""
                                    updateState = UpdateUiState.CHECKING
                                    scope.launch {
                                        try {
                                            val r = com.sheepskip.app.engine.ForegroundUpdateChecks.checkApp(context, manual = true)
                                                ?: return@launch
                                            updateMsg = if (r.ok) "" else r.message
                                            updateState = if (r.hasUpdate) UpdateUiState.HAS_UPDATE else UpdateUiState.IDLE
                                            if (r.hasUpdate) showUpdateDialog = true
                                            else android.widget.Toast.makeText(context, r.message, android.widget.Toast.LENGTH_SHORT).show()
                                        } finally {
                                            if (updateState == UpdateUiState.CHECKING) updateState = UpdateUiState.IDLE
                                        }
                                    }
                                }
                            },
                            small = true
                        )
                    }
                }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "作者",
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(LsSpace.groupAfter)) {
                        Text("道清", fontSize = 14.sp, color = c.textSecondary)
                        GreenPill("关注", onClick = { followAuthor() }, small = true)
                    }
                }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "数据存储",
                trailing = { Text("全部保存在本机", fontSize = 13.sp, color = c.textSecondary) }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "本项目Github源码",
                trailing = { GreenPill("点击查看", onClick = { openProject() }, small = true) },
                onClick = { openProject() }
            )
            LSHorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("交流反馈群", fontSize = 15.sp, fontWeight = FontWeight.Medium,
                        color = c.textHeading, maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Spacer(Modifier.height(2.dp))
                    SelectionContainer {
                        Text("Q群号：1132870600", fontSize = 12.sp, lineHeight = 18.sp, color = c.textSecondary)
                    }
                }
                Spacer(Modifier.width(LsSpace.groupAfter))
                GreenPill("申请加入", onClick = {
                    openLink("https://qm.qq.com/q/SAh44tCXGa", "QQ 群申请链接")
                }, small = true)
            }
        }

        Spacer(Modifier.height(LsSpace.groupBefore))


        SectionHeader("常见问题", hint = "首次使用问题请看这里")
        Spacer(Modifier.height(LsSpace.groupAfter))
        LSCard {
            SettingRow(title = "掉无障碍、掉后台、跳不了先自查",
                trailing = { Icon(Icons.Outlined.ChevronRight, null, tint = c.textTertiary) },
                onClick = { showFaq = true })
        }
        Spacer(Modifier.height(LsSpace.groupBefore))
        Spacer(Modifier.height(LsSpace.groupAfter))
        KeepAliveSettings(settings, onForegroundServiceChange, onOpenCompanionScope, onOpenScopedService) { showPrivilegeIntro = true }
        Spacer(Modifier.height(LsSpace.groupBefore))

        // ---- 外观（自首页迁入）----
        SectionHeader("外观", hint = "跟随系统时随夜间模式自动切换")
        Spacer(Modifier.height(LsSpace.groupAfter))
        LSCard(padding = 14.dp) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                listOf(
                    "system" to "跟随系统",
                    "light" to "白天",
                    "dark" to "夜晚"
                ).forEach { (mode, label) ->
                    ChoiceChip(label, themeMode == mode, {
                        themeMode = mode
                        settings.themeMode = mode
                    }, Modifier.weight(1f))
                }
            }
            Spacer(Modifier.height(LsSpace.card))
            LSHorizontalDivider()
            SettingRow(
                title = "毛玻璃效果",
                subtitle = if (com.sheepskip.app.ui.UiCompatibility.blurEnabled(android.os.Build.VERSION.SDK_INT, true))
                    "默认开启毛玻璃实时模糊效果，视觉显示更有质感"
                else "当前系统使用兼容显示，不启用实时模糊",
                trailing = {
                    val blurSupported = com.sheepskip.app.ui.UiCompatibility.blurEnabled(android.os.Build.VERSION.SDK_INT, true)
                    LSSwitch(checked = blurSupported && settings.glassBlur, interactive = blurSupported) { settings.glassBlur = it }
                }
            )
        }

        Spacer(Modifier.height(LsSpace.groupBefore))


        // ---- 提示（自首页迁入）----
        SectionHeader("跳过提示", hint = "跳过后给你一句反馈")
        Spacer(Modifier.height(LsSpace.groupAfter))
        LSCard {
            SettingRow(
                title = "跳过提示",
                subtitle = "在屏幕下方显示提示气泡，关闭不影响流体云",
                trailing = {
                    LSSwitch(checked = settings.toastEnabled) { settings.toastEnabled = it }
                }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "流体云",
                subtitle = if (FluidCloudNotification.usesBanner()) "通过普通通知显示提示语、跳过次数等"
                    else if (settings.fluidCloudEnabled && fluidCloudHint != null) fluidCloudHint
                    else "上岛显示提示语、跳过次数等",
                trailing = {
                    LSSwitch(checked = settings.fluidCloudEnabled) { setFluidCloudEnabled(it) }
                },
                onClick = {
                    if (settings.fluidCloudEnabled && fluidCloudHint != null) showFluidCloudPermission = true
                    else setFluidCloudEnabled(!settings.fluidCloudEnabled)
                }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "提示文案",
                subtitle = toastText.ifEmpty { "（未设置）" },
                trailing = {
                    Icon(Icons.Outlined.ChevronRight, null, tint = c.textTertiary, modifier = Modifier.size(18.dp))
                },
                onClick = { showToastDialog = true }
            )
        }

        Spacer(Modifier.height(LsSpace.groupBefore))
        // ---- 跳过记录（2026-11-20 自记录页迁入，对应设计文档「我的 → 跳过记录」）----
        SectionHeader("跳过记录", hint = "记录保存在本机，不上传")
        Spacer(Modifier.height(LsSpace.groupAfter))
        LSCard(padding = 14.dp) {
            SettingRow(
                title = "记录跳过明细",
                subtitle = "关闭后不再写入记录",
                trailing = {
                    LSSwitch(checked = settings.recordEnabled) { settings.recordEnabled = it }
                }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "跳过时轻微振动",
                subtitle = "仅开屏广告和全局开屏广告触发",
                trailing = {
                    LSSwitch(checked = settings.vibrateEnabled) { settings.vibrateEnabled = it }
                }
            )
        }

        Spacer(Modifier.height(LsSpace.groupBefore))

        // ---- 运行日志 ----
        SectionHeader("日志")
        Spacer(Modifier.height(LsSpace.groupAfter))
        LSCard {
            SettingRow(
                title = "诊断日志",
                subtitle = "遇到使用问题或规则不生效可日志反馈",
                trailing = { Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = c.textTertiary) },
                onClick = onOpenDiagnostics
            )
            LSHorizontalDivider()
            SettingRow(title = "更新日志", subtitle = "点击查看所有更新记录", onClick = onOpenReleaseNotes, trailing = {
                Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = c.textTertiary)
            })
        }

        Spacer(Modifier.height(LsSpace.groupBefore))

        // ---- 声明 ----
        SectionHeader("声明")
        Spacer(Modifier.height(LsSpace.groupAfter))

        listOf("privacy" to "隐私声明", "testing" to "测试声明", "open_source" to "开源声明")
            .forEachIndexed { index, (kind, title) ->
                if (index > 0) Spacer(Modifier.height(LsSpace.card))
                LSCard {
                    SettingRow(title = title,
                        trailing = { Icon(Icons.Outlined.ChevronRight, null, tint = c.textTertiary) },
                        onClick = { onOpenStatement(kind) })
                }
            }

        Spacer(Modifier.height(LsSpace.navClearance))
    }
        }

        AnimatedVisibility(
            visible = showFaq,
            enter = slideInHorizontally { it } + fadeIn(),
            exit = slideOutHorizontally { it } + fadeOut()
        ) {
            FaqPage(onBack = { showFaq = false }, modifier = modifier)
        }
    }

    if (showPrivilegeIntro) {
        LsAlertDialog(
            onDismissRequest = { showPrivilegeIntro = false },
            title = { Text("特权服务", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "此页面用于授予更多权限。授权后，羊跳跳可执行用于保活的指令，" +
                        "例如写入系统设置或加入电池优化白名单。\n\n" +
                        "支持 ADB无线调试、Shizuku 或 Root，请按所选通道完成连接和授权",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = c.textSecondary
                )
            },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = {
                    showPrivilegeIntro = false
                    try {
                        context.startActivity(
                            android.content.Intent(
                                context,
                                com.sheepskip.app.PrivilegeActivity::class.java
                            )
                        )
                    } catch (_: Exception) {
                    }
                }) { Text("我知道了") }
            }
        )
    }

    // 提示文案编辑弹窗（与首页共用一份，见 ToastTextDialog 的注释）
    if (showToastDialog) {
        ToastTextDialog(
            settings = settings,
            onDismiss = { showToastDialog = false },
            onSaved = { toastText = it }
        )
    }

    /*
     * 发现新版本弹窗（2026-11-22）。
     *
     * 用 LsAlertDialog 保持全局一致的视觉（C17 靠下弹窗 + 两个等宽胶囊）。
     * 「去下载」先下到 filesDir/update/ 再交给系统安装器 —— 不给用户一个
     * 只会跳浏览器的按钮，那样装完还得自己找文件。
     */
    if (showUpdateDialog && updateInfo != null) {
        val info = updateInfo!!
        val sizeText = if (info.sizeBytes > 0)
            " · ${"%.1f".format(info.sizeBytes / 1024.0 / 1024.0)}MB" else ""
        LsAlertDialog(
            onDismissRequest = { showUpdateDialog = false },
            title = {
                Text(
                    "发现新版本 ${info.versionName}",
                    color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column {
                    Text(
                        "当前版本 $versionName$sizeText",
                        fontSize = 13.sp, lineHeight = 19.sp, color = c.textSecondary
                    )
                    if (info.notes.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        /*
                         * 更新说明可能很长（2026-11-22 2.0 大版本是 6 条）：
                         * 高度随内容长，最多 300dp；超出后内容内部滚动，
                         * 右侧给一条 3dp 的细指示条（只有内容超高时才出现），
                         * 这样底部两个胶囊永远不会被顶出屏幕。
                         */
                        val notesScroll = rememberScrollState()
                        androidx.compose.foundation.layout.BoxWithConstraints(
                            Modifier.fillMaxWidth().heightIn(max = 300.dp)
                        ) {
                            val trackH = maxHeight
                            Text(
                                info.notes,
                                fontSize = 12.5.sp, lineHeight = 19.sp, color = c.textSecondary,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .verticalScroll(notesScroll)
                                    .padding(end = 10.dp)
                            )
                            if (notesScroll.maxValue > 0) {
                                // 轨道
                                Box(
                                    Modifier
                                        .align(Alignment.CenterEnd)
                                        .width(3.dp)
                                        .height(trackH)
                                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(2.dp))
                                        .background(c.divider.copy(alpha = 0.55f))
                                )
                                // 滑块：长度按 可见高度/总内容 估算，位置按滚动进度
                                val thumbH =
                                    (trackH * (trackH / (trackH + notesScroll.maxValue.dp)))
                                        .coerceAtLeast(26.dp)
                                val progress =
                                    notesScroll.value.toFloat() / notesScroll.maxValue.toFloat()
                                Box(
                                    Modifier
                                        .align(Alignment.TopEnd)
                                        .offset(y = (trackH - thumbH) * progress)
                                        .width(3.dp)
                                        .height(thumbH)
                                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(2.dp))
                                        .background(c.textTertiary.copy(alpha = 0.60f))
                                )
                            }
                        }
                    }
                    if (downloadMsg.isNotEmpty()) {
                        Spacer(Modifier.height(LsSpace.groupAfter))
                        Text(downloadMsg, fontSize = 12.5.sp, color = c.accentText)
                    }
                    if (info.url.isEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "更新源没有提供下载地址，请到下载页手动下载",
                            fontSize = 12.5.sp, lineHeight = 19.sp, color = c.textTertiary
                        )
                    }
                }
            },
            confirmButton = {
                if (updateState == UpdateUiState.DOWNLOADING) {
                    UpdateDownloadProgress(downloadProgress?.percent)
                } else TextButton(
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    onClick = {
                        if (updateState != UpdateUiState.DOWNLOADING) {
                            if (info.url.isEmpty()) {
                                showUpdateDialog = false
                            } else {
                                updateState = UpdateUiState.DOWNLOADING
                                downloadProgress = null
                                downloadMsg = "正在连接下载线路…"
                                val downloadHandler = android.os.Handler(android.os.Looper.getMainLooper())
                                // 后台线程下载，进度与最终结果都回主线程。
                                Thread {
                                    android.os.Process.setThreadPriority(
                                        android.os.Process.THREAD_PRIORITY_BACKGROUND
                                    )
                                    var downloadError = "下载失败，请稍后重试"
                                    val result: java.io.File? = try {
                                        UpdateChecker.downloadApk(context, info) { progress ->
                                            downloadHandler.post {
                                                downloadProgress = progress
                                                downloadMsg = progress.text()
                                            }
                                        }
                                    } catch (e: Exception) {
                                        downloadError = e.message ?: "下载失败，请稍后重试"
                                        null
                                    }
                                    downloadHandler.post {
                                        if (result == null) {
                                            downloadMsg = downloadError
                                            updateState = UpdateUiState.HAS_UPDATE
                                        } else {
                                            downloadMsg = ""
                                            downloadProgress = null
                                            updateState = UpdateUiState.IDLE
                                            showUpdateDialog = false
                                            installApk(result)
                                        }
                                    }
                                }.apply { name = "sheepskip-update-download" }.start()
                            }
                        }
                    }
                ) { Text("去下载") }
            },
            dismissButton = {
                TextButton(
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    onClick = { showUpdateDialog = false }
                ) { Text("稍后", color = c.choicePillText) }
            }
        )
    }

}

/** The existing dialog supplies the pill background/border; draw only its live progress. */
@Composable
private fun UpdateDownloadProgress(percent: Int?) {
    val c = ls
    val boundedPercent = percent?.coerceIn(0, 100)
    val fraction = boundedPercent?.div(100f)
    val fill = c.accentText.copy(alpha = 0.22f)
    Box(
        Modifier.fillMaxSize().clip(RoundedCornerShape(50)).semantics {
            progressBarRangeInfo = fraction?.let { ProgressBarRangeInfo(it, 0f..1f) }
                ?: ProgressBarRangeInfo.Indeterminate
        },
        contentAlignment = Alignment.Center
    ) {
        if (fraction != null) {
            Canvas(Modifier.matchParentSize()) {
                drawRect(fill, size = Size(size.width * fraction, size.height))
            }
        } else {
            // Animate only while the visible dialog has no reliable total size.
            val transition = rememberInfiniteTransition(label = "downloadUnknownTotal")
            val phase by transition.animateFloat(
                initialValue = -0.35f, targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(1200, easing = LinearEasing)),
                label = "downloadLoadingFill"
            )
            Canvas(Modifier.matchParentSize()) {
                val start = (phase * size.width).coerceAtLeast(0f)
                val end = ((phase + 0.35f) * size.width).coerceAtMost(size.width)
                drawRect(fill, topLeft = Offset(start, 0f), size = Size((end - start).coerceAtLeast(0f), size.height))
            }
        }
        Text(
            boundedPercent?.let { "下载中 $it%" } ?: "下载中…",
            color = c.accentText, fontSize = 14.sp, fontWeight = FontWeight.SemiBold
        )
    }
}

internal enum class OpenSourceLicense(val title: String, val assetPath: String) {
    LIBADB("LibADB · Apache-2.0 / BSD-3-Clause", "open_source/LibADB-COPYING.txt"),
    GKD("GKD · GPL-3.0", "open_source/GPL-3.0.txt"),
    SHIZUKU("Shizuku API · MIT", "open_source/Shizuku-MIT.txt"),
    SPAKE2("SPAKE2 · LGPL-3.0", "open_source/SPAKE2-LGPL-3.0.txt"),
    BOUNCY_CASTLE("Bouncy Castle · MIT", "open_source/BouncyCastle-LICENSE.html"),
    APACHE("Apache License 2.0", "open_source/Apache-2.0.txt"),
    AUXILIARY("辅助订阅来源与许可", "open_source/Auxiliary-Rules.txt")
}

@Composable
internal fun OpenSourceLicenseDialog(license: OpenSourceLicense, onDismiss: () -> Unit) {
    val c = ls
    val assets = LocalContext.current.assets
    val maxTextHeight = (LocalConfiguration.current.screenHeightDp.dp * 0.48f).coerceAtMost(420.dp)
    var licenseText by remember(license) { mutableStateOf<String?>(null) }
    LaunchedEffect(assets, license) {
        val text = withContext(Dispatchers.IO) {
            try {
                assets.open(license.assetPath).bufferedReader().use { it.readText() }
            } catch (_: java.io.IOException) {
                "无法读取随应用附带的许可证正文"
            }
        }
        licenseText = text
    }
    LsAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(license.title, color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
        text = {
            Text(
                text = licenseText ?: "正在读取许可证…",
                modifier = Modifier.fillMaxWidth().heightIn(max = maxTextHeight)
                    .verticalScroll(rememberScrollState()),
                fontSize = 13.sp, lineHeight = 20.sp, color = c.textSecondary
            )
        },
        confirmButton = { Text("关闭", color = c.accentText) },
        onConfirm = onDismiss
    )
}

private enum class KeepAliveRom(
    val label: String,
    val accessibilityPath: String,
    val autostartPath: String?,
    val backgroundPath: String,
    val recentsLock: String? = "长按羊跳跳卡片，或点卡片菜单，选择「锁定」（部分机型需下拉卡片）"
) {
    COLOROS("ColorOS", "其他设置 → 辅助功能 → 无障碍 → 已下载服务",
        "设置 → 应用 → 自启动，找到羊跳跳打开；同页的「关联启动」也建议允许",
        "应用详情 → 耗电管理，选「完全允许后台」或开启「允许后台活动」"),
    HYPEROS("澎湃OS / MIUI", "更多设置 → 无障碍 → 已下载的服务",
        "若应用详情没有此开关，到「设置 → 应用设置 → 授权管理 → 自启动」允许羊跳跳",
        "应用详情 → 省电策略，选择「无限制」"),
    ORIGINOS("vivo / iQOO", "快捷与辅助 → 无障碍 → 已下载服务",
        "若应用详情没有此开关，到「i管家 → 应用管理 → 权限管理 → 自启动」允许羊跳跳",
        "设置 → 电池 → 后台耗电管理，允许羊跳跳后台高耗电"),
    MAGICOS("华为 / 荣耀", "辅助功能 → 无障碍 → 已安装的服务",
        "若应用详情没有此开关，到「设置 → 应用 → 应用启动管理」，关闭自动管理并开启自启动和关联启动",
        "设置 → 应用 → 应用启动管理，关闭羊跳跳的自动管理，再允许后台活动"),
    FLYME("Flyme", "无障碍 → 已下载的服务",
        "若应用详情没有此开关，到「手机管家 → 权限管理 → 自启动」查看",
        "手机管家 → 权限管理 → 后台管理，允许羊跳跳后台运行"),
    SAMSUNG("One UI", "辅助功能 → 已安装的应用", null,
        "应用详情 → 电池，选择「不受限制」；如有休眠应用列表，也请检查羊跳跳不在其中",
        "点羊跳跳卡片顶部的应用图标，若菜单有「保持打开」就选择它"),
    OTHER("Android", "无障碍 → 已下载的服务", null,
        "应用详情 → 电池，若有「不受限制」或「允许后台运行」就开启", null);

    companion object {
        fun detect(manufacturer: String, brand: String, colorOsDetected: Boolean): KeepAliveRom {
            val device = "$manufacturer $brand".lowercase()
            return when {
                "meizu" in device || "flyme" in device -> FLYME
                colorOsDetected || "oppo" in device || "realme" in device -> COLOROS
                listOf("xiaomi", "redmi", "poco").any { it in device } -> HYPEROS
                "vivo" in device || "iqoo" in device -> ORIGINOS
                "honor" in device || "huawei" in device -> MAGICOS
                "samsung" in device -> SAMSUNG
                else -> OTHER
            }
        }
    }
}

/**
 * 检查更新的界面状态（2026-11-22）。
 *
 * IDLE 兼「还没查」与「查完无新版」两种情形 —— 两者界面表现一致（胶囊可点、无提示），
 * 不额外拆一个 NEVER_CHECKED，避免状态机无谓地变复杂。
 */
private enum class UpdateUiState { IDLE, CHECKING, HAS_UPDATE, DOWNLOADING }

private data class KeepAliveStatus(
    val authorized: Boolean,
    val batteryWhitelisted: Boolean,
    val backgroundRestricted: Boolean?
)

private enum class KeepAlivePrompt { AUTOMATION, HIDE_RECENTS }

@Composable
private fun KeepAliveSettings(
    settings: Settings,
    onForegroundServiceChange: (Boolean) -> Unit,
    onCompanionScope: () -> Unit,
    onScopedService: () -> Unit,
    onPrivilege: () -> Unit
) {
    val context = LocalContext.current
    val app = context.applicationContext
    val c = ls
    val scope = rememberCoroutineScope()
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val hasColorGuard = remember(app) { hasPaymentGuard(app) }
    val rom = remember(app, hasColorGuard) {
        val colorOsDetected = hasColorGuard || runCatching {
            @Suppress("DEPRECATION")
            app.packageManager.getPackageInfo("com.oplus.customize.coreapp", 0)
        }.isSuccess
        KeepAliveRom.detect(Build.MANUFACTURER, Build.BRAND, colorOsDetected)
    }
    var status by remember { mutableStateOf<KeepAliveStatus?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var expanded by remember { mutableStateOf(false) }
    val automation by com.sheepskip.app.priv.AutomationRuntime.status.collectAsState()
    val automationMode = com.sheepskip.app.priv.AutomationRuntime.isSelected(app)
    var modeBusy by remember { mutableStateOf(false) }
    var prompt by remember { mutableStateOf<KeepAlivePrompt?>(null) }
    var recentsBusy by remember { mutableStateOf(false) }
    settings.revision.intValue
    val hidden = settings.hideFromRecents

    DisposableEffect(app, lifecycle) {
        val lifecycleObserver = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) refresh++
        }
        val resolver = app.contentResolver
        val secureObserver = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) refresh++
            }
        }
        listOf(
            android.provider.Settings.Secure.ACCESSIBILITY_ENABLED,
            android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).forEach { key ->
            runCatching {
                resolver.registerContentObserver(android.provider.Settings.Secure.getUriFor(key), false, secureObserver)
            }
        }
        lifecycle.addObserver(lifecycleObserver)
        onDispose {
            lifecycle.removeObserver(lifecycleObserver)
            resolver.unregisterContentObserver(secureObserver)
        }
    }
    LaunchedEffect(app, refresh) {
        status = withContext(Dispatchers.IO) {
            KeepAliveStatus(
                A11yRestore.isMainAuthorized(app),
                isBatteryWhitelisted(app),
                if (Build.VERSION.SDK_INT >= 28) runCatching {
                    app.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted
                }.getOrNull() else null
            )
        }
    }

    fun updateRecents(hide: Boolean) {
        if (recentsBusy) return
        recentsBusy = true
        scope.launch {
            try {
                val applied = withContext(Dispatchers.IO) {
                    RecentsVisibility.update(app, settings, hide)
                }
                if (!applied) Toast.makeText(context, "系统未能更改最近任务显示", Toast.LENGTH_SHORT).show()
            } finally {
                recentsBusy = false
            }
        }
    }

    SectionHeader("保活运行", hint = rom.label)
    Spacer(Modifier.height(LsSpace.groupAfter))
    LSCard {
        SettingRow(
            title = "工作模式",
            subtitle = if (automationMode) automation.message else "默认启用无障碍服务模式（推荐）",

            trailing = {
                Box {
                    Row(
                        Modifier.clickable { expanded = true }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(if (modeBusy || automation.busy) "正在切换" else if (automationMode) "自动化" else "无障碍服务", fontSize = 13.sp, color = c.accentText)
                        Icon(Icons.Filled.ExpandMore, "选择工作模式", Modifier.size(18.dp), tint = c.accentText)
                    }
                    com.sheepskip.app.ui.LsDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        com.sheepskip.app.ui.LsMenuChoice(text = "无障碍服务", selected = !automationMode,
                            enabled = !modeBusy && !automation.busy, onClick = {
                                expanded = false
                                if (automationMode) {
                                    modeBusy = true
                                    com.sheepskip.app.priv.AutomationRuntime.useAccessibility(app) { ok ->
                                        modeBusy = false
                                        if (!ok) openAccessibilitySettings(context)
                                    }
                                }
                            })
                        com.sheepskip.app.ui.LsMenuChoice(text = "自动化", selected = automationMode,
                            enabled = !modeBusy && !automation.busy, onClick = {
                                expanded = false
                                prompt = KeepAlivePrompt.AUTOMATION
                            })
                    }
                }
            },
            onClick = { expanded = true }
        )
        LSHorizontalDivider()
        val authorized = status?.authorized
        SettingRow(
            title = "无障碍服务",
            subtitle = if (automationMode) "会关闭普通无障碍服务；纯伴生由自动化模式管理，请勿手工开启" else when (authorized) {
                true -> "无障碍服务已开启"
                false -> "设置 → ${rom.accessibilityPath} → 羊跳跳。若开关不可用，请前往设置 → 常见问题自查。解决不了再反馈"
                null -> "正在读取系统设置…"
            },
            leading = { StatusDot(authorized == true, neutral = authorized == null) },
            trailing = {
                if (automationMode) NeutralPill("无需开启", small = true)
                else when (authorized) {
                    true -> NeutralPill("已启用", small = true)
                    false -> GreenPill("去设置", { openAccessibilitySettings(context) }, small = true)
                    null -> Unit
                }
            },
            onClick = { openAccessibilitySettings(context) }
        )
        rom.recentsLock?.let { path ->
            LSHorizontalDivider()
            SettingRow(
                title = "最近任务锁定羊跳跳",
                subtitle = if (hidden) "后台隐藏已开启。请先关闭隐藏，再到最近任务锁定羊跳跳"
                else "在「最近任务」长按羊跳跳卡片，或点卡片菜单，选择「锁定」（部分机型是下拉卡片）。锁定可避免一键清理掉状态"
            )
        }
        rom.autostartPath?.let { path ->
            LSHorizontalDivider()
            SettingRow(
                title = "允许自启动",
                subtitle = path,
                trailing = {
                    GreenPill("去设置", {
                        if (!openAutoStartSettings(context) && rom == KeepAliveRom.COLOROS) {
                            Toast.makeText(context, "请到 设置 → 应用 → 自启动 中允许羊跳跳", Toast.LENGTH_LONG).show()
                        }
                    }, small = true)
                }
            )
        }
        LSHorizontalDivider()
        SettingRow(
            title = "完全允许后台",
            subtitle = rom.backgroundPath + " 否则可能被杀后台",
            trailing = { GreenPill("去设置", { openAppDetails(context) }, small = true) }
        )
        LSHorizontalDivider()
        SettingRow(
            title = "电池优化白名单",
            subtitle = "减少系统电池优化对后台运行的限制",
            leading = { StatusDot(status?.batteryWhitelisted == true, neutral = status == null) },
            trailing = {
                if (status?.batteryWhitelisted == true) NeutralPill("已豁免", small = true)
                else if (status != null) GreenPill("去设置", { requestBatteryWhitelist(context) }, small = true)
            }
        )
        if (rom == KeepAliveRom.COLOROS && hasColorGuard) {
            LSHorizontalDivider()
            SettingRow(
                title = "支付保护里「信任此应用」",
                subtitle = "手机管家 → 支付保护 → 检测到羊跳跳 → 点「信任此应用」。不进白名单，支付APP会提示风险，可能直接拒绝运行",
                trailing = {
                    GreenPill("去手机管家", {
                        if (!openPaymentGuard(context)) {
                            Toast.makeText(context, "请手动打开手机管家 → 支付保护", Toast.LENGTH_LONG).show()
                        }
                    }, small = true)
                }
            )
        } else if (rom == KeepAliveRom.FLYME) {
            LSHorizontalDivider()
            SettingRow(
                title = "支付保护设置",
                subtitle = "在支付保护中关闭对羊跳跳的检测",
                trailing = {
                    GreenPill("去查看", {
                        val opened = runCatching {
                            val entry = context.packageManager.getLaunchIntentForPackage("com.meizu.safe")
                                ?: return@runCatching false
                            context.startActivity(entry.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            true
                        }.getOrDefault(false)
                        if (!opened) Toast.makeText(context, "请手动打开手机管家 → 设置 → 支付保护", Toast.LENGTH_LONG).show()
                    }, small = true)
                }
            )
        }
    }

    Spacer(Modifier.height(LsSpace.groupBefore))
    SectionHeader("增强保活", hint = "增强后台运行的稳定性")
    Spacer(Modifier.height(LsSpace.groupAfter))
    LSCard {
        SettingRow(
            title = "前台服务",
            subtitle = if (automationMode) "自动化运行时必须保留静默通知，无法关闭"
                else "开启后会常驻通知栏，可降低被系统回收的概率，可能增加耗电",
            trailing = { LSSwitch(checked = automationMode || settings.foregroundService,
                interactive = !automationMode, onCheckedChange = onForegroundServiceChange) }
        )
        LSHorizontalDivider()
        SettingRow(
            title = "后台隐藏",
            subtitle = "在最近任务隐藏羊跳跳。与任务锁定二选一，开启前请先解除锁定",
            trailing = {
                LSSwitch(checked = hidden) { hide ->
                    if (!recentsBusy) {
                        if (hide) prompt = KeepAlivePrompt.HIDE_RECENTS else updateRecents(false)
                    }
                }
            }
        )
        LSHorizontalDivider()
        SettingRow(
            title = "特权服务",
            subtitle = "解锁更多权限，保活更稳定",
            trailing = { Icon(Icons.Outlined.ChevronRight, null, tint = c.textSecondary) },
            onClick = onPrivilege
        )
        LSHorizontalDivider()
        SettingRow(title = if (automationMode) "暂停伴生" else "局部关闭",
            subtitle = "已选择 ${settings.serviceScopeApps().size} 个应用 · 两种模式共用名单",
            trailing = { Icon(Icons.Outlined.ChevronRight, null, tint = c.textTertiary) },
            onClick = if (automationMode) onCompanionScope else onScopedService)
    }

    when (prompt) {
        KeepAlivePrompt.AUTOMATION -> KeepAliveDialog("启用自动化",
            "自动化模式需要 WSS 权限，执行同一套规则库，结合伴生暂停名单，可以在一定程度上规避被部分应用检测到无障碍而无法使用的问题。\n\n运行期间会停用羊跳跳的无障碍服务，在通知栏常驻一条静默通知",
            "启用", { prompt = null }, {
                modeBusy = true
                com.sheepskip.app.priv.AutomationRuntime.start(app) { ok ->
                    modeBusy = false
                    if (!ok) Toast.makeText(context, com.sheepskip.app.priv.AutomationRuntime.status.value.message, Toast.LENGTH_LONG).show()
                    refresh++
                }
            })
        KeepAlivePrompt.HIDE_RECENTS -> KeepAliveDialog("先解除最近任务锁定",
            "无法检测任务锁定状态，如果羊跳跳已锁定，请先在最近任务中手动解锁",
            "已解锁或未锁定", { prompt = null }, { updateRecents(true) })
        null -> Unit
    }
}

@Composable
private fun KeepAliveDialog(
    title: String,
    description: String,
    confirm: String,
    onDismiss: () -> Unit,
    onConfirm: (() -> Unit)? = null
) {
    val c = ls
    LsAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
        text = { Text(description, color = c.textSecondary, fontSize = 13.sp, lineHeight = 20.sp) },
        confirmButton = { Text(confirm, color = c.accentText) },
        onConfirm = { onDismiss(); onConfirm?.invoke() },
        dismissButton = if (onConfirm == null) null else { { Text("取消") } }
    )
}
