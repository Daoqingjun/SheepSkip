package com.sheepskip.app
import com.sheepskip.app.data.Settings
import com.sheepskip.app.data.RunLog

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.sheepskip.app.data.*
import com.sheepskip.app.engine.Rule
import com.sheepskip.app.engine.RuleEngine
import com.sheepskip.app.engine.RecordingTarget
import com.sheepskip.app.engine.RuleRepository
import com.sheepskip.app.engine.LearningSnapshot
import com.sheepskip.app.engine.LearningSnapshotStore
import android.util.LruCache
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import com.sheepskip.app.engine.GkdServiceEventQueue
import li.gkd.app.matching.diagnostics.MatchEventBatch
import li.gkd.app.matching.diagnostics.MatchServiceConfig
import li.gkd.app.matching.diagnostics.MatchStage
import li.gkd.app.matching.diagnostics.MatchWindowEvent

internal fun AccessibilityServiceInfo.diagnosticConfig() = MatchServiceConfig(
    eventTypes, flags, notificationTimeout, feedbackType, packageNames?.size)

/**
 * 羊跳跳无障碍服务: 监听窗口事件, 驱动规则引擎。
 */
open class SkipService : AccessibilityService() {

    internal enum class PaymentPage { ORDINARY, LAUNCH, HOME, SENSITIVE, UNKNOWN_FINANCIAL }

    companion object {
        /** 节点快照最多记多少个节点 / 多深。 */
        private const val MAX_SNAPSHOT_NODES = 400
        private const val MAX_SNAPSHOT_DEPTH = 30

        /** 同一条广告的记录合并窗口（毫秒）—— 索引直点与选择器规则常各点一次 */
        private const val RECORD_DEDUPE_MS = 4_000L
        internal const val BESTPAY_PACKAGE = "com.chinatelecom.bestpayclient"
        private const val BESTPAY_MAIN_ACTIVITY = "$BESTPAY_PACKAGE.ui.MainActivity"
        private const val CMB_PACKAGE = "cmb.pb"
        private const val CMB_LAUNCH_ACTIVITY = "$CMB_PACKAGE.app.mainframe.container.PBMainActivity"
        private const val COLOROS_SECUREPAY = "com.coloros.securepay"

        private val SENSITIVE_PKGS = setOf("com.unionpay", "com.finshell.wallet")
        private val PAYMENT_PKG_HINTS = listOf(
            "bank", "icbc", "ccb", "abchina", "boc.", "cmb", "cmbc", "spdb",
            "citic", "cebbank", "psbc", "pingan", "unionpay", "wallet"
        )
        private val PAYMENT_ACT_HINTS = listOf("payment", "cashier", "remittance", "withdraw", "qrpay", "paypassword", "payconfirm")
        private val LAUNCH_PAGE_NAMES = setOf("SplashActivity", "WelcomeActivity", "LaunchActivity", "LauncherActivity", "StartupActivity")

        internal fun isFinancialHost(pkg: String?): Boolean {
            val p = pkg ?: return false
            if (p == BESTPAY_PACKAGE || p in SENSITIVE_PKGS) return true
            val lower = p.lowercase()
            return PAYMENT_PKG_HINTS.any(lower::contains)
        }

        internal fun paymentPage(pkg: String?, activity: String?, ownPackage: String): PaymentPage {
            val p = pkg?.takeIf { it.isNotEmpty() && it != ownPackage } ?: return PaymentPage.ORDINARY
            if (p == COLOROS_SECUREPAY) return PaymentPage.SENSITIVE
            val cls = activity.orEmpty()
            val relative = cls.removePrefix("$p.").lowercase().replace("alipay", "")
            val financial = isFinancialHost(p)
            val moneyTransfer = "transfer" in relative &&
                !listOf("filetransfer", "datatransfer", "mediatransfer").any(relative::contains) &&
                (financial || "remittance" in relative || "wallet" in relative || p == "com.tencent.mm" || "alipay" in p.lowercase())
            val payComponent = Regex("(^|[.\\x24_])pay([.\\x24_]|activity|fragment|dialog|ui|\\z)").containsMatchIn(relative)
            if (PAYMENT_ACT_HINTS.any(relative::contains) || moneyTransfer || payComponent ||
                relative.contains("securekeyboard") || relative.contains("safekeyboard") ||
                relative.contains("安全键盘")) return PaymentPage.SENSITIVE
            if (!financial) return PaymentPage.ORDINARY
            // 已确认首页允许专属广告规则；不能只凭含有 Main/Home 的模糊类名放行。
            if (p == "com.shengjingbank.mobile.cust" && cls == "com.csii.iap.ui.HomeActivity")
                return PaymentPage.HOME
            // 精确组件或本包明确启动页。包名是未知页面的保守证据，不等于开屏也是支付。
            if ((p == BESTPAY_PACKAGE && cls == BESTPAY_MAIN_ACTIVITY) ||
                (p == CMB_PACKAGE && cls == CMB_LAUNCH_ACTIVITY) ||
                (cls.startsWith("$p.") && cls.substringAfterLast('.') in LAUNCH_PAGE_NAMES)) return PaymentPage.LAUNCH
            return if (!cls.startsWith("$p.")) PaymentPage.UNKNOWN_FINANCIAL else PaymentPage.ORDINARY
        }

        internal fun learningPageAllowed(pkg: String, activity: String?, ownPackage: String): Boolean {
            if (pkg == ownPackage || activity.isNullOrBlank()) return false
            if (activity.startsWith("$pkg.")) return true
            // 页面身份与支付保护分离：手动采集允许金融页，仍不把 View 类当 Activity。
            return !activity.startsWith("android.") &&
                !activity.startsWith("com.android.") && '.' in activity &&
                (activity.endsWith("Activity") || activity.endsWith("Fragment"))
        }

        internal fun keepPaymentProtection(page: PaymentPage, owner: String?, window: Int,
            pkg: String?, activity: String?, windowId: Int, fullScreen: Boolean, alreadyQuiet: Boolean): Boolean = when (page) {
            PaymentPage.SENSITIVE -> true
            PaymentPage.LAUNCH, PaymentPage.HOME -> false
            PaymentPage.UNKNOWN_FINANCIAL -> alreadyQuiet && owner == pkg && window == windowId
            // A transparent tile is not evidence that the protected app underneath has gone away.
            PaymentPage.ORDINARY -> alreadyQuiet && (pkg.isNullOrEmpty() || pkg == "com.android.systemui" ||
                (pkg == "com.sheepskip.app" && activity == LearningTileActivity::class.java.name) ||
                activity.isNullOrEmpty() || activity.startsWith("android.") || activity.startsWith("com.android.internal.") ||
                !(fullScreen && windowId >= 0 && activity.startsWith("$pkg.")) &&
                    !WindowPageClass.isPage(pkg, activity, declared = false))
        }

        internal fun financialRuleAllowed(page: PaymentPage, rule: Rule, pkg: String): Boolean =
            page != PaymentPage.SENSITIVE

        private val NEXT_CONNECTION = AtomicLong(0L)
        @Volatile
        var instance: SkipService? = null
            private set(value) {
                field = value
                AppState.accessibilityChanged()
            }

        /** 实际已绑定主服务，且系统授权仍有效。 */
        fun isEnabled(context: Context): Boolean =
            instance != null && A11yRestore.isMainAuthorized(context)

        /** 有没有拿到 WRITE_SECURE_SETTINGS（只能在关掉「禁用系统优化」后 pm grant 授予） */
        fun canWriteSecure(context: Context): Boolean = try {
            context.checkSelfPermission(
                android.Manifest.permission.WRITE_SECURE_SETTINGS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }

        /**
         * 这台机器上有没有 ColorOS 那套「无障碍自动关闭豁免名单」。
         *
         * 用键是否存在来判断，比查 Build.MANUFACTURER 更准 —— 有些 OPPO 系机型
         * 用的是别的 ROM，键在不在才是硬事实。
         */
        fun hasExemptList(context: Context): Boolean = try {
            android.provider.Settings.Secure.getString(
                context.contentResolver, "accessibility_turn_off_skip_package"
            ) != null
        } catch (_: Exception) {
            false
        }

        /** 总开关被系统关掉了 —— 首页据此显示「被系统关闭」而不是「未开启」 */
        fun isMasterOff(context: Context): Boolean {
            return try {
                android.provider.Settings.Secure.getInt(
                    context.contentResolver,
                    android.provider.Settings.Secure.ACCESSIBILITY_ENABLED, 0
                ) == 0
            } catch (_: Exception) {
                false
            }
        }

    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val skipFeedback by lazy { SkipFeedbackOverlay(this) { instance === this && screenWorkAllowed } }

    lateinit var settings: Settings
    lateinit var store: Store
        private set
    var engine: RuleEngine? = null
        private set
    private val startup = ServiceStartupState()

    @Volatile var connectionGeneration = 0L
        private set

    /** 安装包签名与官方不符时置位，事件入口全部短路（见 onServiceConnected）。 */
    @Volatile private var signatureRejected = false

    /** No root/window traversal: a real binder failure, not an absence of UI events. */
    fun checkConnection(reason: String) {
        if (instance !== this) return
        try {
            // getServiceInfo may be cached. API30+ systemActions performs a service-connection call.
            val info = serviceInfo
            if (Build.VERSION.SDK_INT >= 30) systemActions
            if (info == null) {
                KeepAliveDiagnostics.record(this, "connection_unusable", reason, "service_info_null")
                A11yRestore.rebindAsync(this, "connection_unusable")
            }
        } catch (error: Exception) {
            KeepAliveDiagnostics.record(this, "connection_unusable", reason, error.javaClass.simpleName)
            A11yRestore.rebindAsync(this, "connection_binder_failed")
        }
    }

    private val directMarker by lazy { com.sheepskip.app.ai.DirectMarkOverlay(this) }
    @Volatile private var directMarkerStarted = false
    @Volatile private var directMarkPageGeneration = 0L
    internal var snapshotPageGeneration = 0L
        private set
    val directMarkState get() = directMarker.state
    val directMarkActive: Boolean get() = directMarkerStarted && directMarker.state.value.active
    internal val snapshotWindow get() = if (directMarkActive) directMarker.learningWindow else null

    internal val learning by lazy { LearningControlOverlay(this) }
    private fun learningStandbyAllowed() = instance === this && engine != null && !sleeping && screenWorkAllowed &&
        !settings.silentMode && !directMarkActive && !com.sheepskip.app.priv.AutomationRuntime.isSelected(this)

    internal fun learningAllowed() = learningStandbyAllowed()
    internal fun manualInputRequested() = directMarkActive || learning.visible || settings.captureEnabled ||
        settings.runLogEnabled || com.sheepskip.app.data.LogArchives.status.value.active || aiCaptureRequested

    internal fun resolveLearningTarget(done: (Result<RecordingTarget?>) -> Unit) {
        val eng = engine ?: return done(Result.failure(IllegalStateException("服务未就绪")))
        val connection = connectionGeneration
        val generation = eventGeneration
        eng.post {
            val result = runCatching {
                check(generation == eventGeneration && learningAllowed()) { "页面已切换，请重新点录制" }
                eng.captureTarget()
            }
            mainHandler.post {
                if (engine === eng && connectionGeneration == connection && learningAllowed() && generation == eventGeneration)
                    done(result)
                else done(Result.failure(IllegalStateException("页面已切换，请重新点录制")))
            }
        }
    }

    fun startDirectMark(appId: String, goal: String, scene: com.sheepskip.app.ai.AiRecordingScene,
        colors: com.sheepskip.app.ui.theme.LsColors) {
        check(engine != null && instance === this && screenWorkAllowed && !sleeping && !settings.silentMode)
        check(!learning.visible) { "请先结束悬浮学习" }
        require(appId.isBlank() || !settings.isWhitelisted(appId)) { "白名单应用不参与录制" }
        val eng = checkNotNull(engine)
        val starting = eng.beginManualRecordingStart()
        try {
            directMarkerStarted = true
            directMarker.start(appId, goal, scene, colors)
        } finally {
            eng.refreshManualAdmission()
            eng.endManualRecordingStart(starting)
        }
    }

    internal fun startSnapshotLearning(colors: com.sheepskip.app.ui.theme.LsColors, includeImage: Boolean = true) {
        check(com.sheepskip.app.priv.AutomationRuntime.isSelected(this) == false) {
            SnapshotLearningGate.AUTOMATION_MESSAGE
        }
        check(A11yRestore.isMainAuthorized(this)) { SnapshotLearningGate.ACCESSIBILITY_OFF_MESSAGE }
        // A tile may arm the button while the app is starting. Capture still requires a safe page.
        check(learningStandbyAllowed() && !learning.visible && !settings.captureEnabled) { "请先开启普通无障碍守护并停止其他录制" }
        check(android.os.Build.VERSION.SDK_INT >= 26) { "保存控件快照需要 Android 8 或更新版本" }
        val eng = checkNotNull(engine)
        val starting = eng.beginManualRecordingStart()
        try {
            directMarkerStarted = true
            directMarker.start("", "", com.sheepskip.app.ai.AiRecordingScene.Popup, colors,
                learning = com.sheepskip.app.engine.SnapshotWindow(includeImage && android.os.Build.VERSION.SDK_INT >= 30))
            check(snapshotWindow != null) { directMarker.state.value.message }
            eng.pauseForSnapshot()
            refreshLearningDelivery()
        } finally {
            eng.refreshManualAdmission()
            eng.endManualRecordingStart(starting)
        }
    }

    @Volatile internal var recordingStepBatch = 0L
        private set

    // 保留历史隔离测试的接口；不再开启可能触发系统拦截的冻结补选链路。
    @Suppress("UNUSED_PARAMETER")
    internal fun startRecordingStep(colors: com.sheepskip.app.ui.theme.LsColors, id: Long): Unit =
        error("连续录制已改为正常点击采集，不再支持冻结补选")

    internal fun recordingSelectionEnded(id: Long) {
        if (id <= 0L) return
        if (recordingStepBatch == id) recordingStepBatch = 0L
        engine?.endRecordingSelection(id)
        learning.selectionEnded(id)
        refreshLearningDelivery()
    }

    internal fun saveRecordingSelection(candidate: LearnCandidate, identity: com.sheepskip.app.ai.AiRecordingContext,
        id: Long, tree: com.sheepskip.app.ai.AiSnapshot, targetId: Int, done: (Result<Boolean>) -> Unit) {
        val eng = engine ?: return done(Result.failure(IllegalStateException("服务已断开")))
        eng.post {
            val result = runCatching {
                check(recordingStepBatch == id && markedEvidenceAllowed(candidate.pkg, identity)) { "本次选取已失效" }
                com.sheepskip.app.engine.SnapshotLearning.verify(tree, targetId, candidate)
                check(recordingStepBatch == id && markedEvidenceAllowed(candidate.pkg, identity)) { "本次选取已取消" }
                eng.saveRecordingSelection(candidate.copy(appName = com.sheepskip.app.engine.AppNames.get(this, candidate.pkg)), id)
            }
            mainHandler.post { done(result) }
        }
    }

    internal fun saveMarkedLearning(candidate: LearnCandidate, identity: com.sheepskip.app.ai.AiRecordingContext) {
        // Saving uses only the detached snapshot and captured identity. The source window may
        // already have disappeared, and its SnapshotWindow is not evidence ownership.
        fun current() = markedEvidenceAllowed(candidate.pkg, identity) && !settings.captureEnabled
        check(current()) { "录制已失效" }
        val appName = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(candidate.pkg, 0)).toString() }
            .getOrDefault(candidate.pkg)
        store.addSnapshotDraft(candidate.copy(appName = appName)) {
            check(current()) { "录制已失效" }
        }
    }

    fun stopDirectMark() { if (directMarkerStarted) directMarker.stop() }
    fun consumeDirectMark(stepId: String) {
        if (directMarkerStarted && directMarker.state.value.step?.id == stepId) {
            directMarker.state.value = directMarker.state.value.copy(step = null, candidate = null, message = "已加入本地规则")
        }
    }

    private class SnapshotSaveFailure(cause: Exception) : IllegalStateException(
        if (cause is IllegalArgumentException) "控件快照未通过安全或大小检查" else "控件快照写入失败，请检查本机存储", cause)

    /** One bounded, explicit capture of exposed same-app windows; no synthetic cross-window tree. */
    @Suppress("DEPRECATION")
    private fun snapshotWindows(pkg: String, selected: Int, tree: com.sheepskip.app.ai.AiSnapshot,
        eng: RuleEngine, session: com.sheepskip.app.engine.SnapshotWindow,
        current: () -> Boolean): List<com.sheepskip.app.engine.SnapshotWindowLayer> {
        val live = windows
        val started = android.os.SystemClock.elapsedRealtime()
        // The selected window has its own budget; do not starve other same-app windows.
        var nodes = 0
        try {
            val candidates = live.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                (Build.VERSION.SDK_INT < 30 || it.displayId == android.view.Display.DEFAULT_DISPLAY) }.sortedByDescending { it.layer }
            check(candidates.singleOrNull { it.id == selected && it.isActive && it.isFocused } != null) { "前台窗口已变化" }
            require(candidates.size <= 32) { "当前窗口过多，请关闭部分窗口后重拍" }
            session.trackWindows(candidates.mapTo(mutableSetOf()) { it.id })
            fun bounds(window: AccessibilityWindowInfo) = android.graphics.Rect().let { rect ->
                window.getBoundsInScreen(rect)
                listOf(rect.left, rect.top, rect.right, rect.bottom)
            }
            fun signature(items: List<AccessibilityWindowInfo>) = items.filter {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    (Build.VERSION.SDK_INT < 30 || it.displayId == android.view.Display.DEFAULT_DISPLAY)
            }.map { listOf(it.id, it.layer, if (it.isActive) 1 else 0, if (it.isFocused) 1 else 0) + bounds(it) }.sortedBy { it.first() }
            val initialWindows = signature(live)
            val revisions = candidates.associate { it.id to session.revision(it.id) }
            val result = arrayListOf<com.sheepskip.app.engine.SnapshotWindowLayer>()
            for (window in candidates) {
                if (window.id == selected) {
                    result.add(com.sheepskip.app.engine.SnapshotWindowLayer(selected, window.layer, true, true, tree,
                        bounds = bounds(window)))
                    continue
                }
                // Enumerate application windows on this display, including nonfocused same-app overlays.
                // Unreadable roots are explicitly unconfirmed, never claimed as same-app content.
                val revision = session.revision(window.id)
                var root: AccessibilityNodeInfo? = runCatching { window.root }.getOrNull()
                try {
                    val owned = root
                    if (owned == null) {
                        result.add(com.sheepskip.app.engine.SnapshotWindowLayer(window.id, window.layer,
                            window.isActive, window.isFocused, status = "归属未确认或系统未提供控件",
                            bounds = bounds(window)))
                        continue
                    }
                    if (owned.packageName?.toString() != pkg || owned.windowId != window.id) continue
                    val activity = (eng.snapshotActivity(pkg, window.id)
                        ?: session.hostFor(pkg, window.id)?.activity)
                        ?.takeIf { learningPageAllowed(pkg,it,packageName) }
                    var reason = "captured"
                    val captured = runCatching {
                        val remaining = com.sheepskip.app.ai.EXTRA_WINDOW_NODES - nodes
                        check(current() && android.os.SystemClock.elapsedRealtime() - started < 2000 && remaining > 0) { "采集预算不足" }
                        com.sheepskip.app.ai.captureAiNodes(pkg, activity,
                            com.sheepskip.app.ai.AndroidAiCaptureNode(owned).also { root = null },
                            { current() && session.revision(window.id) == revision &&
                                android.os.SystemClock.elapsedRealtime() - started < 2000 },
                            android.os.SystemClock::elapsedRealtimeNanos, maskSensitive = true, remainingNodes = remaining)
                    }.onFailure { reason = "未完整读取，请单独重拍" }.getOrNull()
                    nodes += captured?.nodes?.size ?: 0
                    result.add(com.sheepskip.app.engine.SnapshotWindowLayer(window.id, window.layer,
                        window.isActive, window.isFocused, captured, reason, bounds(window)))
                } finally { root?.recycle() }
            }
            check(current()) { "采集期间窗口已变化" }
            val finalWindows = windows
            try { check(signature(finalWindows) == initialWindows) { "采集期间窗口集合已变化，请重拍" } }
            finally { finalWindows.forEach { it.recycle() } }
            return result.map { entry ->
                if (entry.windowId != selected && entry.tree != null &&
                    session.revision(entry.windowId) != revisions[entry.windowId])
                    entry.copy(tree = null, status = "读取期间已刷新，请单独重拍") else entry
            }
        } finally { live.forEach { it.recycle() } }
    }

    /** Explicit capture shared by the service-owned marker. No live node escapes the engine lane. */
    internal fun captureMarkedPage(appId: String, width: Int, height: Int, savedAt: Long = System.currentTimeMillis(),
        onValidated: (() -> Unit)? = null, done: (Result<Pair<com.sheepskip.app.ai.AiSnapshot, com.sheepskip.app.ai.AiRecordingContext>>) -> Unit) {
        val eng = engine ?: return done(Result.failure(IllegalStateException("服务未就绪")))
        val connection = connectionGeneration
        val generation = directMarkPageGeneration
        val learningWindow = snapshotWindow
        val activities = if (learningWindow == null) lastRealActivity.toMap() else emptyMap()
        eng.post {
            val result = runCatching {
                fun allowed() = directMarkActive && snapshotWindow === learningWindow && instance === this && engine === eng &&
                    connectionGeneration == connection && directMarkPageGeneration == generation && !sleeping && screenWorkAllowed &&
                    !settings.silentMode && !settings.isWhitelisted(appId)
                check(allowed()) { "录制或页面状态已变化" }
                var owned: AccessibilityNodeInfo? = rootInActiveWindow
                try {
                    val root = checkNotNull(owned) { "目标区域无法读取，可能为自绘或无障碍受限" }
                    val targetApp = root.packageName?.toString() ?: error("无法识别当前应用")
                    require(targetApp != packageName && targetApp != "com.android.systemui" &&
                        (appId.isBlank() || targetApp == appId)) { "请切到目标应用页面" }
                    require(!settings.isWhitelisted(targetApp)) { "白名单应用不参与录制" }
                    val window = root.windowId
                    val activity = if (learningWindow != null) eng.markedActivity(targetApp, window, learningWindow) else activities[targetApp]
                    val controlsOnly = learningWindow != null && activity == null
                    require(controlsOnly || learningPageAllowed(targetApp, activity, packageName)) { "无法确认页面所属应用" }
                    val captured = android.os.SystemClock.elapsedRealtime()
                    learningWindow?.reading(window, targetApp)
                    if (onValidated != null) mainHandler.post { onValidated() }
                    fun targetAllowed(): Boolean {
                        check(directMarkActive && snapshotWindow === learningWindow) { "本次采集已结束" }
                        check(instance === this && engine === eng && connectionGeneration == connection) { "无障碍连接已变化，请重试" }
                        check(directMarkPageGeneration == generation) { "采集期间窗口或布局发生变化，请重试" }
                        check(!sleeping && screenWorkAllowed) { "屏幕状态已变化，请亮屏后重试" }
                        check(!settings.silentMode && !settings.isWhitelisted(targetApp)) { "静默或白名单设置已变化" }
                        return true
                    }
                    val tree = com.sheepskip.app.ai.captureAiNodes(targetApp, activity,
                        com.sheepskip.app.ai.AndroidAiCaptureNode(root).also { owned = null }, ::targetAllowed,
                        android.os.SystemClock::elapsedRealtimeNanos, maskEmptySearch = learningWindow != null,
                        maskSensitive = learningWindow != null)
                    // captureAiNodes checks targetAllowed after the last live read. Its validation
                    // and serialization operate on detached nodes, even if the ad ends meanwhile.
                    if (learningWindow != null) {
                        check(window >= 0 && !settings.isWhitelisted(targetApp) &&
                            (!settings.captureEnabled || recordingStepBatch == settings.captureSince && settings.capturePkg == targetApp) && !settings.silentMode) {
                            "窗口、录制或开关状态已变化，未保存快照"
                        }
                        if (android.os.Build.VERSION.SDK_INT < 26) error("当前系统不支持保存控件快照")
                        try {
                            val windowLayers = snapshotWindows(targetApp, window, tree, eng, learningWindow, ::targetAllowed)
                            RunLog.event("snapshot.windows", "windowId" to window,
                                "nodeCount" to windowLayers.sumOf { it.tree?.nodes?.size ?: 0 })
                            check(snapshotWindow === learningWindow && !sleeping &&
                                !settings.isWhitelisted(targetApp) && !settings.silentMode) { "采集状态已变化" }
                            LearningSnapshotStore(noBackupFilesDir).save(LearningSnapshot(tree,width,height,savedAt,
                                windows = windowLayers, selectedWindow = window))
                        } catch (e: Exception) {
                            throw SnapshotSaveFailure(e)
                        }
                        RunLog.event("snapshot.saved", "windowId" to window, "route" to "controls",
                            "nodeCount" to tree.nodes.size, "status" to if (tree.complete) "complete" else "partial",
                            "durationMs" to (android.os.SystemClock.elapsedRealtime() - captured))
                    } else check(targetAllowed() && window >= 0) { "采集期间页面已变化" }
                    tree to com.sheepskip.app.ai.AiRecordingContext(connection, window, generation, captured)
                } finally {
                    if (onValidated == null) learningWindow?.endRead()
                    @Suppress("DEPRECATION")
                    owned?.recycle()
                }
            }
            result.onFailure { failure ->
                if (failure is SnapshotSaveFailure) {
                    RunLog.event("snapshot.save_failure", "reason" to failure.cause?.javaClass?.simpleName)
                } else {
                    RunLog.event("snapshot.nodes_failure", "reason" to when {
                        connectionGeneration != connection || engine !== eng -> "disconnected"
                        directMarkPageGeneration != generation -> "page_changed"
                        failure.message == "节点采集超时" -> "node_timeout"
                        failure.message?.startsWith("快照超过") == true -> "node_bytes_limit"
                        failure.message == "节点文字过长，未保存" -> "node_text_limit"
                        else -> failure.javaClass.simpleName
                    })
                }
            }
            mainHandler.post { done(result) }
        }
    }

    /** Layout mode ends at the detached tree. Only explicit image mode and AI marking need pixels. */
    internal fun captureMarkedFrame(appId: String, done: (Result<com.sheepskip.app.ai.DirectMarkFrame>) -> Unit) {
        val session = snapshotWindow
        if (session != null) {
            if (android.os.Build.VERSION.SDK_INT >= 30) captureLearningFrame(appId, session, done)
            else captureControlsFrame(appId, done)
            return
        }
        if (android.os.Build.VERSION.SDK_INT < 30) {
            done(Result.failure(IllegalStateException("画面标记需要 Android 11；可改用不含图片的快照学习")))
            return
        }
        captureImageMarkedFrame(appId, done)
    }

    @androidx.annotation.RequiresApi(30)
    private fun captureImageMarkedFrame(appId: String, done: (Result<com.sheepskip.app.ai.DirectMarkFrame>) -> Unit) {
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        getSystemService(android.view.WindowManager::class.java).defaultDisplay.getRealMetrics(metrics)
        RunLog.event("snapshot.request", "route" to "image")
        captureMarkedPage(appId, metrics.widthPixels, metrics.heightPixels) { page ->
            page.fold(onSuccess = { (tree, identity) ->
                // The separate AI marker still needs live ownership; learning uses its durable path above.
                fun stillCurrent() = snapshotWindow == null && markedEvidenceAllowed(tree.appId, identity) &&
                    directMarkPageGeneration == identity.pageGeneration
                if (!stillCurrent()) return@fold done(Result.failure(IllegalStateException("录制或页面已变化，请重拍")))
                val eng = engine ?: return@fold done(Result.failure(IllegalStateException("服务已断开")))
                val callback = object : android.accessibilityservice.AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: android.accessibilityservice.AccessibilityService.ScreenshotResult) {
                        val image = runCatching {
                            result.hardwareBuffer.use { buffer ->
                                check(stillCurrent()) {
                                    "截取期间页面已变化，请在广告出现时再点一次"
                                }
                                require(buffer.width == metrics.widthPixels && buffer.height == metrics.heightPixels &&
                                    buffer.width.toLong() * buffer.height <= 12_000_000L) { "画面尺寸变化或过大，请重试" }
                                val hardware = checkNotNull(android.graphics.Bitmap.wrapHardwareBuffer(buffer, result.colorSpace))
                                try {
                                    checkNotNull(hardware.copy(android.graphics.Bitmap.Config.ARGB_8888, false))
                                } finally { hardware.recycle() }
                            }
                        }
                        mainHandler.post {
                            image.fold(onSuccess = { bitmap ->
                                // Buffer and tree were paired before the CPU copy. Do not discard a frozen pair on a later tick.
                                if (stillCurrent()) {
                                    done(Result.success(com.sheepskip.app.ai.DirectMarkFrame(tree, identity, bitmap.width, bitmap.height, bitmap)))
                                } else {
                                    bitmap.recycle()
                                    done(Result.failure(IllegalStateException("截取期间页面已变化，请重试")))
                                }
                            }, onFailure = { done(Result.failure(it)) })
                        }
                    }
                    override fun onFailure(errorCode: Int) {
                        RunLog.event("snapshot.image_failure", "reason" to "system_$errorCode")
                        mainHandler.post { done(Result.failure(IllegalStateException(when (errorCode) {
                            ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "该页面禁止截取，不能冻结录制"
                            ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "截屏能力尚未就绪，请检查无障碍连接"
                            ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "点击过快，请稍后重试"
                            else -> "冻结画面失败（$errorCode），请重试"
                        }))) }
                    }
                }
                try {
                    RunLog.event("snapshot.image_request", "windowId" to identity.windowId)
                    takeScreenshot(android.view.Display.DEFAULT_DISPLAY, java.util.concurrent.Executor { task -> eng.post { task.run() } }, callback)
                } catch (e: Exception) {
                    RunLog.event("snapshot.image_failure", "reason" to e.javaClass.simpleName)
                    done(Result.failure(e))
                }
            }, onFailure = { done(Result.failure(it)) })
        }
    }

    /** Legacy snapshots reuse the durable node capture without loading screenshot callbacks or APIs. */
    private fun captureControlsFrame(appId: String, done: (Result<com.sheepskip.app.ai.DirectMarkFrame>) -> Unit) {
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(metrics)
        val savedAt = System.currentTimeMillis()
        RunLog.event("snapshot.request", "route" to "controls", "reason" to "legacy_api")
        captureMarkedPage(appId, metrics.widthPixels, metrics.heightPixels, savedAt) { result ->
            val frame = result.mapCatching { (tree, identity) ->
                LearningSnapshotStore.notice.value = "当前系统使用纯控件快照，不含图片；可在静态控件布局中选点生成规则。"
                RunLog.event("snapshot.complete", "pkg" to tree.appId, "windowId" to identity.windowId,
                    "route" to "controls", "reason" to "legacy_api")
                com.sheepskip.app.ai.DirectMarkFrame(tree, identity, metrics.widthPixels, metrics.heightPixels,
                    bitmap = null, savedAt = savedAt)
            }
            done(frame)
        }
    }

    /** GKD captures nodes and pixels in parallel; neither branch controls the source application. */
    @androidx.annotation.RequiresApi(30)
    private fun captureLearningFrame(appId: String, session: com.sheepskip.app.engine.SnapshotWindow,
        done: (Result<com.sheepskip.app.ai.DirectMarkFrame>) -> Unit) {
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(metrics)
        val generation = directMarkPageGeneration
        val savedAt = System.currentTimeMillis()
        var page: Pair<com.sheepskip.app.ai.AiSnapshot, com.sheepskip.app.ai.AiRecordingContext>? = null
        var bitmap: android.graphics.Bitmap? = null
        // 用户主动快照统一取当前画面；系统安全窗口仍由截图 API 拒绝。
        var imageReady = !session.includeImage
        var finished = false
        var imageReason = "unavailable"
        lateinit var watchdog: Runnable
        fun complete() {
            val (tree, identity) = page ?: return
            if (!imageReady || finished) return
            finished = true
            session.endRead()
            mainHandler.removeCallbacks(watchdog)
            val owned = bitmap
            bitmap = null
            // Only a paired image may be shown. Detached nodes are already durable if pixels failed.
            Thread {
                val result = runCatching {
                    val archive = LearningSnapshotStore(noBackupFilesDir)
                    val saved = checkNotNull(archive.load(savedAt))
                    check(saved.savedAt == savedAt && saved.tree == tree && saved.width == metrics.widthPixels && saved.height == metrics.heightPixels) {
                        "快照已被替换，请重新打开"
                    }
                    var imageSaved = false
                    if (owned != null && !tree.complete) imageReason = "incomplete_nodes"
                    if (owned != null && tree.complete) {
                        runCatching {
                            val bytes = java.io.ByteArrayOutputStream().use { out ->
                                check(owned.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
                                out.toByteArray()
                            }
                            archive.attachScreenshot(saved, bytes)
                        }.onSuccess { imageSaved = true }.onFailure {
                            imageReason = "save_failed"
                            RunLog.event("snapshot.image_failure", "reason" to imageReason)
                            // A failed PNG must not turn a successfully committed node copy into a failed capture.
                            check(archive.load(savedAt) == saved) { "快照已被替换，请重新打开" }
                        }
                    }
                    val explanation = when (imageReason) {
                        "unknown_page" -> "未确认页面名，仅保留安全控件"
                        "page_changed" -> "取图时页面已变化"
                        "timeout" -> "截屏超时"
                        "invalid_dimensions" -> "截屏尺寸与节点不一致"
                        "incomplete_nodes" -> "节点不完整，未保存图片"
                        "capture_failed" -> "截屏数据无法读取"
                        "save_failed" -> "图片保存失败"
                        "system_$ERROR_TAKE_SCREENSHOT_SECURE_WINDOW" -> "该画面禁止截取"
                        "system_$ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS" -> "截屏连接不可用"
                        "system_$ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT" -> "截屏间隔过短"
                        else -> "未能取得截图"
                    }
                    LearningSnapshotStore.notice.value = if (!imageSaved && session.includeImage)
                        "节点已保存；$explanation，显示静态控件布局" else ""
                    RunLog.event("snapshot.complete", "pkg" to tree.appId, "windowId" to identity.windowId,
                        "route" to if (imageSaved) "image" else "controls", "reason" to if (imageSaved) "paired" else imageReason)
                    val preview = if (recordingStepBatch > 0L && imageSaved) archive.load(savedAt)?.screenshotBytes()?.let {
                        android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size)
                    } else null
                    com.sheepskip.app.ai.DirectMarkFrame(tree,identity,metrics.widthPixels,metrics.heightPixels, preview, savedAt)
                }
                owned?.recycle()
                mainHandler.post { done(result) }
            }.apply { name = "snapshot-local-save" }.start()
        }
        watchdog = Runnable {
            if (!finished && !imageReady) {
                imageReady = true
                imageReason = "timeout"
                complete()
            }
        }
        RunLog.event("snapshot.request", "route" to if (session.includeImage) "image" else "controls")
        fun requestScreenshot() {
            if (!session.includeImage || finished) return
            if (snapshotWindow !== session || directMarkPageGeneration != generation || instance !== this) {
                imageReady = true
                imageReason = "page_changed"
                complete()
                return
            }
            mainHandler.postDelayed(watchdog, 2000)
            try {
                RunLog.event("snapshot.image_request", "route" to "display")
                val callback = object : TakeScreenshotCallback {
                        override fun onSuccess(result: ScreenshotResult) {
                            val copyResult = runCatching {
                                result.hardwareBuffer.use { buffer ->
                                    check(!finished && !imageReady) { "capture_finished" }
                                    check(snapshotWindow === session && directMarkPageGeneration == generation) { "page_changed" }
                                    require(buffer.width.toLong() * buffer.height <= 12_000_000L) { "invalid_dimensions" }
                                    require(buffer.width == metrics.widthPixels && buffer.height == metrics.heightPixels) { "invalid_dimensions" }
                                    val hardware = checkNotNull(android.graphics.Bitmap.wrapHardwareBuffer(buffer, result.colorSpace))
                                    try {
                                        checkNotNull(hardware.copy(android.graphics.Bitmap.Config.ARGB_8888, false))
                                    } finally { hardware.recycle() }
                                }
                            }
                            val copy = copyResult.getOrNull()
                            if (finished || imageReady) { copy?.recycle(); return }
                            bitmap = copy
                            if (copy == null) imageReason = when (copyResult.exceptionOrNull()?.message) {
                                "page_changed" -> "page_changed"
                                "invalid_dimensions" -> "invalid_dimensions"
                                else -> "capture_failed"
                            }
                            imageReady = true
                            complete()
                        }
                        override fun onFailure(errorCode: Int) {
                            if (finished || imageReady) return
                            imageReason = "system_$errorCode"
                            RunLog.event("snapshot.image_failure", "reason" to imageReason)
                            imageReady = true
                            complete()
                        }
                    }
                takeScreenshot(android.view.Display.DEFAULT_DISPLAY, mainExecutor, callback)
            } catch (error: Exception) {
                imageReason = error.javaClass.simpleName
                imageReady = true
                RunLog.event("snapshot.image_failure", "reason" to imageReason)
            }
        }
        captureMarkedPage(appId, metrics.widthPixels, metrics.heightPixels, savedAt, ::requestScreenshot) { result ->
            result.fold(onSuccess = {
                page = it
                // The detached tree is already committed. A later countdown tick must not
                // invalidate an image captured for that same page while its callback is queued.
                complete()
            }, onFailure = {
                if (!finished) {
                    finished = true
                    session.endRead()
                    mainHandler.removeCallbacks(watchdog)
                    bitmap?.recycle(); bitmap = null
                    done(Result.failure(it))
                }
            })
        }
    }

    /** Checks captured evidence ownership, not the now-running target page. This never clicks. */
    internal fun markedEvidenceAllowed(appId: String, identity: com.sheepskip.app.ai.AiRecordingContext): Boolean =
        directMarkActive && instance === this && connectionGeneration == identity.connectionId &&
            engine != null && !sleeping && screenWorkAllowed && !settings.silentMode &&
            !settings.isWhitelisted(appId)

    private val aiCaptureToken = AtomicLong()
    @Volatile private var aiCaptureRequested = false
    val aiCaptureStatus = kotlinx.coroutines.flow.MutableStateFlow("尚未采集")
    private var aiCapturePending: Runnable? = null

    /** Explicit one-shot user request; all root/node reads run on the existing engine lane. */
    fun scheduleAiSnapshot() {
        cancelAiSnapshot()
        val token = aiCaptureToken.get()
        val connection = connectionGeneration
        val eng = engine ?: error("无障碍服务尚未就绪")
        aiCaptureRequested = true
        refreshLearningDelivery()
        aiCaptureStatus.value = "5秒后采集一次，请切换到目标页面"
        val trigger = Runnable {
            aiCapturePending = null
            val requestedGeneration = eventGeneration
            val activities = lastRealActivity.toMap()
            eng.post {
                fun allowed() = aiCaptureToken.get() == token && instance === this &&
                    connectionGeneration == connection && engine === eng && !sleeping && screenWorkAllowed &&
                    !settings.silentMode
                if (!allowed()) {
                    if (aiCaptureToken.get() == token) {
                        aiCaptureStatus.value = "采集已停止：服务或保护状态变化"
                        aiCaptureRequested = false
                        refreshLearningDelivery()
                    }
                    return@post
                }
                var ownedRoot: AccessibilityNodeInfo? = null
                try {
                    val generation = requestedGeneration
                    check(eventGeneration == generation)
                    val root = rootInActiveWindow ?: error("当前窗口没有节点")
                    ownedRoot = root
                    val pkg = root.packageName?.toString() ?: error("无法确认目标应用")
                    require(pkg != packageName && pkg != "com.android.systemui" && !settings.isWhitelisted(pkg)) {
                        "请切换到非白名单的目标应用"
                    }
                    val activity = activities[pkg]
                    require(learningPageAllowed(pkg, activity, packageName)) { "无法确认页面身份" }
                    val window = root.windowId
                    val snapshot = com.sheepskip.app.ai.captureAiNodes(pkg, activity,
                        com.sheepskip.app.ai.AndroidAiCaptureNode(root).also { ownedRoot = null },
                        { allowed() && eventGeneration == generation }, android.os.SystemClock::elapsedRealtimeNanos,
                        maskSensitive = true)
                    check(allowed() && eventGeneration == generation && window >= 0)
                    com.sheepskip.app.ai.AiAssistantStore(java.io.File(noBackupFilesDir, "ai-assistant")).saveSnapshot(snapshot)
                    if (aiCaptureToken.get() == token) aiCaptureStatus.value =
                        "已采集 ${snapshot.nodes.size} 节点${if (snapshot.complete) "" else "（缺树，不可确认启用）"}，返回助手读取"
                } catch (_: Exception) {
                    if (aiCaptureToken.get() == token) aiCaptureStatus.value = "采集未完成，请确认目标窗口和页面身份后重试"
                } finally {
                    @Suppress("DEPRECATION")
                    ownedRoot?.recycle()
                    if (aiCaptureToken.get() == token) {
                        aiCaptureRequested = false
                        refreshLearningDelivery()
                    }
                }
            }
        }
        aiCapturePending = trigger
        check(mainHandler.postDelayed(trigger, 5_000L))
    }

    fun cancelAiSnapshot() {
        aiCaptureToken.incrementAndGet()
        aiCapturePending?.let(mainHandler::removeCallbacks)
        aiCapturePending = null
        aiCaptureRequested = false
        refreshLearningDelivery()
        aiCaptureStatus.value = "采集已取消"
    }

    private fun retireConnection() {
        learning.cancel("服务断连")
        if (directMarkActive) RunLog.event("snapshot.service_interrupt", "reason" to "disconnected")
        stopDirectMark()
        startup.disconnect()
        screenWorkAllowed = false
        sleeping = true
        eventGeneration++
        engine?.setScreenOn(false)
        engine?.dispose()
        engine = null
        unregisterScreenReceiver()
        mainHandler.removeCallbacksAndMessages(null)
        screenCheckQueued.set(false)
        removeSkipToastOverlay()
        keepAliveView?.let { view ->
            runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeViewImmediate(view) }
        }
        keepAliveView = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        /*
         * 安装来源校验：签名与官方证书对不上，直接不启动引擎。
         * 置位后 onAccessibilityEvent 全程短路，服务虽然显示「已开启」，但不做任何点击。
         */
        if (!SignatureCheck.isOfficial(this)) {
            signatureRejected = true
            RunLog.e("SIGNATURE 安装包签名与官方不一致（SDK=${Build.VERSION.SDK_INT}），已停止跳过功能")
            Toast.makeText(this, "此安装包不是官方发布，跳过功能已停用", Toast.LENGTH_LONG).show()
            return
        }
        signatureRejected = false
        instance?.takeIf { it !== this }?.retireConnection()
        val connection = startup.connect()
        connectionGeneration = NEXT_CONNECTION.incrementAndGet()
        KeepAliveDiagnostics.record(this, "a11y_connected", result = "generation=$connectionGeneration")
        instance = this
        if (com.sheepskip.app.priv.AutomationRuntime.isSelected(this)) {
            suspendForAutomation()
            return
        }
        financialLaunch = null
        screenWorkAllowed = false
        engine?.dispose()
        engine = null
        sleeping = true
        maskPending = true
        eventGeneration++
        mainHandler.removeCallbacks(screenStateCheck)
        screenCheckQueued.set(false)
        settings = Settings(applicationContext)
        store = Store(applicationContext)
        RunLog.i("A11Y main bound")
        Thread { A11yRestore.recordBind(applicationContext, connectionGeneration) }.start()
        A11yRestore.reconcileInputService(applicationContext)
        /*
         * 全量 logcat 模式。
         *
         * 发版总闸 `SHIPPING=true` 时一律关；调试版（`SHIPPING=false`）直接全量，
         * 不再要求机器上存在 `files/debug_log_full` —— release 包不可 debug，
         * `run-as` 建不了这个文件，否则每次排查都得额外改一处代码。
         *
         * 正式包也支持运行时开关：`adb shell settings put secure sheepskip_debug 1`
         * 就能临时打开排查输出。这里先刷新一次状态，再决定 verbose。
         */
        com.sheepskip.app.data.DebugGate.refresh(this)
        RunLog.setVerbose(com.sheepskip.app.data.DebugGate.allowed())
        /*
         * 把监听范围限制成「除自己之外的所有已安装应用」。
         *
         * Android 的无障碍服务只能声明白名单：`packageNames` 为空就是监听全部。
         * 监听全部时，系统也会为**羊跳跳自己的界面**构建无障碍节点树，
         * 而节点树是系统进程通过 binder 反向调用应用的 View 拿到的 —— 落在主线程。
         * 应用列表一屏十来行、慢速拖动时每帧内容都在变，实测每帧 UI 时间 13ms，
         * 而同样的滑动在系统设置（没有常驻无障碍服务）里只要 6ms。
         *
         * 排除自己之后，自己的界面不再产生这套开销，跳广告完全不受影响 ——
         * 要跳的本来就是别的应用。
         */
        applyPackageFilter()
        setupKeepAlive()
        /*
         * 先清洗一遍历史遗留的「系统界面固化规则」。
         * 早先引擎把截屏浮窗 (com.oplus.screenshot)、安全中心也当成开屏广告固化过规则,
         * 那些规则永远不会命中, 还会让应用列表里多出「截屏」这种莫名其妙的条目。
         */
        // Local migration/validation belongs to the existing background engine startup lane.
        ensureEngine()
        AppState.serviceRunning.value = true
        registerScreenReceiver()
        // 先注册广播再读取当下实态；重连只做这一条对账路径，不按旧 sleeping 猜测。
        contentEventsOn = false
        reconcileScreenState("service-connected", forceMask = true)
        /*
         * 重连后补回「常驻应用内规则」需要的内容变化订阅。
         *
         * 阅读页插页广告、会员弹窗都是界面变化驱动的，掩码一断就彻底没人管：
         * 用户正停在弹窗上且界面静止时，一条事件都不会来，弹窗会一直挂着。
         * 只对装了这类规则的应用补订（目前是夸克），并补扫一轮把当前这一屏处理掉；
         * 订阅本身不耗电，也不额外起定时器。
         */
        mainHandler.postDelayed({
            if (!isCurrentConnection(connection) || sleeping || !screenWorkAllowed) return@postDelayed
            val eng = engine ?: return@postDelayed
            eng.post {
                if (!isCurrentConnection(connection) || engine !== eng || sleeping ||
                    !screenWorkAllowed || paymentQuiet || paymentResumePending || settings.silentMode
                ) return@post
                val cur = try {
                    val root = rootInActiveWindow ?: return@post
                    try { root.packageName?.toString() } finally {
                        @Suppress("DEPRECATION")
                        root.recycle()
                    }
                } catch (_: Exception) { null }
                if (cur != null && isCurrentConnection(connection) && engine === eng &&
                    !sleeping && screenWorkAllowed && !paymentQuiet && !paymentResumePending &&
                    !settings.silentMode && eng.wantsContentEvents(cur)
                ) eng.resumeInapp(cur)
            }
        }, 900L)
        /*
         * 重连支付判定只读根包名，不遍历节点；Binder 取根不能阻塞主线程。
         * 期间任何窗口事件都会使旧结果失效，不能用旧页面回传覆盖当前支付状态。
         */
        val paymentGeneration = eventGeneration
        Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            if (instance !== this@SkipService || sleeping || !screenWorkAllowed ||
                eventGeneration != paymentGeneration
            ) return@Thread
            val cur = try {
                val root = rootInActiveWindow
                try { root?.packageName?.toString() } finally {
                    @Suppress("DEPRECATION")
                    root?.recycle()
                }
            } catch (_: Exception) { null }
            mainHandler.post {
                if (instance !== this@SkipService || sleeping || !screenWorkAllowed ||
                    eventGeneration != paymentGeneration
                ) return@post
                if (paymentPage(cur, null, packageName) == PaymentPage.SENSITIVE) setPaymentQuiet(true)
            }
        }.apply { name = "sheepskip-service-payment" }.start()
        /*
         * 数据装载全部挪后台线程（2026-11-22 黑屏 P0 第二刀）。
         *
         * onServiceConnected 跑在**主线程**（服务与界面同进程），原来这里同步做：
         *   refreshCounts()（读 localLearned/localUser 文件 + 遍历全规则）
         *   + loadRecords()（60KB+ JSON 解析）
         *   + loadPending / loadLearnedRules / loadUserRules
         * 五次磁盘 IO + JSON 解析全压在主线程。ColorOS 重绑无障碍的时机不可控
         * （开关无障碍、系统回收、覆盖安装后 3~4 秒自动重绑都触发），一旦恰逢
         * 用户切回前台等首帧，主线程被 IO 阻塞几百毫秒 —— 首帧画不出，整屏黑。
         * 这就是「关掉毛玻璃黑屏仍复现」的原因：这条路径与渲染无关。
         *
         * 修法：后台线程算好全部数据，回主线程一次性提交 StateFlow。
         * StateFlow 赋值触发的重组是正常路径，不再是 IO 阻塞点。
         */
        val bindingSettings = settings
        val bindingStore = store
        Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            if (!isCurrentConnection(connection)) return@Thread
            val t0 = android.os.SystemClock.elapsedRealtime()
            val counts = readCounts(bindingSettings)
            val beforeHits = AppState.ruleHits.value
            val hits = bindingStore.loadRuleHits()
            val beforeLoad = AppState.records.value
            val records = bindingStore.loadRecords()
            val beforePending = AppState.pendingLearns.value
            val beforeLearned = AppState.learnedRules.value
            val beforeUserRules = AppState.userRules.value
            val pending = bindingStore.loadPending()
            val learned = bindingStore.loadLearnedRules()
            val userRules = bindingStore.loadUserRules()
            mainHandler.post {
                if (!isCurrentConnection(connection)) return@post
                publishCounts(counts)
                AppState.ruleHits.compareAndSet(beforeHits, hits)
                AppState.records.compareAndSet(beforeLoad, records)
                AppState.pendingLearns.compareAndSet(beforePending, pending)
                AppState.learnedRules.compareAndSet(beforeLearned, learned)
                AppState.userRules.compareAndSet(beforeUserRules, userRules)
                RunLog.i("STARTUP 服务数据装载完成 (${android.os.SystemClock.elapsedRealtime() - t0}ms, 后台线程)")
            }
        }.start()
    }

    /**
     * 诊断（2026-12-02）：事件在入口被丢掉时的采样时刻。
     *
     * 1202_092129 里 08:19 之后 62 分钟零规则求值，但从日志无法区分
     * 「系统没投事件」和「投了但被 sleeping 全丢掉」——两种情况的日志都是空白。
     */
    private var sleepDropAt = 0L
    private var engineNullAt = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val receivedUptime = android.os.SystemClock.uptimeMillis()
        try {
            // Local metadata only. The queue reuses this ID, including after a content merge.
            val callbackId = LogArchives.callbackDiagnostics?.let { diagnostics ->
                val id = GkdServiceEventQueue.nextEventId()
                diagnostics.record(0, MatchStage.Root, "callback_received", entrySource = "service_callback",
                    windowEvent = MatchWindowEvent(event.eventType, event.windowId, event.contentChangeTypes,
                        if (Build.VERSION.SDK_INT >= 28) event.windowChanges else null,
                        event.eventTime, event.packageName?.toString(), event.className?.toString(),
                        eventId = id, callbackUptimeMillis = receivedUptime))
                id
            }
            dispatchAccessibilityEvent(event, receivedUptime, callbackId)
        } finally {
            val cost = android.os.SystemClock.uptimeMillis() - receivedUptime
            if (cost >= 32L && RunLog.isEnabled()) {
                RunLog.sampleEvent("native:callback:${event.eventType}:${event.windowId}", 2_000L,
                    "native.callback", "pkg" to event.packageName?.toString(),
                    "eventType" to event.eventType, "windowId" to event.windowId,
                    "queueDelayMs" to (receivedUptime - event.eventTime).coerceAtLeast(0),
                    "durationMs" to cost)
            }
        }
    }

    private fun dispatchAccessibilityEvent(event: AccessibilityEvent, receivedUptime: Long, callbackId: Long?) {
        fun filtered(reason: String) {
            if (callbackId == null) return
            LogArchives.callbackDiagnostics?.record(0, MatchStage.Root, reason, entrySource = "callback_filter",
                eventBatch = MatchEventBatch(listOf(callbackId), null))
        }
        val evPkg = event.packageName?.toString()
        val t = event.eventType
        // 只诊断目标应用的单击；入口闸门前不读取控件或页面文字。
        val recordingInput = com.sheepskip.app.engine.isRecordingClick(t) &&
            this::settings.isInitialized && settings.captureEnabled && evPkg == settings.capturePkg
        if (recordingInput) {
            RunLog.event("recording.input_received", "pkg" to evPkg, "eventType" to t,
                "windowId" to event.windowId, "eventClass" to event.className?.toString(),
                "queueDelayMs" to (android.os.SystemClock.uptimeMillis() - event.eventTime).coerceAtLeast(0),
                "entryGate" to when {
                    instance !== this -> "stale_instance"
                    signatureRejected -> "signature_rejected"
                    com.sheepskip.app.priv.AutomationRuntime.selected -> "automation_selected"
                    else -> "passed"
                },
                "reason" to when {
                    sleeping || !screenWorkAllowed -> "screen_blocked"
                    settings.silentMode -> "silent"
                    paymentQuiet || paymentResumePending -> "payment_manual"
                    engine == null -> "engine_pending"
                    else -> "received"
                })
        }
        if (instance !== this) return filtered("stale_instance")
        if (signatureRejected) return filtered("signature_rejected")
        if (com.sheepskip.app.priv.AutomationRuntime.selected) return filtered("automation_selected")
        val windowEvent = t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || t == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        val markPageEvent = t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            t == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || t == AccessibilityEvent.TYPE_VIEW_SCROLLED
        if (directMarkActive && evPkg != packageName && markPageEvent) {
            // Only a known, distinct backing window may refresh without invalidating the popup.
            // Window transitions always win, including a change back to the host Activity.
            val backingRefresh = t != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                snapshotWindow?.backingChanged(event.windowId, evPkg) == true
            if (!backingRefresh && (t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || t == AccessibilityEvent.TYPE_VIEW_SCROLLED))
                snapshotPageGeneration++
            // 手动冻结不把同窗轮播、倒计时、布局刷新当切页；真实窗口切换仍使配对失效。
            val textRefresh = t == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                snapshotWindow?.ignoresContentRefresh(event.windowId, evPkg) == true
            if (!textRefresh && !backingRefresh) {
                if (snapshotWindow?.isReading == true) RunLog.sampleEvent("snapshot:invalidate:$evPkg:$t:${event.windowId}".take(256),
                    250L,"snapshot.invalidated","pkg" to evPkg,"eventType" to t,
                    "windowId" to event.windowId,"eventClass" to event.className?.toString(),
                    "reason" to "window_or_layout_changed")
                directMarkPageGeneration++
            }
        }
        if (com.sheepskip.app.engine.GkdExecutionHost.READY_FOR_DEVICE && evPkg != packageName &&
            RunLog.isEnabled() && (windowEvent || t == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                t == AccessibilityEvent.TYPE_VIEW_CLICKED || t == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START)) {
            val gate = when {
                sleeping || !screenWorkAllowed -> "screen_blocked"
                settings.silentMode -> "silent"
                paymentQuiet || paymentResumePending -> "payment_blocked"
                engine == null -> "engine_pending"
                else -> "received"
            }
            RunLog.sampleEvent("native:ingress:$evPkg:$t:${event.windowId}:$gate".take(256),
                if (t == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) 2_000L else 250L,
                "native.ingress", "pkg" to evPkg, "eventType" to t, "windowId" to event.windowId,
                "eventClass" to event.className?.toString(), "reason" to gate,
                // eventTime 与 uptimeMillis 同时钟；不与 elapsedRealtime 混减。
                "queueDelayMs" to (receivedUptime - event.eventTime).coerceAtLeast(0),
                "durationMs" to (android.os.SystemClock.uptimeMillis() - receivedUptime),
                "consumed" to (t == AccessibilityEvent.TYPE_VIEW_CLICKED && settings.captureEnabled))
        }
        // 对齐 GKD：选中包 + 覆盖层事件特征，不把输入法自己的设置页整包屏蔽。
        if (t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            paymentPage(evPkg, event.className?.toString(), packageName) == PaymentPage.SENSITIVE) {
            confirmedPaymentOwner = evPkg
            confirmedPaymentWindow = event.windowId
            setPaymentQuiet(true)
        }
        val keyboard = engine?.isKeyboardEvent(evPkg, event.recordCount, event.action, event.isFullScreen) == true
        if (keyboard && (windowEvent || t == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)) return filtered("keyboard")
        if (windowEvent) eventGeneration++
        if (sleeping || !screenWorkAllowed) {
            // 窗口事件仅触发实态对账；锁屏/AOD也会投递，不能据此认定屏幕亮着。
            if (windowEvent) {
                requestScreenStateCheck("blocked-window-event")
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - sleepDropAt > 30_000L) {
                    sleepDropAt = now
                    RunLog.i(
                        "DROP sleeping=$sleeping screenWorkAllowed=$screenWorkAllowed " +
                            "pkg=${event.packageName} cls=${event.className}"
                    )
                }
            }
            return filtered("screen_blocked")
        }
        /*
         * 自己界面的事件直接丢（对齐 GKD 的 OwnAppEvent 早退）。
         *
         * 监听范围从 2026-11-17 起固定为「全部」，系统也会为羊跳跳自己的界面
         * 建节点树并把内容变化/点击投过来。那些事件对我们没有任何价值 ——
         * 自己的界面里不可能有广告 —— 但每一条都要走一遍引擎入口和前台判断。
         *
         * 只放行窗口切换：引擎要靠它知道「前台变成自己了」，据此停掉开屏扫描。
         */
        if (evPkg == packageName &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) return filtered("own_app")
        // 正常启动在途时不重复构建；上一次确实失败才由真实事件补建。
        ensureEngine()
        /*
         * 静默（首页大开关关掉）: 规则一条都不跑。
         *
         * 这一层比引擎里那道更早 —— 内容变化/点击/滚动这些高频事件在这里就断掉，
         * 连 `verifiedActivity()` 的 PackageManager 查询都不做。
         * 只把「换应用」转给引擎，让它记住前台是谁（见 RuleEngine.onWindowStateChanged）。
         * 用 `engine?.` 而不是 `engine ?:` —— 静默期间没必要为了一条事件去 buildEngine。
         */
        if (settings.silentMode) {
            if (learning.visible) learning.cancel("静默")
            if (directMarkActive) stopDirectMark()
            financialLaunch = null
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                val p = event.packageName?.toString()
                val c = event.className?.toString()
                // 同样回引擎线程：它会改会话/前台包状态，和事件路径共用同一串行队列
                engine?.let { current -> current.post {
                    if (!current.isKeyboardInput(p) || (p != null && c != null && isDeclaredActivity(p, c))) {
                        current.onWindowStateChanged(p, c)
                    }
                } }
            }
            return filtered("silent")
        }
        /*
         * 支付场景先降权, 再决定要不要把事件交给引擎。
         *
         * 顺序很重要: 微信/支付宝是在页面**显示出来**的时候读 AccessibilityServiceInfo 的,
         * 我们要在它的检测之前或同一拍把能力收窄。放在最前面比放在引擎里更早一点点。
         */
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val p = event.packageName?.toString()
            val c = event.className?.toString()
            // 即便厂商把软键盘上报成全屏，也不能用它解除现有支付保护或覆盖已确认的启动页。
            val selectedIme = engine?.isSelectedInputMethod(p) == true
            if ((paymentQuiet || paymentResumePending) && selectedIme) return filtered("payment_ime")
            if (!selectedIme) {
                val page = paymentPage(p, c, packageName)
                val eventWindowId = event.windowId
                val scene = keepPaymentProtection(page, confirmedPaymentOwner, confirmedPaymentWindow,
                    p, c, eventWindowId, event.isFullScreen, alreadyQuiet = paymentQuiet || paymentResumePending)
                val previousLaunch = financialLaunch
                val launchOwner = p?.takeIf { !scene &&
                    (page == PaymentPage.LAUNCH || page == PaymentPage.HOME ||
                        page == PaymentPage.ORDINARY && isFinancialHost(p)) && eventWindowId >= 0 }
                financialLaunch = if (launchOwner == null) null
                    else previousLaunch?.takeIf { it.pkg == launchOwner && it.windowId == eventWindowId && it.page == page }
                        ?: FinancialLaunch(launchOwner, eventWindowId, page)
                if ((scene != paymentQuiet || previousLaunch != financialLaunch) && RunLog.isEnabled()) {
                    RunLog.event("payment.scene", "pkg" to p, "eventClass" to c,
                        "reason" to page.name.lowercase(), "enabled" to scene, "windowId" to eventWindowId)
                }
                if (page == PaymentPage.SENSITIVE) {
                    confirmedPaymentOwner = p
                    confirmedPaymentWindow = event.windowId
                } else if (!scene) {
                    confirmedPaymentOwner = null
                    confirmedPaymentWindow = -1
                }
                if (scene != paymentQuiet || paymentResumePending || maskPending) setPaymentQuiet(scene)
            }
        }
        // 静默期间不处理任何事件 —— 只靠窗口状态事件判断何时离开
        if ((paymentQuiet || paymentResumePending) && !manualInputRequested()) return filtered("payment_blocked")
        val e = engine ?: run {
            val now = System.currentTimeMillis()
            if (now - engineNullAt > 30_000L) {
                engineNullAt = now
                RunLog.i("DROP engine=null pkg=$evPkg type=$t")
            }
            return filtered("engine_pending")
        }
        if (e.profiling) RunLog.i("EVT type=$t pkg=$evPkg cls=${event.className}")
        /*
         * 全量订阅只为让系统把节点树建起来；真正要处理的只有下面这几类。
         * 其余（文字变化、滚动、焦点、通知…）在入口直接丢掉，不查 Activity、
         * 不抓树、不写状态 —— 省电靠这里，不靠少订事件。
         */
        if (t != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            t != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            t != AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
            t != AccessibilityEvent.TYPE_VIEW_CLICKED &&
            t != AccessibilityEvent.TYPE_TOUCH_INTERACTION_START &&
            t != AccessibilityEvent.TYPE_VIEW_SCROLLED &&
            t != AccessibilityEvent.TYPE_VIEW_LONG_CLICKED
        ) return filtered("unsupported_type")
        /*
         * 自己界面里的高频事件一律不进引擎。
         *
         * 应用列表搜索框打字（每字符一条 CONTENT_CHANGED）、输入法弹起 / 收起、
         * 页面切换（WINDOWS_CHANGED）、点开关（VIEW_CLICKED）都会源源不断送到服务。
         * z62 只在 RuleEngine.onContentChanged 里挡了自己的包名，窗口变化那条路
         * 仍会走到 onWindowsChanged → run() → 抓一次自己的整棵树，所以打字与
         * 打开详情页还是发涩。这里统一在分发口挡掉，只保留低频的
         * TYPE_WINDOW_STATE_CHANGED（会话归属、切回自己清前台包都靠它）。
         */
        if (event.packageName?.toString() == packageName &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) return filtered("own_app")
        // 事件 source 直点已停用：广告期 37 条 EVTDIAG 全是
        // children=0 visible=false rect=0，这条根同样拿不到节点，
        // 留着只会多一次 IPC 与日志噪音。诊断方法保留在 handleEventSource 里备查。
        if (com.sheepskip.app.engine.GkdExecutionHost.READY_FOR_DEVICE &&
            (t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            t == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || t == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            t == AccessibilityEvent.TYPE_VIEW_CLICKED && (settings.captureEnabled || RunLog.isEnabled() ||
                com.sheepskip.app.data.LogArchives.status.value.active) && !keyboard)) {
            if (e.waitingForApp != null && windowEvent && evPkg != packageName &&
                (Build.VERSION.SDK_INT < 33 || event.displayId == android.view.Display.DEFAULT_DISPLAY) &&
                (t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || Build.VERSION.SDK_INT < 28 ||
                    event.windowChanges and (AccessibilityEvent.WINDOWS_CHANGE_ADDED or
                        AccessibilityEvent.WINDOWS_CHANGE_REMOVED or AccessibilityEvent.WINDOWS_CHANGE_ACTIVE or
                        AccessibilityEvent.WINDOWS_CHANGE_FOCUSED) != 0)) {
                // 即使只有桌面窗口移除且包名为空，也要核对当前应用；不从事件猜包名。
                learning.windowChanged()
            }
            e.enqueueNativeEvent(event, callbackId) { pkg, cls ->
                // Lookup runs on the bounded engine queue, never on the service main thread.
                cls?.takeIf { pkg != null && isDeclaredActivity(pkg, it) }
            }?.let { filtered(it) }
            return
        }
        filtered("outside_native_queue")
        when (event.eventType) {
            /*
             * 三个「会去抓树」的入口统一投到引擎线程（2026-11-18 ANR 修复）。
             *
             * 这里只做字段拷贝 —— `event` 在回调返回后会被回收，不能把它带进闭包。
             * `verifiedActivity()` 本身也是一次 PackageManager 查询，一并挪进引擎线程。
             */
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val c = event.className?.toString()
                val windowId = event.windowId
                e.post {
                    val declared = evPkg != null && c != null && isDeclaredActivity(evPkg, c)
                    if (e.isKeyboardInput(evPkg) && !declared) return@post
                    e.onWindowStateChanged(evPkg, verifiedActivity(evPkg, c, declared), if (declared) windowId else -1)
                }
            }
            // 带上包名: 通知栏 / 截屏浮窗 的内容变化也走这条, 引擎要能分辨它不是应用在动
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                val windowId = event.windowId
                e.postScanEvent("content:$evPkg") { e.onContentChanged(evPkg, windowId) }
            }
            // 有新窗口出现 (弹窗最可靠的信号): 不受开屏窗口时长限制
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                val p = event.packageName?.toString()
                val c = event.className?.toString()
                /*
                 * 带上 activity（2026-11-19 酷安实测）。
                 *
                 * 酷安「搜索框 → 搜索结果页」不抛 WINDOW_STATE_CHANGED，只抛
                 * WINDOWS_CHANGED：引擎的 currentActivity 一直停在 `SuperSearchActivity`，
                 * 而订阅里「局部广告-信息流广告」限定 `SuperSearchResultActivity` ——
                 * activityIds 不匹配 → 规则永远不进候选 → 信息流广告跳不掉。
                 * 这条事件同样带类名，`verifiedActivity()` 会过滤掉 View 类名。
                 */
                val windowChanges = if (android.os.Build.VERSION.SDK_INT >= 28) event.windowChanges else 0
                val windowId = event.windowId
                e.postScanEvent("windows:$p:$c:$windowChanges") {
                    e.onWindowsChanged(p, verifiedActivity(p, c), windowChanges, windowId)
                }
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val keyboardInput = keyboard || e.isKeyboardInput(evPkg)
                e.onUserInput(keyboard = keyboardInput)
                if (!keyboardInput) e.onUserClick(event)
            }
            // 滑动 / 长按 / 触摸开始: 只用来标记「人在操作手机」, 不做任何扫描
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> e.onUserInput(keyboard = keyboard || e.isKeyboardInput(evPkg))
        }
    }

    private var lastEvtDiagAt = 0L

    /**
     * 事件自带 source 是另一条根。
     *
     * `rootInActiveWindow` 在微信小程序里返回 1 个空节点，但 AccessibilityEvent
     * 的 source 是真实节点（实测 children=25 的 ListView）。这里做两件事：
     *  1. 把**结构信息**写进运行日志（文本数量 / 长度 / 是否像跳过按钮 / 类名、
     *     子节点数、bounds），不写任何界面文字原文；
     *  2. 把 source 交给引擎的文字索引闸门，作为 root 之外的另一条抓树入口。
     * 限频 300ms，点击仍走原来的会话 / 冷却 / 严格标签 / 面积 / 可见闸门。
     */
    private fun handleEventSource(
        event: AccessibilityEvent,
        e: com.sheepskip.app.engine.RuleEngine
    ) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastEvtDiagAt < 300L) return
        lastEvtDiagAt = now
        val texts = try { event.text } catch (_: Exception) { null }
        val size = texts?.size ?: 0
        val maxLen = texts?.maxOfOrNull { it?.length ?: 0 } ?: 0
        val skipLike = texts?.any {
            val s = it?.toString()?.trim().orEmpty()
            s.length <= 8 && (s == "跳过" || s == "跳過" || s.startsWith("跳过") || s.startsWith("跳過"))
        } == true
        val src = try { event.source } catch (_: Exception) { null }
        val srcInfo = if (src == null) {
            "source=null"
        } else {
            try {
                val info = buildString {
                    append("cls=").append(
                        try { src.className?.toString()?.substringAfterLast('.') } catch (_: Exception) { null } ?: "?"
                    )
                    append(" children=").append(try { src.childCount } catch (_: Exception) { -1 })
                    append(" visible=").append(try { src.isVisibleToUser } catch (_: Exception) { false })
                    append(" srcTextLen=").append(try { src.text?.length ?: 0 } catch (_: Exception) { 0 })
                    val r = android.graphics.Rect()
                    try { src.getBoundsInScreen(r) } catch (_: Exception) {}
                    append(" rect=").append(r)
                }
                try {
                    e.onEventSource(src, event.packageName?.toString().orEmpty())
                } catch (_: Exception) {
                }
                info
            } finally {
                try { src.recycle() } catch (_: Exception) {}
            }
        }
        RunLog.i(
            "EVTDIAG pkg=${event.packageName?.toString() ?: "?"} type=${event.eventType} " +
                "cls=${event.className?.toString()?.substringAfterLast('.')} " +
                "texts=$size maxLen=$maxLen skipLike=$skipLike $srcInfo"
        )
    }

    /**
     * 外部调用用：把当前界面的节点结构存成文本，返回文件路径。
     *
     * 只记**结构**（类名、控件 id、位置、是否可点、是否可见、有几个字的文字），
     * **不记界面文字原文** —— 与「不保存界面文字」的承诺保持一致。
     * 需要看原文的话，用 uiautomator dump，那条路本来就不经过本应用。
     */
    fun captureSnapshotToFile(): String? {
        val root = try { rootInActiveWindow } catch (_: Exception) { null } ?: return null
        val sb = StringBuilder()
        sb.append("羊跳跳 节点快照\n")
        sb.append("时间: ").append(
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA)
                .format(java.util.Date())
        ).append('\n')
        sb.append("包名: ").append(root.packageName ?: "?").append("\n\n")
        var count = 0
        fun walk(info: AccessibilityNodeInfo, depth: Int) {
            if (count >= MAX_SNAPSHOT_NODES || depth > MAX_SNAPSHOT_DEPTH) return
            count++
            val r = android.graphics.Rect()
            try { info.getBoundsInScreen(r) } catch (_: Exception) {}
            val cls = try {
                info.className?.toString()?.substringAfterLast('.')
            } catch (_: Exception) {
                null
            } ?: "?"
            val txtLen = try { info.text?.length ?: 0 } catch (_: Exception) { 0 }
            val descLen = try { info.contentDescription?.length ?: 0 } catch (_: Exception) { 0 }
            val vid = try { info.viewIdResourceName?.substringAfterLast('/') } catch (_: Exception) { null }
            sb.append("  ".repeat(depth)).append(cls)
            if (!vid.isNullOrEmpty()) sb.append(" #").append(vid)
            sb.append(" [").append(r.left).append(',').append(r.top)
                .append('-').append(r.right).append(',').append(r.bottom).append(']')
            if (txtLen > 0) sb.append(" text=").append(txtLen).append("字")
            if (descLen > 0) sb.append(" desc=").append(descLen).append("字")
            try { if (info.isClickable) sb.append(" clickable") } catch (_: Exception) {}
            try { if (!info.isVisibleToUser) sb.append(" invisible") } catch (_: Exception) {}
            sb.append('\n')
            val n = try { info.childCount } catch (_: Exception) { 0 }
            for (i in 0 until n) {
                val c = try { info.getChild(i) } catch (_: Exception) { null } ?: continue
                walk(c, depth + 1)
                try { c.recycle() } catch (_: Exception) {}
            }
        }
        try {
            walk(root, 0)
        } catch (_: Exception) {
        }
        sb.append("\n共 ").append(count).append(" 个节点\n")
        return try {
            val dir = java.io.File(filesDir, "snapshots").apply { mkdirs() }
            val stamp = java.text.SimpleDateFormat("MMdd_HHmmss", java.util.Locale.CHINA)
                .format(java.util.Date())
            val f = java.io.File(dir, "snapshot_$stamp.txt")
            f.writeText(sb.toString())
            f.absolutePath
        } catch (e: Exception) {
            null
        }
    }

    override fun onInterrupt() {
        if (directMarkActive) RunLog.event("snapshot.service_interrupt")
    }

    /** pkg/类名 → 是不是真实 Activity（LruCache 256，够覆盖常用页面） */
    private val activityCache = LruCache<String, Boolean>(256)

    /** 每个应用最后一次被确认过的真实 Activity */
    private val lastRealActivity = HashMap<String, String>()

    /**
     * 事件里的 className 到底是不是一个真实的 Activity。
     *
     * 无障碍事件提供的 className 不可信：部分 ROM 在弹窗 / Toast 上会把
     * `android.widget.TextView` 这类控件类名当成窗口类名报上来。旧代码直接拿它当 Activity，
     * 于是同一个界面会被判成「换了页面」，按 Activity 名做的判据（SPLASH_ACT_STRONG、
     * isMainScreenAct）全部失准 —— 表现就是同一个开屏点两次、震两声。
     *
     * 这里用 PackageManager 查一次（带缓存），确认是真实 Activity 才更新；
     * 不是的话沿用上一次确认过的那个。
     *
     * 注意边界：**只用于滤噪声**，不替代任何开屏判据。开屏广告经常挂在 MainActivity /
     * HomeActivity 上（天猫精灵、豆瓣都是），真实 Activity 名本来就不含开屏语义，
     * 所以 SPLASH_ACT_STRONG 那套字符串判据必须保留。
     */
    private fun verifiedActivity(pkg: String?, cls: String?, declared: Boolean? = null): String? {
        if (pkg == null || cls.isNullOrEmpty()) return null
        // 系统控件类名不可能是应用 Activity，连查询都省了
        if (cls.startsWith("android.") || cls.startsWith("com.android.internal.")) {
            return lastRealActivity[pkg]
        }
        return if (WindowPageClass.isPage(pkg, cls, declared ?: isDeclaredActivity(pkg, cls))) {
            lastRealActivity[pkg] = cls
            cls
        } else {
            lastRealActivity[pkg]
        }
    }

    private fun isDeclaredActivity(pkg: String, cls: String): Boolean {
        if (cls.isEmpty() || cls.startsWith("android.") || cls.startsWith("com.android.internal.")) return false
        val key = "$pkg/$cls"
        val cached = activityCache.get(key)
        if (cached != null) return cached
        val declared = try {
            packageManager.getActivityInfo(ComponentName(pkg, cls), 0)
            true
        } catch (_: Exception) {
            false
        }
        activityCache.put(key, declared)
        return declared
    }

    /**
     * 事件订阅掩码。
     *
     * 无障碍事件是系统**推**给我们的: 只要订阅了, 哪怕回调里第一行就 return, 那条事件
     * 也已经跨进程投递过来了 —— 省电必须从订阅层做起, 而不是在回调里挡。
     *
     * 所以分两档:
     *   - 常态只订阅窗口状态 / 窗口增删 / 点击 / 触摸开始。这几类一天加起来也就几百条。
     *   - **开屏窗口内**才加上 `typeWindowContentChanged`, 因为开屏广告常常是延时渲染的,
     *     只靠窗口事件会错过它。
     *
     * 内容变化事件在信息流里是最密集的一类 (滑一屏几十条), 而它只在开屏那十几秒有用 ——
     * 窗口一结束引擎就把它摘掉, 之后刷多久都不会再有事件进来。
     */
    private var contentEventsOn = false

    /*
     * 支付静默 —— 这一块是 2026-10-29 一整晚实验的结论, 别再凭直觉改。
     *
     * 现象: 打开支付宝的基金 / 理财页面, 顶部弹「支付环境有风险 / 羊跳跳正在通过
     * 无障碍服务控制设备」。我们原本以为是「能力太强被检测」, 于是做了三组对照实验,
     * 每次都冷启动支付宝、进同一个基金页、连拍 8 帧比对顶部:
     *
     *   1. 把 enabled_accessibility_services 清空(服务整个不存在) -> 提示消失
     *   2. capabilities 从 33 降到 1(去掉 canPerformGestures)      -> 提示还在
     *   3. capabilities 降到 0(连 canRetrieveWindowContent 也去掉) -> 提示还在
     *      同时 eventTypes 收到只剩窗口事件、flags 清空           -> 提示还在
     *
     * 结论: 支付宝**只看「有没有第三方无障碍服务在应用列表里跑着」**, 与能力组合、
     * 事件订阅、flags 全部无关。所以运行期降权对它是无效的 —— 这也解释了为什么
     * 早先那版「收窄 eventTypes」的降权从来没让提示消失过。
     *
     * 又及: 之前那版降权其实一次都没触发过。支付宝的 Activity 几乎全是 `.AlipayLogin`
     * (dumpsys topResumedActivity 实测), 而关键词表里有 "pay" —— Alipay 正好含 pay。
     *
     * 既然降权对支付宝没用, 就别为了它牺牲功能: 支付宝**不参与**静默, 开屏照跳。
     * 保留静默的只剩两类「真的可能按能力判风险、且本来就没有广告可跳」的场景:
     *   - 金融应用的交易、验证或不明页面（明确识别的启动页照常）；
     *   - 微信 / 淘宝 / 京东 / 美团里的收银台页面(按 Activity 名)。
     *
     * 想彻底消掉支付宝那句提示, 只有一条路: 在它前台时让服务**不存在**
     * (disableSelf 或改写 enabled_accessibility_services)。那需要额外权限,
     * 而且关掉之后没有任何事件能把我们叫回来, 得另起一个常驻轮询服务 —— 详见 README。
     */
    private var confirmedPaymentOwner: String? = null
    private var confirmedPaymentWindow = -1
    private data class FinancialLaunch(val pkg: String, val windowId: Int, val page: PaymentPage)
    @Volatile private var financialLaunch: FinancialLaunch? = null
    @Volatile private var paymentQuiet = false
    @Volatile private var paymentResumePending = false
    @Volatile private var eventGeneration = 0L

    internal fun financialLaunchAllowed(pkg: String, windowId: Int?): Boolean =
        !paymentQuiet && !paymentResumePending

    internal fun financialActionAllowed(pkg: String, windowId: Int?, rule: Rule): Boolean =
        !paymentQuiet && !paymentResumePending

    /** 保活用的 1x1 悬浮窗（GKD 的 A11yService 也是这么做的） */
    private var keepAliveView: android.view.View? = null

    /**
     * 挂一个 1×1 像素的透明无障碍悬浮窗。
     *
     * GKD 的 `A11yService.kt` 里就有这个：`TYPE_ACCESSIBILITY_OVERLAY` 的 1x1 view。
     * 作用不是显示任何东西，而是让系统认为这个无障碍服务「有可见窗口」，
     * 从而把它排在更不容易被回收的优先级上。
     *
     * 对「软重启后被直接关闭」这种场景它救不了（那时进程都没了），
     * 能否减少后台回收仍取决于系统。
     */
    private fun setupKeepAlive() {
        if (keepAliveView != null) return
        try {
            val wm = getSystemService(WINDOW_SERVICE) as android.view.WindowManager
            val v = android.view.View(this)
            val params = android.view.WindowManager.LayoutParams(
                1, 1,
                android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                android.graphics.PixelFormat.TRANSLUCENT
            )
            params.gravity = android.view.Gravity.TOP or android.view.Gravity.START
            wm.addView(v, params)
            keepAliveView = v
        } catch (e: Exception) {
            RunLog.w("KEEPALIVE failed: ${e.message}")
        }
    }

    /**
     * 把无障碍监听范围限制成「除自己之外的所有已安装应用」。
     *
     * Android 只提供白名单（`packageNames` 为空 = 监听全部），没有黑名单。
     * 监听全部时系统会**也为自己应用的界面**构建无障碍节点树 —— 那棵树是
     * system_server 通过 binder 反向调用应用的 View 拿到的，每次都落在主线程。
     * 应用列表慢速拖动时每帧内容都在变，实测每帧 UI 时间 13ms，
     * 而同样滑动在系统设置里只要 6ms（那边没有常驻无障碍服务）。
     *
     * 依赖 `QUERY_ALL_PACKAGES`（清单里已声明、设备上已授权），
     * 拿不到完整列表时**放弃设置**，退回监听全部 —— 宁可慢一点，也不能漏跳。
     *
     * 监听范围只影响「系统把哪些应用的事件投给我们」，不影响取控件树和点击能力。
     */
    /**
     * 监听范围：固定「全部」，只写一次。
     *
     * 2026-11-17 退役白名单机制，原因有两条，都是实测出来的：
     *
     * 1. **白名单会让小程序变成空树。** 2026-11-15 A/B 已证实：GKD 监听全部时
     *    微信小程序窗口的树 nodes=1 → 47→346 并成功跳过；只开羊跳跳、白名单
     *    只列已装应用时，24 轮全是空树。列表里有 `com.tencent.mm` 也没用 ——
     *    小程序的独立窗口（`:appbrand0`）不在白名单过滤的投递范围里。
     * 2. **每次改范围都要写 `serviceInfo`，代价是主线程同步等 system_server。**
     *    原来 onPause/onResume 各写一次，一次前台往返就是两写，慢的时候直接
     *    卡住几秒、tab 点不动。GKD 全仓库一次都不写 serviceInfo，靠 XML 静态配置。
     *
     * 还有一处致命时序：老代码 `val names = allButSelf ?: return` —— 白名单是
     * 后台线程算的，没算好时 onPause 的调用**直接返回什么都不设**，监听范围就
     * 卡在上一次的状态里。软重启后 `onServiceConnected` 重跑、此时若界面在前台，
     * 范围会被设成「除自己」，而这一次 return 让它再也改不回来 —— 这就是
     * 「软重启之后小程序又跳不掉了」。
     *
     * 自己的界面不再靠收缩监听范围来省开销，改由 [onAccessibilityEvent] 入口丢弃。
     */
    /**
     * 监听范围：**固定为全部，且运行期一次都不写**。
     *
     * 2026-11-17 修正（此前是一个每 100~300ms 一次的死循环）：
     *   原来这里写一次 `serviceInfo.packageNames = null`，想「固定监听全部」。
     *   但清单里的 `accessibility_service_config.xml` **根本没配 packageNames**，
     *   默认就是监听全部 —— 这次写入本身是多余的。
     *
     *   更糟的是：写一次 serviceInfo 会让 system_server 重建监听集合并**重绑本服务**，
     *   重绑会创建**新的 AccessibilityService 实例**，实例字段 `scopeApplied` 随之复位，
     *   于是 onServiceConnected 又写一次 —— 形成
     *   「写 → 重绑 → 再写 → 再重绑」的循环。
     *
     *   实测日志：`A11Y scope listen ALL (fixed)` 每 100~300ms 一条，
     *   表现就是「切回前台后界面卡住、底部导航点不动」，
     *   同时首页把「服务未开启」误判成真，弹出模态的「运行权限不完整」面板盖住底栏。
     *
     *   GKD 全仓库 0 次写 serviceInfo，现在对齐。
     */
    fun setSelfExcluded(exclude: Boolean) {
        RunLog.i("A11Y scope 固定为全部 (XML 默认, 不做运行期写入)")
    }

    private fun applyPackageFilter() {
        setSelfExcluded(true)
    }

    /** 只由后台启动线程构造和读取规则；匹配规则仍以仓库为准。 */
    @Suppress("UNUSED_PARAMETER")
    private fun buildEngineInstance(repo: RuleRepository, settings: Settings, store: Store, cleanUser: List<Rule>): RuleEngine {
        // 构造后再初始化的操作若抛异常，清理已启动的引擎线程。
        val eng = RuleEngine(
            service = this,
            settings = settings,
            repo = repo,
            store = store,
            onSkip = ::handleSkip,
            onLearn = ::handleLearn,
            onRuleHit = ::handleRuleHit
        )
        try {
            // 本机规则从统一台账派生，不把 Store 的快照再次加入匹配链路。
            eng.learnedRules = repo.localLearned()
            eng.userRules = repo.localUser().filterNot { RuleEngine.isNoRuleTarget(it.pkg) }
            // 判断行默认常开；整树和现场归档各由独立文件开关控制。
            eng.debugDump = com.sheepskip.app.data.DebugGate.allowed() &&
                !java.io.File(filesDir, "debug_log_off").exists()
            eng.debugDumpTree = com.sheepskip.app.data.DebugGate.allowed() &&
                java.io.File(filesDir, "debug_dump_tree").exists()
            eng.huntTree = com.sheepskip.app.data.DebugGate.allowed() &&
                java.io.File(filesDir, "hunt_tree").exists()
            return eng
        } catch (error: Exception) {
            eng.dispose()
            throw error
        }
    }

    /** 调试总闸变化时立即同步旧引擎，避免关了logcat却仍在构造树dump/归档。 */
    fun refreshDebugFlags() {
        val allowed = com.sheepskip.app.data.DebugGate.allowed()
        RunLog.setVerbose(allowed)
        val currentEngine = engine ?: return
        currentEngine.post {
            val active = com.sheepskip.app.data.DebugGate.allowed()
            currentEngine.debugDump = active && !java.io.File(filesDir, "debug_log_off").exists()
            currentEngine.debugDumpTree = active && java.io.File(filesDir, "debug_dump_tree").exists()
            currentEngine.huntTree = active && java.io.File(filesDir, "hunt_tree").exists()
        }
    }

    private fun isCurrentConnection(connection: ServiceStartupState.Connection): Boolean =
        instance === this && startup.connection === connection

    /** 正常绑定与真实事件共用同一占位，失败才允许下一次事件补建。 */
    private fun ensureEngine(cleanUser: List<Rule>? = null) {
        if (engine != null) return
        val attempt = startup.request(android.os.SystemClock.elapsedRealtime()) ?: return
        val connection = attempt.connection
        val bindingSettings = settings
        val bindingStore = store
        val logTag = if (attempt.retry) "HEAL" else "STARTUP"
        fun failed(error: Exception) {
            if (!isCurrentConnection(connection) || !startup.complete(attempt, success = false)) return
            RunLog.w("$logTag buildEngine: ${error.message}")
        }
        try {
            Thread {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    if (!isCurrentConnection(connection)) return@Thread
                    val repo = (application as SkipApp).repo
                    if (!repo.loaded) repo.loadBlocking()
                    if (!isCurrentConnection(connection)) return@Thread
                    val rawUser = cleanUser ?: bindingStore.loadUserRules()
                    val user = rawUser.filterNot { RuleEngine.isNoRuleTarget(it.pkg) }
                    if (!isCurrentConnection(connection)) return@Thread
                    if (user.size != rawUser.size) {
                        bindingStore.saveUserRules(user)
                        RunLog.i("CLEAN 移除 ${rawUser.size - user.size} 条系统界面固化规则")
                    }
                    val t0 = android.os.SystemClock.elapsedRealtime()
                    val eng = buildEngineInstance(repo, bindingSettings, bindingStore, user)
                    // 尚未发布引擎，在已有启动工作线程预热一次，避免首个键盘事件绕过缓存。
                    eng.refreshInputMethods()
                    if (!mainHandler.post {
                        if (!isCurrentConnection(connection) || !startup.complete(attempt, success = true)) {
                            eng.dispose()
                            return@post
                        }
                        // 只由被接受的代次更新仓库回调与引擎；复用该代次的 Settings。
                        repo.userDisabled = { pkg, ruleId -> bindingSettings.isRuleDisabled(pkg, ruleId) }
                        engine = eng
                        eng.setPaymentQuiet(paymentQuiet || paymentResumePending)
                        eng.setScreenOn(screenWorkAllowed)
                        AppState.rulesLoaded.value = true
                        AppState.gkdVersion.value = repo.gkdVersion
                        RunLog.i(if (attempt.retry) "HEAL 引擎为空, 已补建" else
                            "STARTUP 引擎构建完成 (${android.os.SystemClock.elapsedRealtime() - t0}ms, 后台线程)")
                    }) eng.dispose()
                } catch (error: Exception) {
                    mainHandler.post { failed(error) }
                }
            }.apply { name = "sheepskip-service-engine" }.start()
        } catch (error: Exception) {
            failed(error)
        }
    }

    /**
     * 降权 / 恢复。
     *
     * 能改的只有 flags 与 eventTypes —— capabilities 由 manifest 决定, 运行期没有
     * setCapabilities 这个 API(Kotlin 会报 unresolved reference, 别再去试)。
     * 保留这层是因为部分银行 App 确实会读 eventTypes 判断「有没有在监听点击」,
     * 而对支付宝它没用(见上方注释)。
     */
    private fun setPaymentQuiet(on: Boolean) {
        if (android.os.Looper.myLooper() != mainHandler.looper) {
            mainHandler.post { setPaymentQuiet(on) }
            return
        }
        if (instance !== this) return
        if (paymentQuiet == on && !paymentResumePending && !maskPending) return
        paymentQuiet = on
        if (on) {
            // 进入支付先立即封住引擎动作，再收窄系统事件掩码。
            paymentResumePending = false
            engine?.setPaymentQuiet(true)
            // 用户手动快照、连续录制和诊断悬浮窗保持；不替用户取消操作。
            contentEventsOn = false
        } else {
            // 恢复失败仍保持支付暂停；下一次真实事件再尝试，不自行循环重试。
            paymentResumePending = true
        }
        if (applyEventMask()) {
            RunLog.i(if (on) "PAY quiet on 支付页面自动规则休眠，手动采集保留"
                else "PAY quiet off 已恢复完整订阅")
        }
    }

    /*
     * 历史订阅排查记录（不是当前配置，也不作为扩大订阅的依据）：
     *
     * 2026-11-15 A/B 实测：只开羊跳跳时微信小程序窗口 24 轮全是 nodes=1 空树；
     * 同时开 GKD 后同一个取根逻辑立刻读到 nodes=47→346、texts=44，命中并跳过。
     * 两边 WINS count 都是 4/5，没有多出窗口，所以不是「漏了某个窗口」，
     * 是系统侧压根没向微信要那棵节点树。应用是否提供无障碍节点树，会受
     * 「当前有没有服务订阅这些事件」影响 —— 订阅全量才会把树建起来。
     *
     * 订阅本身也有投递和唤醒成本；当前原生模式由 NativeEventSubscription 决定掩码。
     * 不需要的事件尽量不订阅；收到后仍需入口过滤，息屏清零、支付降权。
     */
    // 小程序排查期间试过全量订阅，A/B 日志证实与节点树是否可见无关，已回退。
    // 订阅少而准仍然是省电的前提；入口白名单早退照旧保留（不进引擎、不抓树）。
    /**
     * 旧执行链兼容掩码：窗口切换 / 窗口变化 / 内容变化 / 点击 / 触摸。
     * 当前原生模式不使用该输入集合；仅显式录制或日志追加点击，不订阅触摸。
     *
     * 2026-11-15 撤销过一次收窄（只在「规则库里有该包」时才订阅点击 / 触摸），
     * 漏判了**全局组规则** —— gkdGlobal / lttGlobal 适用于所有应用，
     * 导致中国移动跳不了、迅雷误触。全局组机制改掉之前，这四类必须常订：
     * 「用户正在操作」这个信号缺了，引擎的节奏与防误触判断全错。
     *
     * 【2026-11-18 F-118】CONTENT_CHANGED 并入常订（对齐 GKD：事件掩码只有两类
     * WindowState + WindowContent）。原「白名单制」（只有 B站/小程序/inappBrand
     * 应用才订阅内容变化）是分段/局部广告读不到的事件层根因——广告出现时唯一的
     * 信号就是内容变化。成本控制交回引擎：100ms 级合并窗口不变 + currentInterval
     * 去抖（grant 应用 1200ms 档）+ candidates=0 早退 + 200ms 节点缓存。
     */
    private val coreEventTypes: Int =
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOWS_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
            AccessibilityEvent.TYPE_VIEW_CLICKED or
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START

    /**
     * 按需事件：点击 / 触摸。
     *
     * 只有「规则库里真有规则且已启用的应用在前台」，或「正在录制」时才订阅 ——
     * typeTouchInteractionStart 是**每碰一次屏幕一条**、独立进程跨进程投递，
     * 应用在后台时每次投递都可能唤醒进程；而这两类事件在羊跳跳里只服务于
     * 「用户正在操作，别扫」这一个判断。别的应用没有广告要跳，收它们纯属浪费。
     */
    private val inputEventTypes: Int =
        AccessibilityEvent.TYPE_VIEW_CLICKED or
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START

    /** 当前是否需要订阅「点击 / 触摸」事件（由引擎在前台切换时更新）。 */
    @Volatile
    private var inputEventsWanted = false

    val wantInputEvents: Boolean get() = inputEventsWanted

    /** 对齐 GKD 的即时投递；查询合并留在后台原生事件队列，两份服务 XML 保持一致。 */
    private val NOTIFICATION_TIMEOUT_MS = 0L

    fun setContentEvents(on: Boolean) {
        mainHandler.post {
            if (instance !== this@SkipService) return@post
            if (contentEventsOn == on) return@post
            contentEventsOn = on
            // 失败后的引擎清理回调不是新外部事件，不借此自动重试系统写入。
            if (!maskPending) applyEventMask()
        }
    }

    /**
     * 引擎在前台切换时调用：按需增减「点击 / 触摸」事件订阅。
     *
     * 这是「窄订阅」那条路的开关 —— 订阅面收窄直接等于省电，
     * 而且比在入口丢弃事件更早一步（事件根本不会被投进我们进程）。
     */
    fun setWantInputEvents(v: Boolean) {
        mainHandler.post {
            if (instance !== this@SkipService) return@post
            if (inputEventsWanted == v) return@post
            inputEventsWanted = v
            // Only the legacy mask uses this flag; native clicks follow explicit recording/log demand.
            if (!maskPending) applyEventMask()
        }
    }

    /**
     * 息屏期间把**所有**事件订阅清零。
     *
     * 只退内容变化还不够：息屏后锁屏界面、AOD、系统窗口仍在变化，
     * `TYPE_WINDOWS_CHANGED` / `TYPE_WINDOW_STATE_CHANGED` 照样把进程叫醒去抓树，
     * 而这些树里不可能有广告。用户 2026-11-07 的系统统计里「后台活动 271 mAh / 20.6 小时」
     * 主要就是这些无意义唤醒 + 跨进程投递的累计。
     *
     * eventTypes=0 是合法值，服务保持绑定，亮屏时 screenReceiver 立刻恢复。
     */
    @Volatile private var sleeping = true

    /** 仅在亮屏实态且系统事件掩码恢复成功后放行；引擎动作也必须检查此闸门。 */
    @Volatile
    var screenWorkAllowed = false
        private set

    private var maskPending = true
    private val screenCheckQueued = AtomicBoolean(false)
    @Volatile private var screenCheckReason = "requested"
    private val lastScreenCheckAt = AtomicLong(-2_000L)
    private val screenStateCheck = Runnable {
        try {
            if (instance === this@SkipService) reconcileScreenState(screenCheckReason)
        } finally {
            screenCheckQueued.set(false)
        }
    }

    /** 任意线程可请求；入队前限频，不补定时器、不做失败循环重试。 */
    fun requestScreenStateCheck(reason: String) {
        if (instance !== this) return
        screenCheckReason = reason
        if (!screenCheckQueued.compareAndSet(false, true)) return
        val now = android.os.SystemClock.elapsedRealtime()
        val last = lastScreenCheckAt.get()
        if (now - last < 2_000L || !lastScreenCheckAt.compareAndSet(last, now)) {
            screenCheckQueued.set(false)
            return
        }
        if (!mainHandler.post(screenStateCheck)) screenCheckQueued.set(false)
    }

    private fun reconcileScreenState(reason: String, forceMask: Boolean = false) {
        check(android.os.Looper.myLooper() == mainHandler.looper)
        if (instance !== this) return
        val interactive = try {
            (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive
        } catch (e: Exception) {
            screenWorkAllowed = false
            engine?.setScreenOn(false)
            RunLog.w("SCREEN check failed reason=$reason: ${e.message}")
            return
        }
        val targetSleeping = !interactive
        if (sleeping != targetSleeping) eventGeneration++
        if (targetSleeping) financialLaunch = null
        if (!interactive) {
            learning.cancel("息屏")
            stopDirectMark()
            screenWorkAllowed = false
            engine?.setScreenOn(false)
            sleeping = true
            contentEventsOn = false
            applyEventMask(forceMask)
        } else {
            sleeping = false
            if (applyEventMask(forceMask)) {
                screenWorkAllowed = true
                engine?.setScreenOn(true)
            } else {
                screenWorkAllowed = false
                engine?.setScreenOn(false)
            }
        }
    }

    // 录制中点击即切页的按钮可能在系统合并事件的 150ms 内消失；不改变平时的事件频率。
    internal fun refreshLearningDelivery() {
        engine?.refreshManualAdmission()
        if (android.os.Looper.myLooper() != mainHandler.looper) {
            mainHandler.post { refreshLearningDelivery() }
            return
        }
        if (instance === this && !sleeping && screenWorkAllowed) applyEventMask()
    }

    private fun applyEventMask(force: Boolean = false): Boolean {
        check(android.os.Looper.myLooper() == mainHandler.looper)
        if (instance !== this) return false
        try {
            val info = serviceInfo
            if (info == null) {
                // 缺少EVENT日志不能推断此处为空；只有实际读到null才记录这条诊断。
                maskPending = true
                screenWorkAllowed = false
                engine?.setScreenOn(false)
                RunLog.i("EVENT mask pending: serviceInfo=null sleeping=$sleeping paymentQuiet=$paymentQuiet")
                return false
            }
            val diagnostics = LogArchives.callbackDiagnostics
            diagnostics?.record(0, MatchStage.Root, "service_config_observed", entrySource = "service_config",
                serviceConfig = info.diagnosticConfig())
            val fullFlags = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            // Native rules need content changes, not permanent click/touch delivery.
            // Keep the legacy subscription intact while that execution path remains archived.
            val base = if (wantInputEvents) coreEventTypes or inputEventTypes else coreEventTypes
            val want = if (com.sheepskip.app.engine.GkdExecutionHost.READY_FOR_DEVICE)
                com.sheepskip.app.engine.NativeEventSubscription.mask(
                    interactive = !sleeping, paymentQuiet = paymentQuiet,
                    manualRead = manualInputRequested(),
                    clicks = settings.captureEnabled || settings.runLogEnabled ||
                        com.sheepskip.app.data.LogArchives.status.value.active)
            else when {
                sleeping -> 0
                paymentQuiet && manualInputRequested() -> base
                paymentQuiet -> AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOWS_CHANGED
                else -> base
            }
            // 所有场景均不申请按键过滤；敏感页面仅按显式采集需求恢复读取能力。
            val flags = when {
                paymentQuiet && manualInputRequested() -> fullFlags
                paymentQuiet -> 0
                else -> fullFlags
            }
            val timeout = NOTIFICATION_TIMEOUT_MS
            // 比较必须早于赋值；失败可能已改动本地info，maskPending强制下次重新写入。
            if (force || maskPending || info.eventTypes != want || info.flags != flags ||
                info.notificationTimeout != timeout
            ) {
                val wasTypes = info.eventTypes
                info.eventTypes = want
                info.flags = flags
                info.notificationTimeout = timeout
                serviceInfo = info
                diagnostics?.record(0, MatchStage.Root, "service_config_submitted", entrySource = "service_config",
                    serviceConfig = info.diagnosticConfig())
                RunLog.i("EVENT mask applied sleeping=$sleeping paymentQuiet=$paymentQuiet " +
                    "was=$wasTypes want=$want timeoutMs=$timeout")
            }
            maskPending = false
            if (!paymentQuiet && paymentResumePending) {
                paymentResumePending = false
                engine?.setPaymentQuiet(false)
            }
            return true
        } catch (e: Exception) {
            maskPending = true
            screenWorkAllowed = false
            engine?.setScreenOn(false)
            RunLog.e("EVENT mask failed: ${e.message}")
            return false
        }
    }

    /** 屏幕广播用于实态对账；输入法广播只更新包名缓存。 */
    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF,
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT -> reconcileScreenState("broadcast:${intent.action}")
                Intent.ACTION_INPUT_METHOD_CHANGED -> engine?.let { e -> e.post { e.refreshInputMethods(changed = true) } }
            }
        }
    }

    private fun registerScreenReceiver() {
        try {
            val f = android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_INPUT_METHOD_CHANGED)
            }
            /*
             * 这里必须是 RECEIVER_EXPORTED。
             * 用 RECEIVER_NOT_EXPORTED 时, 实测 PJD110 / ColorOS 上 ACTION_SCREEN_OFF
             * 根本收不到 (亮屏那条能收到, 息屏那条被当成「来自其他应用」丢掉了),
             * 息屏停扫这件事就完全失效。屏幕实态与输入法名单均以系统读取为准。
             */
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenReceiver, f, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(screenReceiver, f)
            }        } catch (e: Exception) {
            RunLog.e("SCREEN receiver register failed: ${e.message}")
        }
    }

    private fun unregisterScreenReceiver() {
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
    }

    override fun onUnbind(intent: Intent?): Boolean {
        skipFeedback.close()
        com.sheepskip.app.data.LogControlOverlay.disconnected(this)
        cancelAiSnapshot()
        learning.cancel("服务断连")
        if (directMarkActive) RunLog.event("snapshot.service_interrupt", "reason" to "disconnected")
        stopDirectMark()
        startup.disconnect()
        screenWorkAllowed = false
        engine?.setScreenOn(false)
        engine?.dispose()
        engine = null
        unregisterScreenReceiver()
        sleeping = true
        eventGeneration++
        mainHandler.removeCallbacks(screenStateCheck)
        screenCheckQueued.set(false)
        if (instance === this) {
            instance = null
            AppState.serviceRunning.value = com.sheepskip.app.priv.AutomationRuntime.active
        }
        com.sheepskip.app.priv.ScopedServiceController.onMainServiceDisconnected(applicationContext)
        Thread { A11yRestore.recordUnbind(applicationContext, connectionGeneration) }.start()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        com.sheepskip.app.data.LogControlOverlay.disconnected(this)
        cancelAiSnapshot()
        learning.cancel("服务断连")
        if (directMarkActive) RunLog.event("snapshot.service_interrupt", "reason" to "disconnected")
        stopDirectMark()
        startup.disconnect()
        screenWorkAllowed = false
        engine?.setScreenOn(false)
        sleeping = true
        eventGeneration++
        mainHandler.removeCallbacks(screenStateCheck)
        screenCheckQueued.set(false)
        Thread { A11yRestore.recordDestroy(applicationContext, connectionGeneration) }.start()
        unregisterScreenReceiver()
        skipFeedback.close()
        if (instance == null || instance === this) com.sheepskip.app.data.FluidCloudNotification.cancel(this)
        keepAliveView?.let { view ->
            runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeViewImmediate(view) }
        }
        keepAliveView = null
        if (instance === this) {
            instance = null
            AppState.serviceRunning.value = com.sheepskip.app.priv.AutomationRuntime.active
        }
        engine?.dispose()
        engine = null
        RunLog.i("A11Y main destroyed; no settings writes")
        super.onDestroy()
    }

    /** Framework restart retires local state; the recovery worker owns the settings handoff. */
    internal fun retireForFrameworkRestart() {
        retireConnection()
        if (instance === this) {
            instance = null
            AppState.serviceRunning.value = false
        }
    }

    /** Retire the old matching owner during a standard/privileged component handoff. */
    internal fun suspendForInputReplacement() {
        retireConnection()
        disableSelf()
    }

    /** Actual temporary shutdown; it must not change user enable/silent intent. */
    internal fun suspendForScopedClose() {
        screenWorkAllowed = false
        engine?.setScreenOn(false)
        engine?.dispose()
        engine = null
        disableSelf()
    }

    /** Retire before handing matching ownership to UiAutomation; keep the legacy implementation. */
    internal fun suspendForAutomation(): RuleEngine? {
        screenWorkAllowed = false
        val previous = engine
        previous?.setScreenOn(false)
        previous?.dispose()
        engine = null
        disableSelf()
        return previous
    }

    /** 规则数据变化后重载 */
    fun reloadRules() {
        if (com.sheepskip.app.priv.AutomationRuntime.selected) {
            com.sheepskip.app.priv.AutomationRuntime.reloadRules()
            return
        }
        val e = engine ?: return
        val repo = (application as SkipApp).repo
        /*
         * 本机层先进统一台账（repo），引擎再从台账派生 ——
         * 避免「文件里一份、引擎里另一份」两个来源。
         */
        // 与匹配/截止任务共用串行队列：先替换规则，再使旧待办失效，避免旧对象继续查询。
        e.post {
            if (instance !== this@SkipService || engine !== e) return@post
            repo.reloadLocal()
            // 同 ID 本机规则保留计数/CD；更换规则对象本身不重新发放配额。
            val oldLearned = e.learnedRules.associateBy { it.id }
            val oldUser = e.userRules.associateBy { it.id }
            e.learnedRules = repo.localLearned().onEach { it.inheritRuntimeFrom(oldLearned[it.id]) }
            e.userRules = repo.localUser().onEach { it.inheritRuntimeFrom(oldUser[it.id]) }
            e.onRulesChanged()
            publishCounts(readCounts(settings))
            AppState.ruleDirty.value = true
        }
    }

    private class Counts(val today: Int, val month: Int, val total: Int)

    private fun readCounts(settings: Settings): Counts {
        // 日期滚动
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
        if (settings.statDate() != today) {
            settings.setStatDate(today)
            settings.todayCount = 0
        }
        // 跨月在这里一并滚动（不用等下一次跳过才清零）
        val month = SimpleDateFormat("yyyy-MM", Locale.getDefault()).format(Date())
        if (settings.monthKey() != month) {
            settings.setMonthKey(month)
            settings.monthCount = 0
        }
        return Counts(settings.todayCount, settings.monthCount, settings.totalCount)
    }

    private fun publishCounts(counts: Counts) {
        AppState.todayCount.value = counts.today
        AppState.monthCount.value = counts.month
        AppState.totalCount.value = counts.total
    }

    /** 记录去重：同一条广告在短时间内被两条路各记一次，只留一条（2026-11-17） */
    private var lastRecordPkg = ""
    private var lastRecordCategory = ""
    private var lastRecordAt = 0L

    /**
     * 提示节流：对齐 GKD `AndroidToastUtils.triggerInterval`（2000ms + 100ms 余量）。
     *
     * GKD 的 `showAction` 是**丢弃**而不是延后——2 秒内第二次动作不弹提示，
     * 只看记录。羊跳跳原来每跳一次弹一次，连续跳过时会看到「连弹两下」，
     * 与 GKD 的观感不一致（2026-11-29 用户定板：加 2 秒节流）。
     *
     * 只拦提示，记录、统计、振动、动作一律照旧。
     */
    private var lastToastShownAt = 0L
    private val toastMinIntervalMs = 2_100L

    private val splashRecords = com.sheepskip.app.data.SplashRecordMerger()

    private fun handleRuleHit(record: SkipRecord) {
        if (instance !== this) return
        store.recordRuleHit(record)
    }

    private fun handleSkip(incoming: SkipRecord, showToast: Boolean) {
        if (instance !== this || !incoming.isAdSkip()) return
        val merged = splashRecords.merge(incoming)
        val record = merged.record
        RunLog.i("TOAST-CALL pkg=${record.pkg} showToast=$showToast enabled=${settings.toastEnabled} " +
                "text=${settings.toastText}"
        )
        // 同次原生开屏的多步动作合并一条记录，保留最后动作和所有命中类目。
        // 会话来自执行时的前台边界；不按秒数去重，不影响规则的后继、配额和动作。
        if (!merged.isNew) {
            if (settings.recordEnabled) store.commitRecord(record, merge = true)
            val last = AppState.lastSkip.value
            if (last?.pkg == record.pkg && last.splashSession == record.splashSession)
                AppState.lastSkip.value = record
            RunLog.event("record.merged", "pkg" to record.pkg, "ruleId" to record.ruleId,
                "type" to record.category, "success" to true, "enabled" to settings.recordEnabled)
            return
        }
        val now = System.currentTimeMillis()
        // 先提交本次计数，流体云构建展开卡时包含当前这一次。
        val counts = settings.recordAdSkip(now)
        // 这里只接收后验已确认的动作；不再按启动前的手动输入重复抑制。
        val tip = settings.toastText.trim()
        if (showToast && (settings.toastEnabled || settings.fluidCloudEnabled) && tip.isNotEmpty()) {
            if (lastToastShownAt > 0L && now - lastToastShownAt < toastMinIntervalMs) {
                // 与 GKD 一致：节流期内丢弃提示，不影响记录与统计。
                RunLog.event("feedback.suppressed", "pkg" to record.pkg, "ruleId" to record.ruleId,
                    "reason" to "toast_interval", "elapsedMs" to (now - lastToastShownAt))
            } else {
                lastToastShownAt = now
                if (settings.toastEnabled) showSkipToast(tip, record)
                if (settings.fluidCloudEnabled) {
                    com.sheepskip.app.data.FluidCloudNotification.show(this, tip)
                }
            }
        } else {
            RunLog.event("feedback.suppressed", "pkg" to record.pkg, "ruleId" to record.ruleId,
                "reason" to when {
                    !showToast -> "verified_policy"
                    !settings.toastEnabled && !settings.fluidCloudEnabled -> "disabled"
                    else -> "empty_text"
                })
        }
        // 统计写入不增加规则配置revision，不影响原生链式动作。
        AppState.todayCount.value = counts.today
        AppState.monthCount.value = counts.month
        AppState.totalCount.value = settings.totalCount
        AppState.lastSkip.value = record
        // 默认保存全部，不截断历史明细。
        if (settings.recordEnabled) store.commitRecord(record, merge = false)
        RunLog.event("record.committed", "pkg" to record.pkg, "ruleId" to record.ruleId,
            "type" to record.category, "success" to true, "enabled" to settings.recordEnabled)
        // 仅开屏广告和全局开屏广告可振动；强度、总开关及同次开屏去重保持不变。
        if (incoming.shouldVibrateOnSkip(settings.vibrateEnabled)) {
            try {
                val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as android.os.VibratorManager
                    vm.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    /*
                     * 幅值 45/255 配 14ms: 线性马达上是一下极轻的"哒", 办公室/地铁里自己听得到、
                     * 旁边的人听不到。旧值 DEFAULT_AMPLITUDE 是全幅值, 在 PJD110 上明显偏重。
                     * 不支持幅值控制的机型退回默认幅值 (系统会忽略 amplitude)。
                     */
                    val effect = if (v.hasAmplitudeControl()) {
                        VibrationEffect.createOneShot(14, 45)
                    } else {
                        VibrationEffect.createOneShot(14, VibrationEffect.DEFAULT_AMPLITUDE)
                    }
                    v.vibrate(effect)
                } else {
                    @Suppress("DEPRECATION")
                    v.vibrate(14)
                }
            } catch (_: Exception) {}
        }
    }

    /**
     * 屏幕下方提示语。
     * ColorOS 对后台 Toast 有管控, 这里用无障碍服务专属的悬浮窗
     * (TYPE_ACCESSIBILITY_OVERLAY), 无需额外权限, 位置与样式完全可控。
     */
    private fun showSkipToast(text: String, record: SkipRecord? = null) = skipFeedback.show(text, record)

    private fun removeSkipToastOverlay() = skipFeedback.close()

    private fun handleLearn(candidate: LearnCandidate): Boolean {
        if (!settings.captureEnabled || candidate.batch != settings.captureSince ||
            candidate.pkg != settings.capturePkg || candidate.batch <= 0L ||
            !(learningAllowed() || recordingStepBatch == candidate.batch && directMarkActive &&
                instance === this && !sleeping && screenWorkAllowed && !settings.silentMode &&
                !com.sheepskip.app.priv.AutomationRuntime.isSelected(this)) ||
            settings.isWhitelisted(candidate.pkg) ||
            !learningPageAllowed(candidate.pkg, candidate.activity, packageName)) return false
        return try {
            store.addRecordingDraft(candidate).also { added ->
                RunLog.event("recording.draft", "reason" to if (added) "saved" else "duplicate")
            }
        } catch (e: Exception) {
            RunLog.event("recording.save_failure", "reason" to e.javaClass.simpleName)
            val message = if (AppState.pendingLearns.value.size >= 50) "草稿已满，请先处理已有草稿" else "草稿保存失败，原有草稿已保留"
            mainHandler.post { android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show() }
            false
        }
    }
}
