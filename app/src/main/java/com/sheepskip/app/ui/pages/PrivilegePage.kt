package com.sheepskip.app.ui.pages

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Check
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import com.sheepskip.app.priv.AdbPairInput
import com.sheepskip.app.priv.WirelessDebuggingSettings
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sheepskip.app.priv.AdbDiscovery
import com.sheepskip.app.priv.AdbKey
import com.sheepskip.app.priv.AdbPairService
import com.sheepskip.app.priv.BrandSetup
import com.sheepskip.app.priv.CommandRegistry
import com.sheepskip.app.priv.Privilege
import com.sheepskip.app.priv.PrivilegeService
import com.sheepskip.app.ui.LsAlertDialog
import com.sheepskip.app.ui.*
import com.sheepskip.app.ui.theme.LsSpace
import com.sheepskip.app.ui.theme.ls
import androidx.compose.material.icons.outlined.Info
import com.sheepskip.app.ui.lsEdge
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import rikka.shizuku.Shizuku

internal fun formatSetupCommandResult(title: String, result: Privilege.Result): String {
    val status = if (result.ok) "执行成功" else "执行失败" +
        if (result.exitCode >= 0) "（返回码 ${result.exitCode}）" else ""
    val detail = (result.error?.takeIf { it.isNotBlank() } ?: result.output).trim().take(200)
    return "$title：$status" + if (detail.isNotEmpty()) "\n$detail" else ""
}

@Composable
internal fun SetupCommandCard(cmd: BrandSetup.SetupCommand, busy: Boolean,
    onRun: (String, String) -> Unit, onCopy: (String) -> Unit) {
    val c = ls
    LSCard(padding = 12.dp) {
        Text(cmd.title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.textPrimary)
        cmd.note?.let {
            Spacer(Modifier.height(3.dp))
            Text(it, fontSize = 11.sp, lineHeight = 16.sp, color = c.textSecondary)
        }
        Spacer(Modifier.height(LsSpace.groupAfter))
        CommandLine(cmd.displayCommand, onCopy = { onCopy(cmd.displayCommand) })
        Spacer(Modifier.height(LsSpace.groupAfter))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(LsSpace.groupAfter),
            verticalArrangement = Arrangement.spacedBy(LsSpace.groupAfter)) {
            GreenPill(if (busy) "执行中" else "执行",
                onClick = { if (!busy) onRun(cmd.title, cmd.command) }, small = true)
            cmd.restoreCommand?.let { restore ->
                GreenPill("恢复", onClick = { if (!busy) onRun("恢复无障碍提醒弹窗", restore) }, small = true)
            }
            GreenPill("复制", onClick = { onCopy(cmd.displayCommand) }, small = true)
        }
    }
}

/**
 * 特权服务页。
 *
 * 形态参照 GKD 的 priv 模块（「特权服务」页）：状态卡 + 通道页签 + 启动 + 启动日志。
 * 下面的「一键配置」是羊跳跳自己的东西：按机型品牌给出**有针对性**的系统命令。
 */
@Composable
fun PrivilegePage(onBack: () -> Unit, modifier: Modifier = Modifier, manualPairing: Boolean = false) {
    val c = ls
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val main = remember { Handler(Looper.getMainLooper()) }
    var tab by remember { mutableStateOf(0) }
    var showIntro by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var lastResult by remember { mutableStateOf<String?>(null) }
    var showWssHelp by remember { mutableStateOf(false) }
    val stopSource = PrivilegeService.stoppableSource
    val canStop = stopSource != null
    val stopLabel = if (stopSource == "ADB") "停止无线 ADB 服务" else "断开 Shizuku 连接"
    var showStopAsk by remember(stopSource) { mutableStateOf(false) }
    val setupCmds = remember { BrandSetup.commands() }
    // Observe the current connection, never infer a grant from installed KSU or saved markers.
    val rootServer by priv.kit.core.Privilege.serverState.collectAsStateWithLifecycle()
    var resumeEpoch by remember { mutableIntStateOf(0) }
    val rootAuthorized = remember(rootServer, resumeEpoch) {
        rootServer?.let { it.uid == 0 && it.lifecycleBinder.isBinderAlive } == true
    }
    val rootStopped = PrivilegeService.stoppedByUser
    val pendingShell = !rootStopped && !PrivilegeService.running && rootServer?.let {
        it.uid == 2000 && it.lifecycleBinder.isBinderAlive
    } == true
    LaunchedEffect(rootServer, resumeEpoch) {
        PrivilegeService.refreshAdbState()
        PrivilegeService.reconcileLocalShell(context)
    }
    val rootStartBlocked = rootAuthorized && !rootStopped
    val showRootAuthorization = rootAuthorized &&
        (PrivilegeService.source == null || PrivilegeService.source == "Root")
    LaunchedEffect(context) { Privilege.autoGrantWriteSecure(context, "activity_resume") }

    val lifecycleOwner = LocalLifecycleOwner.current
    var shizukuState by remember { mutableStateOf(Privilege.shizukuState()) }
    DisposableEffect(lifecycleOwner) {
        val onReceived = Shizuku.OnBinderReceivedListener { shizukuState = Privilege.shizukuState() }
        val onDead = Shizuku.OnBinderDeadListener { shizukuState = Privilege.shizukuState() }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeEpoch++
                shizukuState = Privilege.shizukuState()
                PrivilegeService.refreshAdbState()
            }
        }
        Shizuku.addBinderReceivedListener(onReceived)
        Shizuku.addBinderDeadListener(onDead)
        lifecycleOwner.lifecycle.addObserver(observer)
        shizukuState = Privilege.shizukuState()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            Shizuku.removeBinderDeadListener(onDead)
            Shizuku.removeBinderReceivedListener(onReceived)
        }
    }

    BackHandler { onBack() }

    fun startRoot() {
        if (busy || PrivilegeService.adbStarting || rootStartBlocked) return
        busy = true
        PrivilegeService.startRoot(context) { main.post { busy = false } }
    }

    fun startShizuku() {
        if (busy || PrivilegeService.adbStarting) return
        if (shizukuState != Privilege.ShizukuState.AUTHORIZED) {
            PrivilegeService.log("请先在 Shizuku 页签完成启动与授权")
            return
        }
        busy = true
        Thread {
            PrivilegeService.startShizuku(context) { main.post { busy = false } }
        }.apply { name = "privilege-shizuku-start" }.start()
    }

    val startAdbPermissions = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (AdbDiscovery.hasLocalNetworkPermission(context)) PrivilegeService.startAdb(context)
        else PrivilegeService.log("ADB 所需本地网络权限未允许，请允许后重试")
    }

    fun startSelectedChannel() {
        if (busy || PrivilegeService.adbStarting) return
        when (tab) {
            0 -> {
                val missing = adbPermissions(context, pairing = false)
                if (missing.isEmpty()) PrivilegeService.startAdb(context)
                else startAdbPermissions.launch(missing.toTypedArray())
            }
            1 -> startRoot()
            2 -> startShizuku()
        }
    }

    fun runCommand(title: String, command: String, timeoutMs: Long = 20_000L) {
        if (busy) return
        if (BrandSetup.isGuideCommand(command) &&
            (!BrandSetup.isColorOs() || android.os.Process.myUid() / 100_000 != 0)) {
            lastResult = "此命令仅适用于 ColorOS 主用户，未执行"
            PrivilegeService.log(lastResult!!)
            return
        }
        busy = true
        lastResult = null
        val channel = when (PrivilegeService.source) {
            "Root" -> Privilege.Channel.ROOT
            "Shizuku" -> Privilege.Channel.SHIZUKU
            "ADB" -> Privilege.Channel.ADB
            else -> Privilege.Channel.NONE
        }
        if (channel == Privilege.Channel.NONE) {
            busy = false
            lastResult = "请先启动无线 ADB、Root 或 Shizuku，再执行配置命令"
            PrivilegeService.log(lastResult!!)
            return
        }
        Thread {
            val r = if (command == BrandSetup.WSS_COMMAND) {
                runCatching { Privilege.grantWss(context, channel, timeoutMs) }.getOrElse {
                    Privilege.Result(false, -1, "", channel, "WSS 权限核验未完成，请检查特权连接后重试")
                }
            } else BrandSetup.verifyGuideResult(command, Privilege.exec(context, channel, command, timeoutMs)) {
                context.packageManager.getComponentEnabledSetting(
                    checkNotNull(android.content.ComponentName.unflattenFromString(BrandSetup.A11Y_GUIDE_COMPONENT)))
            }
            main.post {
                busy = false
                lastResult = if (BrandSetup.needsXiaomiWssHelp(command, r)) {
                    showWssHelp = true
                    "WSS 授权未生效，请检查当前通道的授权能力和开发者选项。"
                } else formatSetupCommandResult(title, r)
                PrivilegeService.log(lastResult!!)
            }
        }.start()
    }

    val scroll = rememberScrollState()
    SubpageHeader("特权服务", onBack, scroll, modifier, trailing = {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(50))
                    .background(c.card)
                    .lsEdge(RoundedCornerShape(50))
                    .clickable { showIntro = true },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Outlined.Info,
                    contentDescription = "说明",
                    tint = c.textPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }
    }) { top ->
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(scroll)
                .padding(top = top)
                .padding(horizontal = 16.dp)
        ) {
            SubpageIntro("若已经完全允许后台运行、允许自启动，系统还是会杀进程、重启掉无障碍，或要使用自动化模式，均可开启特权服务，一键执行内置的ADB指令，增强应用保活能力。")

            // ---- 状态卡 ----
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = if (PrivilegeService.running || showRootAuthorization) c.accentSoft else c.card
            ) {
                Row(
                    Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (pendingShell) "本地服务待验证"
                            else if (showRootAuthorization) (if (rootStopped) "已停止" else "Root 服务已连接")
                            else if (PrivilegeService.source == "Root") "Root 服务未连接" else PrivilegeService.stateText(),
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = c.textPrimary
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            if (pendingShell) "检测到本地进程，可通过原通道验证连接"
                            else if (showRootAuthorization) {
                                if (rootStopped) "已暂停自动准备" else "授权状态以 Root 管理器为准"
                            } else if (PrivilegeService.source == "Root") "当前连接已失效" else PrivilegeService.sourceText(),
                            fontSize = 12.sp,
                            color = c.textSecondary
                        )
                    }
                    val rootReadyWithoutStart = tab == 1 && rootStartBlocked && !PrivilegeService.running
                    val canStart = !PrivilegeService.running && !rootReadyWithoutStart && tab != 3
                    val controlEnabled = !busy && !PrivilegeService.adbStarting && (canStop || canStart)
                    Surface(
                        onClick = {
                            if (canStop && stopSource == PrivilegeService.stoppableSource) showStopAsk = true
                            else if (canStart && !PrivilegeService.running) startSelectedChannel()
                        },
                        enabled = controlEnabled,
                        modifier = Modifier.size(52.dp),
                        shape = CircleShape,
                        color = if (controlEnabled) c.actionPillBg else c.neutralPillBg,
                        border = androidx.compose.foundation.BorderStroke(1.dp, c.actionPillBorder)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                when {
                                    canStop -> Icons.Filled.Stop
                                    PrivilegeService.running || rootReadyWithoutStart -> Icons.Filled.Check
                                    else -> Icons.Filled.PlayArrow
                                },
                                contentDescription = when {
                                    canStop -> stopLabel
                                    rootReadyWithoutStart || (PrivilegeService.running && showRootAuthorization) -> "Root 服务已连接"
                                    PrivilegeService.running -> "特权服务已启动"
                                    tab == 3 -> "请在无线ADB、Root或Shizuku页签启动"
                                    else -> "启动特权服务"
                                },
                                tint = if (controlEnabled) c.accentText else c.textTertiary,
                                modifier = Modifier.size(30.dp)
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            SegmentedTabs(
                tabs = listOf("无线ADB", "Root", "Shizuku", "手动"),
                selected = tab,
                onSelect = { tab = it }
            )
            Spacer(Modifier.height(14.dp))

            // ---- 各页签 ----
            when (tab) {
                0 -> AdbTab(manualPairing)
                1 -> RootTab(
                    busy = busy,
                    authorized = rootAuthorized,
                    stopped = rootStopped,
                    onStart = { startRoot() }
                )
                3 -> ManualTab()
                else -> ExternalTab(
                    busy = busy,
                    state = shizukuState,
                    onStart = { startShizuku() },
                    onRequestPermission = {
                        Privilege.requestShizukuPermission { ok, msg ->
                            shizukuState = Privilege.shizukuState()
                            PrivilegeService.log("Shizuku 授权：$msg")
                            lastResult = msg
                            // 刚授权就顺手把写系统设置权限补上，不用用户再点一次工具按钮。
                            if (ok) com.sheepskip.app.priv.Privilege
                                .autoGrantWriteSecure(context, "shizuku_permission_granted")
                        }
                    },
                    onStartWithRoot = {
                        Thread {
                            Privilege.startShizukuWithRoot { ok, msg ->
                                main.post {
                                    PrivilegeService.log("Shizuku 启动：$msg")
                                    lastResult = msg
                                }
                            }
                        }.start()
                    }
                )
            }

            // ---- 启动日志（手动那一页不显示：命令是在电脑上跑的，我们这边不会有日志）----
            if (tab != 3) {
                Spacer(Modifier.height(16.dp))
                SectionHeader(
                    "启动日志",
                    hint = "最近 ${PrivilegeService.logs.size} 条",
                    trailing = {
                        Row {
                            IconButton(onClick = {
                                clipboard.setText(
                                    AnnotatedString(PrivilegeService.logs.joinToString("\n"))
                                )
                            }) {
                                Icon(
                                    Icons.Filled.ContentCopy,
                                    contentDescription = "复制日志",
                                    tint = c.textSecondary
                                )
                            }
                            IconButton(onClick = { PrivilegeService.clearLogs() }) {
                                Icon(
                                    Icons.Filled.Close,
                                    contentDescription = "清空",
                                    tint = c.textSecondary
                                )
                            }
                        }
                    }
                )
                LSCard(padding = 10.dp) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = c.background
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            if (PrivilegeService.logs.isEmpty()) {
                                Text(
                                    "还没有记录",
                                    fontSize = 12.sp,
                                    color = c.textSecondary
                                )
                            } else {
                                PrivilegeService.logs.forEach {
                                    Text(
                                        it,
                                        fontSize = 11.sp,
                                        lineHeight = 16.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = c.textSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // ---- 一键配置（按品牌的有针对性命令）----
            Spacer(Modifier.height(18.dp))
            SectionHeader("一键配置", hint = BrandSetup.brandLabel())
            Text(
                "已按本机加载内置指令，逐条执行即可。",
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = c.textSecondary
            )
            Spacer(Modifier.height(8.dp))
            setupCmds.forEach { cmd ->
                Spacer(Modifier.height(LsSpace.groupAfter))
                SetupCommandCard(cmd, busy, onRun = { title, command -> runCommand(title, command) },
                    onCopy = { clipboard.setText(AnnotatedString(it)) })
            }

            // ---- 自定义命令（设计文档：允许用户自行添加）----
            Spacer(Modifier.height(18.dp))
            SectionHeader("自定义命令", hint = "自己加的命令也要显式确认")
            CustomCommandSection(context)

            Spacer(Modifier.height(26.dp))
        }
    }

    if (showWssHelp) {
        val openDeveloperOptions: () -> Unit = {
            runCatching {
                context.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            }.onSuccess { showWssHelp = false }.onFailure {
                android.widget.Toast.makeText(context, "无法直接打开，请按提示手动进入开发者选项。", android.widget.Toast.LENGTH_LONG).show()
            }
        }
        LsAlertDialog(
            onDismissRequest = { showWssHelp = false },
            title = { Text("WSS 授权失败", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Text("当前通道无法授予 WSS 权限。请在「设置 → 更多设置 → 开发者选项」中检查「USB 调试（安全设置）」，它与普通 USB 调试是两个独立的开关。\n\n如果已经开启，可重新连接当前通道后重试，或使用已授权的其他通道。",
                    modifier = Modifier.verticalScroll(rememberScrollState()), fontSize = 14.sp,
                    lineHeight = 21.sp, color = c.textSecondary)
            },
            onConfirm = openDeveloperOptions,
            confirmButton = { TextButton(onClick = openDeveloperOptions) { Text("前往开发者选项", color = c.accent) } },
            dismissButton = { TextButton(onClick = { showWssHelp = false }) { Text("取消", color = c.textSecondary) } }
        )
    }

    if (showStopAsk && stopSource != null) {
        LsAlertDialog(
            onDismissRequest = { showStopAsk = false },
            title = { Text("$stopLabel？", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    if (stopSource == "Shizuku") "羊跳跳将停止使用 Shizuku，其他应用仍可使用。"
                    else "将断开无线 ADB 连接，已授予的权限会保留。",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = c.textSecondary
                )
            },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = {
                    showStopAsk = false
                    PrivilegeService.stop(stopSource)
                }) { Text(if (stopSource == "Shizuku") "断开" else "停止", color = c.accent) }
            },
            dismissButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = { showStopAsk = false }) { Text("取消", color = c.choicePillText) }
            }
        )
    }

    if (showIntro) {
        LsAlertDialog(
            onDismissRequest = { showIntro = false },
            title = { Text("特权服务", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "通过无线 ADB、Root 或 Shizuku 启动特权服务后，可以在本页一键执行 WSS 授权等ADB 指令，" +
                        "并为自动化模式、局部关闭和特权输入提供对应能力。手动页用于复制命令到电脑执行。\n\n" +
                        "无线 ADB 只连接本机，不需要另装 Shizuku。已配对且具备 WSS 时，可临时开启无线调试启动本地服务，启动后关回；原本开启则保持。" +
                        "断开连接后不会撤销已授予的 WSS 权限和其他权限。\n\n" +
                        "检测到可复用的 Root 通道后会自动准备权限，无需重复点击启动。特权输入按实际通道是否就绪判断，" +
                        "不以本页的启动按钮为前提。开机自愈脚本缺失或需要更新时先备份再安装，已有有效脚本不重复执行。",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = c.textSecondary
                )
            },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = { showIntro = false }) { Text("我知道了") }
            }
        )
    }
}

@Composable
private fun RootTab(busy: Boolean, authorized: Boolean, stopped: Boolean, onStart: () -> Unit) {
    val c = ls
    LSCard(padding = 14.dp) {
        Text(
            when {
                authorized && stopped -> "你已停止特权通道，自动准备已暂停。"
                authorized -> "当前 Root 服务仍连接。撤销授权后，已启动的服务可能仍在运行。授权状态以 Root 管理器为准。"
                else -> "尚未确认当前可用的 Root 通道。首次可点击启动，在 Root 管理器中允许授权；历史授权记录不代表当前仍可用。"
            },
            fontSize = 12.sp,
            lineHeight = 18.sp,
            color = c.textSecondary
        )
        Spacer(Modifier.height(LsSpace.groupAfter))
        PrimaryButton(
            when {
                busy -> "处理中"
                authorized && !stopped -> "已连接"
                stopped -> "恢复服务"
                else -> "启 动"
            },
            enabled = !busy && (!authorized || stopped), onClick = onStart)
        Spacer(Modifier.height(LsSpace.groupAfter))
        Text(
            "检测到可用 Root 通道后，自动检查 WSS、本包受限设置和支持的开机脚本；脚本需要更新时先备份，已有有效脚本不重复执行。特权输入是否就绪按实际输入通道判断，不以本页按钮为前提。",
            fontSize = 12.sp, lineHeight = 18.sp, color = c.textSecondary
        )
    }
}

@Composable
private fun AdbTab(manualPairing: Boolean = false) {
    val c = ls
    val context = LocalContext.current
    var fingerprint by remember { mutableStateOf<String?>(null) }
    var showPair by remember { mutableStateOf(false) }
    var pairHint by remember { mutableStateOf<String?>(null) }
    var hintNeedsAdb by remember { mutableStateOf(false) }
    LaunchedEffect(hintNeedsAdb, PrivilegeService.running, PrivilegeService.source) {
        if (hintNeedsAdb && (!PrivilegeService.running || PrivilegeService.source != "ADB")) {
            hintNeedsAdb = false
            pairHint = "ADB 本地服务已断开或已切换通道"
        }
    }
    val pairPrefs = remember { context.getSharedPreferences("adb_pairing", Context.MODE_PRIVATE) }
    var adbPaired by remember { mutableStateOf(pairPrefs.getBoolean("paired", false)) }
    val main = remember { Handler(Looper.getMainLooper()) }
    var showPairHelp by remember { mutableStateOf(false) }
    var showManualPair by rememberSaveable { mutableStateOf(manualPairing) }
    var showNetworkTrust by remember { mutableStateOf(false) }
    var resumePairAfterNetwork by rememberSaveable { mutableStateOf(false) }
    var networkNextStep by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingPairing by remember { mutableStateOf(false) }
    var pendingHotspot by remember { mutableStateOf(false) }
    fun offerHotspot(lost: Network? = null) = WirelessDebuggingSettings.HOTSPOT_ENABLED &&
        WirelessDebuggingSettings.offerHotspotEntry(
            android.os.Build.VERSION.SDK_INT, WirelessDebuggingSettings.wifiConnected(context, lost)
        )
    var offlineHotspot by remember { mutableStateOf(offerHotspot()) }
    val hotspotRunning = AdbPairService.hotspotRunning
    val permissions = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val action = pendingAction
        pendingAction = null
        if (action == null) return@rememberLauncherForActivityResult
        val requiredGranted = if (pendingPairing || pendingHotspot) {
            adbPermissions(context, pairing = pendingPairing, hotspot = pendingHotspot).isEmpty()
        } else AdbDiscovery.hasLocalNetworkPermission(context)
        if (requiredGranted) action()
        else pairHint = "ADB 所需权限未允许；请在系统应用权限中允许后重试。"
    }
    // 权限对话框只由用户主动配对或启动触发。
    fun withAdbPermissions(pairing: Boolean = false, hotspot: Boolean = false, action: () -> Unit) {
        if (pendingAction != null) return
        val missing = adbPermissions(context, pairing, hotspot)
        if (missing.isEmpty()) action()
        else {
            pendingPairing = pairing
            pendingHotspot = hotspot
            pendingAction = action
            permissions.launch(missing.toTypedArray())
        }
    }
    fun beginPairing() {
        if (android.os.Build.VERSION.SDK_INT < 30) {
            pairHint = "系统无线调试配对需要 Android 11 或更新版本。"
            return
        }
        networkNextStep = false
        withAdbPermissions(pairing = true) {
            val request = if (WirelessDebuggingSettings.needsNetworkConfirmation(context)) {
                WirelessDebuggingSettings.requestNetworkConfirmation(context)
            } else WirelessDebuggingSettings.NetworkRequest.READY
            when (request) {
                WirelessDebuggingSettings.NetworkRequest.READY -> {
                    AdbPairService.start(context)
                    showPair = true
                }
                WirelessDebuggingSettings.NetworkRequest.REQUESTED -> {
                    // 系统负责真正的网络信任弹窗，不用应用弹窗遮住它，也不轮询开关。
                    networkNextStep = true
                    pairHint = "已请求系统开启无线调试，请在系统弹窗中确认当前网络。取消后可再次点击配对。"
                    AdbPairService.start(context, restoreWireless = true)
                }
                WirelessDebuggingSettings.NetworkRequest.OPEN_SETTINGS -> showNetworkTrust = true
            }
        }
    }
    fun beginHotspot() {
        networkNextStep = false
        withAdbPermissions(pairing = true, hotspot = true) {
            offlineHotspot = offerHotspot()
            if (offlineHotspot) {
                pairHint = "正在申请临时本地热点…"
                AdbPairService.start(context, hotspot = true)
            } else {
                pairHint = "网络状态已变化，请重新选择配对或启动。"
            }
        }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) {
                offlineHotspot = offerHotspot()
                adbPaired = pairPrefs.getBoolean("paired", false)
                PrivilegeService.refreshAdbState()
                if (resumePairAfterNetwork) {
                    resumePairAfterNetwork = false
                    if (!WirelessDebuggingSettings.needsNetworkConfirmation(context)) {
                        AdbPairService.start(context)
                        showPair = true
                    } else {
                        pairHint = "系统无线调试尚未开启，可再次点击配对并确认网络；不会记住本次取消。"
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        val manager = if (WirelessDebuggingSettings.HOTSPOT_ENABLED && android.os.Build.VERSION.SDK_INT >= 33)
            context.getSystemService(ConnectivityManager::class.java) else null
        val wifiChanged = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                offlineHotspot = !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && offerHotspot()
            }
            override fun onLost(network: Network) {
                // ConnectivityManager 的同步快照此时可能仍含刚断开的网络。
                offlineHotspot = offerHotspot(lost = network)
            }
        }
        val observingWifi = manager != null && android.os.Build.VERSION.SDK_INT >= 33 && runCatching {
            val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
            manager.registerNetworkCallback(request, wifiChanged, main)
        }.isSuccess
        offlineHotspot = offerHotspot()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (observingWifi) runCatching { manager.unregisterNetworkCallback(wifiChanged) }
            pendingAction = null
        }
    }

    // 页面不另起发现，配对服务和启动流程各自管理一次性 NSD。
    /*
     * 配对服务（前台服务 + 常驻通知）把进展和结果用广播发回来，
     * 这里接收后更新界面上的提示。
     */
    DisposableEffect(Unit) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, i: android.content.Intent?) {
                val title = i?.getStringExtra(AdbPairService.EXTRA_STATUS) ?: return
                val text = i.getStringExtra(AdbPairService.EXTRA_TEXT).orEmpty()
                hintNeedsAdb = title == "ADB 已启动"
                pairHint = if (text.isBlank() || text == title) title else "$title：$text"
                // 配对成功后把「无线调试 未配对」那行改掉
                if (title.contains("配对成功")) adbPaired = true
                if (AdbPairService.hotspotRunning && i.getBooleanExtra(AdbPairService.EXTRA_OPEN_WIRELESS_SETTINGS, false)) {
                    showNetworkTrust = true
                }
            }
        }
        val filter = android.content.IntentFilter(AdbPairService.EVENT)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(
                receiver, filter, android.content.Context.RECEIVER_NOT_EXPORTED
            )
        } else {
            context.registerReceiver(receiver, filter)
        }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    DisposableEffect(Unit) {
        var active = true
        Thread {
            val ok = AdbKey.ensure(context)
            main.post { if (active) fingerprint = if (ok) AdbKey.fingerprint() else "密钥生成失败，请查看配对结果" }
        }.apply { name = "adb-key-load" }.start()
        onDispose { active = false }
    }

    LSCard(padding = 14.dp) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("设备指纹", modifier = Modifier.weight(1f), fontSize = 14.sp, color = c.textPrimary)
            GreenPill("使用说明", onClick = { showPairHelp = true }, small = true)
        }
        Spacer(Modifier.height(2.dp))
        Text(
            fingerprint ?: "正在生成…",
            fontSize = 11.sp,
            lineHeight = 16.sp,
            fontFamily = FontFamily.Monospace,
            color = c.textPrimary
        )
        Spacer(Modifier.height(LsSpace.groupAfter))
        LSHorizontalDivider()
        Spacer(Modifier.height(LsSpace.groupAfter))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("无线调试", modifier = Modifier.weight(1f), fontSize = 14.sp, color = c.textPrimary)
            Surface(
                shape = RoundedCornerShape(50),
                color = c.actionPillBg,
                border = androidx.compose.foundation.BorderStroke(1.dp, c.actionPillBorder)
            ) {
                Text(if (adbPaired) "已配对" else "未配对",
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = c.accentText)
            }
        }
        Spacer(Modifier.height(LsSpace.card))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(LsSpace.groupAfter)) {
            PrimaryButton(
                when {
                    hotspotRunning -> "停止热点"
                    offlineHotspot -> "启动热点"
                    else -> "1、配对"
                },
                modifier = Modifier.weight(1f),
                enabled = hotspotRunning || (!PrivilegeService.adbStarting && pendingAction == null),
                onClick = {
                    pairHint = null
                    offlineHotspot = offerHotspot()
                    when {
                        hotspotRunning -> AdbPairService.stop(context)
                        offlineHotspot -> beginHotspot()
                        else -> beginPairing()
                    }
                }
            )
            PrimaryButton(
                if (PrivilegeService.adbStarting) "2、启动中…" else if (PrivilegeService.running && PrivilegeService.source == "ADB") "2、已启动 · 断开" else "2、启动",
                modifier = Modifier.weight(2f), enabled = !PrivilegeService.adbStarting && !hotspotRunning,
                onClick = {
                    if (PrivilegeService.running && PrivilegeService.source == "ADB") {
            com.sheepskip.app.priv.stopSelectedPrivilege(
                PrivilegeService.running, PrivilegeService.source, PrivilegeService.adbStarting,
                stop = { PrivilegeService.stop("ADB") }, stopAdb = { PrivilegeService.stopAdb() })
            pairHint = if (PrivilegeService.stoppedByUser) "特权服务已停止，不会自动恢复连接" else "ADB 已断开"
                    } else {
                        withAdbPermissions {
                            pairHint = "正在启动 ADB…"
                            PrivilegeService.startAdb(context) { ok, message -> hintNeedsAdb = ok; pairHint = message }
                        }
                    }
                }
            )
        }
        if (networkNextStep) {
            Spacer(Modifier.height(LsSpace.groupAfter))
            Text("已提交开启请求。如出现系统网络确认，请先完成；随后在系统开发者选项的「无线调试」中选择「使用配对码配对设备」，再从通知输入。取消后可再次点「配对」。",
                fontSize = 12.sp, lineHeight = 18.sp, color = c.textSecondary)
        }
        pairHint?.let {
            Spacer(Modifier.height(LsSpace.groupAfter))
            Text(it, fontSize = 11.sp, lineHeight = 17.sp, color = c.textSecondary)
        }
    }

    if (showNetworkTrust) {
        AdbNetworkTrustDialog(
            onDismiss = {
                showNetworkTrust = false
                if (hotspotRunning) AdbPairService.stop(context)
            },
            onOpenSettings = {
                showNetworkTrust = false
                resumePairAfterNetwork = !hotspotRunning
                if (!WirelessDebuggingSettings.open(context)) {
                    resumePairAfterNetwork = false
                    pairHint = "无法打开系统设置，请手动进入开发者选项，开启无线调试。"
                }
            }
        )
    }

    if (showManualPair && android.os.Build.VERSION.SDK_INT >= 30) {
        AdbManualPairDialog(
            onDismiss = { showManualPair = false },
            onSubmit = { input ->
                withAdbPermissions(pairing = true) {
                    AdbPairService.submit(context, input)
                    showManualPair = false
                    pairHint = "已提交手动配对，请查看配对结果。"
                }
            }
        )
    }

    if (showPair) {
        LsAlertDialog(
            onDismissRequest = { showPair = false },
            title = { Text("无线调试配对", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
                    Text(
                        pairHint ?: "配对通知已开启，请开启ADB无线调试。",
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = c.textSecondary
                    )
                    Spacer(Modifier.height(12.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = c.background
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text(
                                "如何输入配对码",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = c.textPrimary
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "1. 点击下方「开发者选项」，打开「无线调试」并进入。\n" +
                                    "2. 如出现网络确认，请点击允许；需要系统记住时勾选「始终允许在此网络上」。\n" +
                                    "3. 选择「使用配对码配对设备」，保持六位配对码窗口打开。\n" +
                                    "4. 下拉通知栏，点「输入配对码」提交六位数字。未发现服务时，可输入「配对端口 配对码」（空格分隔），或点通知中的「手动配对」。\n\n" +
                                    "使用配对码窗口中的端口，不是无线调试首页的连接端口。",
                                fontSize = 11.sp,
                                lineHeight = 17.sp,
                                color = c.textSecondary
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = {
                    showPair = false
                    com.sheepskip.app.priv.WirelessDebuggingSettings.open(context)
                }) { Text("前往开发者选项", color = c.accent) }
            },
            dismissButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = {
                    AdbPairService.stop(context)
                    showPair = false
                }) { Text("取消", color = c.choicePillText) }
            },
            onConfirm = {
                showPair = false
                com.sheepskip.app.priv.WirelessDebuggingSettings.open(context)
            },
            onDismissClick = {
                AdbPairService.stop(context)
                showPair = false
            }
        )
    }

    if (showPairHelp) {
        LsAlertDialog(
            onDismissRequest = { showPairHelp = false },
            title = { Text("无线调试配对", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "内置的无线ADB调试能力与Shizuku完全相同，两者操作流一样，使用任意一个即可。\n\n" +
                        "1. 连接 Wi-Fi 后点击「配对」，按系统提示开启无线调试并允许当前网络。\n" +
                        "2. 当前无线调试已开启时不再提示；系统已记住的网络可直接启用。首次确认时可勾选「始终允许在此网络上」，再选择「使用配对码配对设备」。\n" +
                        "3. 保持配对码窗口打开，下拉通知栏输入六位配对码。若未发现服务，输入「配对端口 配对码」（空格分隔），或点通知中的「手动配对」打开表单。\n" +
                        "4. 通知显示「配对成功」后，关闭通知栏，系统会记忆羊跳跳的设备指纹，方便下次连接。\n\n" +
                        "配对成功后会自动连接并启动 ADB 服务，已配对时可直接点击「2、启动」。只有验证 shell 身份通过后才显示已启动。",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = c.textSecondary
                )
            },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = { showPairHelp = false }) { Text("我知道了") }
            }
        )
    }

}

@Composable
internal fun AdbNetworkTrustDialog(onDismiss: () -> Unit, onOpenSettings: () -> Unit) {
    val c = ls
    LsAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("确认无线调试网络", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
        text = {
            Text(
                "请在开发者选项中开启「无线调试」。如出现系统的网络信任弹窗，请由你点击「允许」；勾选「始终允许在此网络上」，系统才会记住当前网络。\n\n" +
                    "误点取消后，再点「配对」可重新操作。系统已信任的网络无需重复确认；本提示不代表已经获得系统信任。",
                fontSize = 13.sp, lineHeight = 20.sp, color = c.textSecondary
            )
        },
        confirmButton = { TextButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth().height(48.dp)) {
            Text("前往开启", color = c.accentText)
        } },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().height(48.dp)) {
            Text("取消", color = c.choicePillText)
        } },
        onConfirm = onOpenSettings, onDismissClick = onDismiss
    )
}

@Composable
internal fun AdbManualPairDialog(onDismiss: () -> Unit, onSubmit: (String) -> Unit) {
    val c = ls
    // 配对码只保留在当前表单内存，不写 rememberSaveable/偏好或日志。
    var port by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    fun submit() {
        val input = "$port $code"
        if (AdbPairInput.parse(input) == null) {
            error = "请输入 1–65535 的配对端口和六位数字配对码。"
        } else {
            onSubmit(input)
        }
    }
    LsAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("手动配对", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(LsSpace.groupAfter)) {
                Text("从系统「使用配对码配对设备」窗口填写；请保持该窗口有效，可用分屏或通知输入。只连接本机，不需要填写 IP。",
                    fontSize = 12.sp, lineHeight = 18.sp, color = c.textSecondary)
                OutlinedTextField(
                    value = port, onValueChange = { port = it; error = null },
                    label = { Text("配对端口") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = c.accent,
                        unfocusedBorderColor = c.accent.copy(alpha = 0.35f), cursorColor = c.accent),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = code, onValueChange = { code = it; error = null },
                    label = { Text("六位配对码") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = c.accent,
                        unfocusedBorderColor = c.accent.copy(alpha = 0.35f), cursorColor = c.accent),
                    modifier = Modifier.fillMaxWidth()
                )
                Text(error ?: "注意：配对端口不是无线调试首页的连接端口。",
                    fontSize = 12.sp, lineHeight = 18.sp,
                    color = if (error == null) c.textSecondary else androidx.compose.material3.MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(onClick = { submit() }, modifier = Modifier.fillMaxWidth().height(48.dp)) {
            Text("配对", color = c.accentText)
        } },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().height(48.dp)) {
            Text("取消", color = c.choicePillText)
        } },
        onConfirm = { submit() }, onDismissClick = onDismiss
    )
}

@Composable
private fun ManualTab() {
    val c = ls
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val cmds = remember { BrandSetup.commands() }
    val shizukuCmd = remember { Privilege.shizukuStartCommand(context) }

    LSCard(padding = 14.dp) {
        Text(
            "复制下面的命令，在连着这台设备的电脑上执行。执行完配置就生效，不需要一直连着电脑。",
            fontSize = 12.sp,
            lineHeight = 18.sp,
            color = c.textSecondary
        )
    }

    if (shizukuCmd != null) {
        Spacer(Modifier.height(10.dp))
        LSCard(padding = 12.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "启动 Shizuku（没有 root 时用无线调试）",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = c.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                GreenPill(
                    "复制",
                    onClick = { clipboard.setText(AnnotatedString(shizukuCmd)) },
                    small = true
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "手机先开「开发者选项 → 无线调试」并配对一次，然后在电脑上执行这条。",
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = c.textSecondary
            )
            Spacer(Modifier.height(8.dp))
            CommandLine(shizukuCmd, onCopy = { clipboard.setText(AnnotatedString(shizukuCmd)) })
        }
    }

    cmds.forEach { cmd ->
        Spacer(Modifier.height(10.dp))
        LSCard(padding = 12.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    cmd.title,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = c.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                GreenPill(
                    "复制",
                    onClick = { clipboard.setText(AnnotatedString(cmd.displayCommand)) },
                    small = true
                )
            }
            Spacer(Modifier.height(8.dp))
            CommandLine(cmd.displayCommand, onCopy = { clipboard.setText(AnnotatedString(cmd.displayCommand)) })
        }
    }
}

@Composable
private fun ExternalTab(
    busy: Boolean,
    state: Privilege.ShizukuState,
    onStart: () -> Unit,
    onRequestPermission: () -> Unit,
    onStartWithRoot: () -> Unit
) {
    val c = ls
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val granted = state == Privilege.ShizukuState.AUTHORIZED
    val startCmd = remember(context, state) { Privilege.shizukuStartCommand(context) }
    LSCard(padding = 14.dp) {
        KeyValueRow(
            "Shizuku",
            when (state) {
                Privilege.ShizukuState.AUTHORIZED -> "已授权"
                Privilege.ShizukuState.NOT_AUTHORIZED -> "已运行，未授权"
                Privilege.ShizukuState.NOT_RUNNING -> "未运行"
                Privilege.ShizukuState.NOT_INSTALLED -> "未安装"
            }
        )
        if (!granted) {
            Spacer(Modifier.height(4.dp))
            Text(
                when (state) {
                    Privilege.ShizukuState.NOT_INSTALLED ->
                        "设备上没装 Shizuku。装好之后用它启动，再用无线调试或 root 让它跑起来。"
                    Privilege.ShizukuState.NOT_RUNNING ->
                        "Shizuku 没在运行。授权窗在它自己的进程里，得先把它启动起来 —— " +
                            "没有 root 就用无线调试：在电脑上跑下面那条命令，" +
                            "手机要先开「开发者选项 → 无线调试」并配对一次。"
                    else ->
                        "Shizuku 在跑，但还没给羊跳跳授权。点下面的按钮会弹出 Shizuku 的授权窗，同意即可。"
                },
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = c.textSecondary
            )
            Spacer(Modifier.height(10.dp))
            if (state == Privilege.ShizukuState.NOT_RUNNING && startCmd != null) {
                Text(
                    "用无线调试启动它（复制到连着手机的电脑上执行）",
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = c.textSecondary
                )
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CommandLine(
                        startCmd,
                        onCopy = { clipboard.setText(AnnotatedString(startCmd)) },
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    GreenPill(
                        "复制",
                        onClick = { clipboard.setText(AnnotatedString(startCmd)) },
                        small = true
                    )
                }
                Spacer(Modifier.height(10.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                when (state) {
                    Privilege.ShizukuState.NOT_RUNNING ->
                        GreenPill("用 root 启动 Shizuku", onClick = onStartWithRoot, small = true)
                    Privilege.ShizukuState.NOT_AUTHORIZED ->
                        GreenPill("向 Shizuku 申请授权", onClick = onRequestPermission, small = true)
                    else -> {}
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        PrimaryButton(
            if (busy) "启动中" else "启 动",
            enabled = !busy && granted,
            onClick = onStart
        )
    }
    Spacer(Modifier.height(10.dp))
    Text(
        "没有 root 的用户走这条：装好 Shizuku，在它里面给羊跳跳授权，" +
            "再用无线调试或 root 启动它。Shizuku 以 adb 身份运行时，能执行的命令和 adb 一样。",
        fontSize = 11.sp,
        lineHeight = 17.sp,
        color = c.textSecondary
    )
}

/** 自定义命令：设计文档要求「允许用户自行添加，每条需显式确认、可启停删除」。 */
@Composable
private fun CustomCommandSection(context: Context) {
    val c = ls
    val main = remember { Handler(Looper.getMainLooper()) }
    var commands by remember { mutableStateOf(CommandRegistry.allWithState(context)) }
    var showAdd by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    commands.forEach { cmd ->
        Spacer(Modifier.height(8.dp))
        LSCard(padding = 12.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    cmd.title,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = c.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                LSSwitch(checked = cmd.enabled) {
                    CommandRegistry.setEnabled(context, cmd.id, it)
                    commands = CommandRegistry.allWithState(context)
                }
            }
            Spacer(Modifier.height(6.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = c.background
            ) {
                Text(
                    cmd.command,
                    modifier = Modifier.padding(9.dp),
                    fontSize = 10.sp,
                    lineHeight = 15.sp,
                    fontFamily = FontFamily.Monospace,
                    color = c.textPrimary
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GreenPill(if (busy) "执行中" else "运行", onClick = {
                    if (busy || !cmd.enabled) return@GreenPill
                    busy = true
                    Thread {
                        val ch = when (PrivilegeService.source) {
                            "ADB" -> Privilege.Channel.ADB
                            "Shizuku" -> Privilege.Channel.SHIZUKU
                            "Root" -> Privilege.Channel.ROOT
                            else -> Privilege.detect(context)
                        }
                        val r = Privilege.exec(context, ch, cmd.command, cmd.timeoutMs)
                        main.post {
                            busy = false
                            PrivilegeService.log(
                                "${cmd.title}：${if (r.ok) "成功" else "失败"}" +
                                    (r.error ?: r.output.take(200).ifEmpty { "退出码 ${r.exitCode}" })
                            )
                        }
                    }
                }, small = true)
                if (!cmd.builtin) {
                    GreenPill("删除", onClick = {
                        CommandRegistry.deleteCustom(context, cmd.id)
                        commands = CommandRegistry.allWithState(context)
                    }, small = true)
                }
            }
        }
    }
    Spacer(Modifier.height(10.dp))
    GreenPill("添加自定义命令", onClick = { showAdd = true })

    if (showAdd) {
        AddCommandDialog(
            onDismiss = { showAdd = false },
            onConfirm = { title, command, timeoutSec ->
                CommandRegistry.addCustom(
                    context,
                    com.sheepskip.app.priv.ToolCommand(
                        id = "custom_" + System.currentTimeMillis(),
                        title = title.ifBlank { "自定义命令" },
                        desc = "用户添加",
                        command = command,
                        timeoutMs = timeoutSec * 1000L,
                        builtin = false,
                        enabled = true
                    )
                )
                commands = CommandRegistry.allWithState(context)
                showAdd = false
            }
        )
    }
}

/** 连接仅需本地网络；通知权限只在用户主动配对时申请。 */
private fun adbPermissions(context: Context, pairing: Boolean, hotspot: Boolean = false): List<String> = buildList {
    if (WirelessDebuggingSettings.HOTSPOT_ENABLED && android.os.Build.VERSION.SDK_INT >= 33 &&
        (hotspot || (!pairing && PrivilegeService.needsStartupHotspot(context))) &&
        context.checkSelfPermission(android.Manifest.permission.NEARBY_WIFI_DEVICES) != android.content.pm.PackageManager.PERMISSION_GRANTED
    ) add(android.Manifest.permission.NEARBY_WIFI_DEVICES)
    if (pairing && android.os.Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED
    ) add("android.permission.POST_NOTIFICATIONS")
    if (!AdbDiscovery.hasLocalNetworkPermission(context)) add(AdbDiscovery.LOCAL_NETWORK_PERMISSION)
}
