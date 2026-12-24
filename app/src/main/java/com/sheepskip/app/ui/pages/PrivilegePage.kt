package com.sheepskip.app.ui.pages

import android.content.Context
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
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

/**
 * 特权服务页。
 *
 * 形态参照 GKD 的 priv 模块（「特权服务」页）：状态卡 + 通道页签 + 启动 + 启动日志。
 * 下面的「一键配置」是羊跳跳自己的东西：按机型品牌给出**有针对性**的系统命令。
 */
@Composable
fun PrivilegePage(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val c = ls
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val main = remember { Handler(Looper.getMainLooper()) }
    var tab by remember { mutableStateOf(0) }
    var showIntro by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var lastResult by remember { mutableStateOf<String?>(null) }
    var showStopAsk by remember { mutableStateOf(false) }
    val setupCmds = remember { BrandSetup.commands() }

    val lifecycleOwner = LocalLifecycleOwner.current
    var shizukuState by remember { mutableStateOf(Privilege.shizukuState()) }
    DisposableEffect(lifecycleOwner) {
        val onReceived = Shizuku.OnBinderReceivedListener { shizukuState = Privilege.shizukuState() }
        val onDead = Shizuku.OnBinderDeadListener { shizukuState = Privilege.shizukuState() }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) shizukuState = Privilege.shizukuState()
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
        if (busy || PrivilegeService.adbStarting) return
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
            val r = Privilege.exec(context, channel, command, timeoutMs)
            main.post {
                busy = false
                lastResult = formatSetupCommandResult(title, r)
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
                color = if (PrivilegeService.running) c.accentSoft else c.card
            ) {
                Row(
                    Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            PrivilegeService.stateText(),
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = c.textPrimary
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            PrivilegeService.sourceText(),
                            fontSize = 12.sp,
                            color = c.textSecondary
                        )
                    }
                    val controlEnabled = !busy && !PrivilegeService.adbStarting &&
                        (PrivilegeService.running || tab != 3)
                    Surface(
                        onClick = {
                            if (PrivilegeService.running) showStopAsk = true
                            else startSelectedChannel()
                        },
                        enabled = controlEnabled,
                        modifier = Modifier.size(52.dp),
                        shape = CircleShape,
                        color = if (controlEnabled) c.actionPillBg else c.neutralPillBg,
                        border = androidx.compose.foundation.BorderStroke(1.dp, c.actionPillBorder)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                if (PrivilegeService.running) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                                contentDescription = when {
                                    PrivilegeService.running -> "停止特权服务"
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
                0 -> AdbTab()
                1 -> RootTab(
                    busy = busy,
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
                Spacer(Modifier.height(8.dp))
                LSCard(padding = 12.dp) {
                    Text(
                        cmd.title,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.textPrimary
                    )
                    cmd.note?.let {
                        Spacer(Modifier.height(3.dp))
                        Text(it, fontSize = 11.sp, lineHeight = 16.sp, color = c.textSecondary)
                    }
                    Spacer(Modifier.height(8.dp))
                    CommandLine(cmd.displayCommand, onCopy = { clipboard.setText(AnnotatedString(cmd.displayCommand)) })
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GreenPill(
                            if (busy) "执行中" else "执行",
                            onClick = { runCommand(cmd.title, cmd.command) },
                            small = true
                        )
                        GreenPill(
                            "复制",
                            onClick = { clipboard.setText(AnnotatedString(cmd.displayCommand)) },
                            small = true
                        )
                    }
                }
            }

            // ---- 自定义命令（设计文档：允许用户自行添加）----
            Spacer(Modifier.height(18.dp))
            SectionHeader("自定义命令", hint = "自己加的命令也要显式确认")
            CustomCommandSection(context)

            Spacer(Modifier.height(26.dp))
        }
    }

    if (showStopAsk) {
        LsAlertDialog(
            onDismissRequest = { showStopAsk = false },
            title = { Text("停止服务？", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "当前授权连接将被关闭，已开启的权限不会撤销。",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = c.textSecondary
                )
            },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = {
                    showStopAsk = false
                    PrivilegeService.stop()
                }) { Text("停止", color = c.accent) }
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
                        "无线 ADB 只连接本机，不需要另装 Shizuku；首次配对后可直接启动。" +
                        "断开连接后不会撤销已授予的 WSS 权限和其他权限。\n\n" +
                        "Root 启动成功后会检查开机自愈脚本，缺失或需要更新时先备份再安装；" +
                        "已有有效脚本不重复执行。",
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
private fun RootTab(busy: Boolean, onStart: () -> Unit) {
    val c = ls
    LSCard(padding = 14.dp) {
        Text(
            "羊跳跳有 root 权限时，可直接点「启动」，会调一次 su 确认拿得到权限。",
            fontSize = 12.sp,
            lineHeight = 18.sp,
            color = c.textSecondary
        )
        Spacer(Modifier.height(12.dp))
        PrimaryButton(if (busy) "处理中" else "启 动", enabled = !busy, onClick = onStart)
        Spacer(Modifier.height(LsSpace.groupAfter))
        Text(
            "启动成功后自动检查开机自愈脚本；缺失或需要更新时先备份再安装并执行一次，已有有效脚本不重复执行。",
            fontSize = 12.sp, lineHeight = 18.sp, color = c.textSecondary
        )
    }
}

@Composable
private fun AdbTab() {
    val c = ls
    val context = LocalContext.current
    var fingerprint by remember { mutableStateOf<String?>(null) }
    var showPair by remember { mutableStateOf(false) }
    var pairHint by remember { mutableStateOf<String?>(null) }
    val pairPrefs = remember { context.getSharedPreferences("adb_pairing", Context.MODE_PRIVATE) }
    var adbPaired by remember { mutableStateOf(pairPrefs.getBoolean("paired", false)) }
    val main = remember { Handler(Looper.getMainLooper()) }
    var showPairHelp by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingPairing by remember { mutableStateOf(false) }
    val permissions = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val action = pendingAction
        pendingAction = null
        if (action == null) return@rememberLauncherForActivityResult
        if (adbPermissions(context, pendingPairing).isEmpty()) action()
        else pairHint = "ADB 所需权限未允许；请在系统应用权限中允许后重试。"
    }
    // 通道始终可用，但发现和授权只能由配对/启动按钮触发。
    fun withAdbPermissions(pairing: Boolean = false, action: () -> Unit) {
        if (pendingAction != null) return
        val missing = adbPermissions(context, pairing)
        if (missing.isEmpty()) action()
        else {
            pendingPairing = pairing
            pendingAction = action
            permissions.launch(missing.toTypedArray())
        }
    }
    fun beginPairing() {
        if (android.os.Build.VERSION.SDK_INT < 30) {
            pairHint = "系统无线调试配对需要 Android 11 或更新版本。"
            return
        }
        withAdbPermissions(pairing = true) {
            AdbPairService.start(context)
            showPair = true
        }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) {
                adbPaired = pairPrefs.getBoolean("paired", false)
                PrivilegeService.refreshAdbState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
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
                pairHint = if (text.isBlank() || text == title) title else "$title：$text"
                // 配对成功后把「无线调试 未配对」那行改掉
                if (title.contains("配对成功")) adbPaired = true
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
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PrimaryButton("1、配对", modifier = Modifier.weight(1f), onClick = {
                pairHint = null
                beginPairing()
            })
            PrimaryButton(
                if (PrivilegeService.adbStarting) "2、启动中…" else if (PrivilegeService.running && PrivilegeService.source == "ADB") "2、已启动 · 断开" else "2、启动",
                modifier = Modifier.weight(2f),
                enabled = !PrivilegeService.adbStarting,
                onClick = {
                    if (PrivilegeService.running && PrivilegeService.source == "ADB") {
                        PrivilegeService.stopAdb()
                        pairHint = "ADB 已断开"
                    } else {
                        withAdbPermissions {
                            pairHint = "正在启动 ADB…"
                            PrivilegeService.startAdb(context) { _, message -> pairHint = message }
                        }
                    }
                }
            )
        }
        pairHint?.let {
            Spacer(Modifier.height(LsSpace.groupAfter))
            Text(it, fontSize = 11.sp, lineHeight = 17.sp, color = c.textSecondary)
        }
    }

    if (showPair) {
        LsAlertDialog(
            onDismissRequest = { showPair = false },
            title = { Text("无线调试配对", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column {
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
                                    "2. 选择「使用配对码配对设备」，保持六位配对码窗口打开。\n" +
                                    "3. 下拉通知栏，展开羊跳跳的配对通知，点「输入配对码」，输入六位数字后点纸飞机提交。\n\n" +
                                    "地址和配对端口会自动发现与连接。",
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
                        "1. 点击「配对」，允许通知和信任当前WIFI。\n" +
                        "2. 点击「前往开发者选项」，点击无线调试，选择「使用配对码配对设备」。\n" +
                        "3. 保持配对码窗口打开，下拉通知栏，在羊跳跳通知中点「输入配对码」，输入六位数字并点击纸飞机。\n" +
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
private fun adbPermissions(context: Context, pairing: Boolean): List<String> = buildList {
    if (pairing && android.os.Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED
    ) add("android.permission.POST_NOTIFICATIONS")
    if (!AdbDiscovery.hasLocalNetworkPermission(context)) add(AdbDiscovery.LOCAL_NETWORK_PERMISSION)
}
