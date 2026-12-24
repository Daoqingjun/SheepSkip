package com.sheepskip.app

import com.sheepskip.app.priv.BrandSetup
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class KeepAlivePolicyTest {
    @Test fun rootPreparationRequiresKnownIdentityAndBoundedLifecycleEvent() {
        assertFalse(KeepAlivePolicy.allowRootSetup(false, "app_start", false, false))
        assertTrue(KeepAlivePolicy.allowRootSetup(true, "app_start", false, false))
        assertTrue(KeepAlivePolicy.allowRootSetup(true, "activity_resume", false, false))
        assertTrue(KeepAlivePolicy.allowRootSetup(true, "channel_connected", false, true))
        assertFalse(KeepAlivePolicy.allowRootSetup(false, "activity_resume", false, false))
        assertFalse(KeepAlivePolicy.allowRootSetup(true, "window_event", false, false))
        assertFalse(KeepAlivePolicy.allowRootSetup(true, "activity_resume", false, true))
        assertTrue(KeepAlivePolicy.allowRootSetup(true, "activity_resume", true, true))
        val root = File("src/main/java/com/sheepskip/app/priv/Privilege.kt").readText()
        val setup = root.substringAfter("private fun prepareAuthorizedRoot(").substringBefore("fun requestShizukuPermission(")
        assertTrue(setup.contains("RootShell.alreadyAuthorized()") || setup.contains("uid=0"))
        assertTrue(setup.contains("pm grant --user ") && setup.contains("android.permission.WRITE_SECURE_SETTINGS"))
        assertTrue(setup.contains("val user = android.os.Process.myUid() / 100_000"))
        assertTrue(setup.contains("SkipService.canWriteSecure(context)"))
        assertTrue(setup.contains("A11yRestore.ensureExempt(context)"))
        assertFalse(setup.contains("settings put secure "))
        assertFalse(setup.contains("WRITE_SECURE_SETTINGS'"))
        val automation = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        val autoSetup = automation.substringAfter("private fun prepareExplicitRoot(").substringBefore("fun start(contextArg")
        assertTrue(autoSetup.contains("A11yRestore.ensureExempt(context)"))
        assertTrue(autoSetup.indexOf("A11yRestore.ensureExempt") > autoSetup.indexOf("SkipService.canWriteSecure(context)"))
    }

    @Test fun notificationAndTileOpenAppWithoutTogglingService() {
        val dir = File("src/main/java/com/sheepskip/app")
        val card = dir.resolve("KeepAliveService.kt").readText().substringAfter("private fun buildNotification(").substringBefore(".build()")
        assertTrue(card.contains(".setContentIntent(PendingIntent.getActivity("))
        assertTrue(card.contains("MainActivity::class.java"))
        assertTrue(card.contains(".setOngoing(true)"))
        val tile = dir.resolve("SkipTileService.kt").readText()
        assertTrue(tile.contains("MainActivity::class.java"))
        assertTrue(tile.contains("setActivityLaunchForClick(openAction())"))
        assertTrue(tile.contains("PendingIntent.getActivity(this, 0, openIntent(), PendingIntent.FLAG_IMMUTABLE)"))
        assertTrue(tile.contains("startActivityAndCollapse(openAction())"))
        assertTrue(tile.contains("startActivityAndCollapse(openIntent())"))
        assertTrue(tile.contains("打开羊跳跳"))
        assertTrue(tile.contains("t.subtitle = null"))
        assertTrue(tile.contains("R.drawable.ic_sheep_tile)"))
        assertTrue(File("src/main/AndroidManifest.xml").readText().contains("@drawable/ic_sheep_tile\""))
        assertFalse(tile.contains("打开应用\""))
        assertFalse(tile.contains("silentMode ="))
        assertTrue(File("src/main/AndroidManifest.xml").readText().contains("TOGGLEABLE_TILE\" android:value=\"false\""))
        assertFalse(tile.contains("enableByUser"))
        assertFalse(tile.contains("disableByUser"))
    }

    @Test fun fastUnlockIsNotDeduplicatedWithScreenOn() {
        assertTrue(KeepAlivePolicy.allowWake(1100, 1000, "user_present", "screen_on"))
        assertTrue(KeepAlivePolicy.allowWake(1110, 1100, "user_unlocked", "user_present"))
        assertFalse(KeepAlivePolicy.allowWake(1150, 1100, "user_present", "user_present"))
        assertTrue(KeepAlivePolicy.allowWake(2100, 1100, "user_present", "user_present"))
        assertTrue(KeepAlivePolicy.allowWake(100, 1100, "user_present", "user_present"))
    }

    @Test fun oldDisconnectCannotInvalidateReplacement() {
        assertFalse(KeepAlivePolicy.acceptCallback(2, 1))
        assertTrue(KeepAlivePolicy.acceptCallback(2, 2))
        assertFalse(KeepAlivePolicy.acceptCallback(2, 3))
    }
    @Test fun newChannelRetriesImmediatelyButRepeatedEventsAreBounded() {
        assertTrue(KeepAlivePolicy.allowGrantRetry(1001, 1000, false, false))
        assertFalse(KeepAlivePolicy.allowGrantRetry(1001, 1000, true, true))
        assertTrue(KeepAlivePolicy.allowGrantRetry(3000, 1000, true, true))
        assertFalse(KeepAlivePolicy.allowGrantRetry(3000, 1000, true, false))
        assertTrue(KeepAlivePolicy.allowGrantRetry(601000, 1000, true, false))
    }
    @Test fun rebootedElapsedClockDoesNotPermanentlySuppressGrant() {
        assertTrue(KeepAlivePolicy.allowGrantRetry(100, 900000, true, false))
        assertTrue(KeepAlivePolicy.allowGrantRetry(100, 0, true, false))
    }
    @Test fun systemOptimizationEntryUsesColorOsVersionNotAndroidVersion() {
        assertTrue(BrandSetup.shouldShowSystemOptimization(true, "V16.0.0"))
        assertTrue(BrandSetup.shouldShowSystemOptimization(true, "\n\nV17.0.0\n"))
        assertTrue(BrandSetup.shouldShowSystemOptimization(true, "ColorOS 16.0.10"))
        assertFalse(BrandSetup.shouldShowSystemOptimization(true, "V15.0.0"))
        assertFalse(BrandSetup.shouldShowSystemOptimization(true, "unknown\n\n"))
        assertFalse(BrandSetup.shouldShowSystemOptimization(true, "Android 17"))
        assertFalse(BrandSetup.shouldShowSystemOptimization(false, "V17.0.0"))
        assertEquals("settings put secure system_opt_enable 1", BrandSetup.SHOW_SYSTEM_OPTIMIZATION)
    }

    @Test fun authorizedRootSetupRechecksOnlyThisPackageAndKeepsUserIntentGates() {
        val source = File("src/main/java/com/sheepskip/app/priv/Privilege.kt").readText().replace("\r\n", "\n")
        val grant = source.substringAfter("fun autoGrantWriteSecure(").substringBefore("private fun prepareAuthorizedRoot(")
        assertFalse(grant.contains("pm grant"))
        assertFalse(grant.contains("ensureExempt("))
        assertFalse(grant.contains("BrandSetup.SHOW_SYSTEM_OPTIMIZATION"))
        assertFalse(grant.contains("settings put"))
        val mode = grant.indexOf("if (AutomationRuntime.isSelected(app))")
        assertTrue(mode >= 0)
        assertTrue(grant.indexOf("ScopedServiceController.blocks(app)") > mode)
        val automation = grant.substringAfter("if (AutomationRuntime.isSelected(app)) {").substringBefore("\n                }")
        assertTrue(automation.contains("return@Thread"))
        assertFalse(automation.contains("restoreAsync"))
        assertFalse(grant.contains("putBoolean("))
        assertFalse(grant.contains("setprop "))
        assertFalse(grant.contains("while ("))
        val setup = source.substringAfter("private fun prepareAuthorizedRoot(").substringBefore("fun requestShizukuPermission(")
        assertTrue(setup.contains("RootShell.alreadyAuthorized()"))
        assertTrue(setup.contains("pm grant --user ") && setup.contains("android.permission.WRITE_SECURE_SETTINGS"))
        assertTrue(setup.contains("val user = android.os.Process.myUid() / 100_000"))
        assertTrue(setup.contains("SkipService.canWriteSecure(context)"))
        assertTrue(setup.contains("A11yRestore.ensureExempt(context)"))
        assertFalse(setup.contains("settings put secure "))
        val recovery = File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
            .substringAfter("fun checkEvent(").substringBefore("private fun append(")
        val sync = File("src/main/java/com/sheepskip/app/priv/Privilege.kt").readText()
            .substringAfter("fun autoGrantWriteSecure(").substringBefore("private fun prepareAuthorizedRoot(")
        val prepare = recovery.indexOf("Privilege.autoGrantWriteSecure(context, reason)")
        assertTrue(prepare >= 0 && prepare < recovery.indexOf("ScopedServiceController.blocks(context)"))
        assertTrue(prepare < recovery.indexOf("AutomationRuntime.isSelected(context)"))
        val automationSource = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        val explicit = automationSource.substringAfter("private fun prepareExplicitRoot(").substringBefore("fun start(contextArg")
        assertTrue(explicit.contains("val previouslyAuthorized = prefs.getBoolean(\"root_authorized\", false) || RootShell.alreadyAuthorized()"))
        assertTrue(explicit.contains("val detected = Privilege.exec(context, Privilege.Channel.ROOT, \"id\", 8_000L)"))
        assertTrue(explicit.indexOf("if (!SkipService.canWriteSecure(context))") < explicit.indexOf("pm grant --user"))
        assertTrue(explicit.indexOf("A11yRestore.ensureExempt(context)") > explicit.indexOf("SkipService.canWriteSecure(context)"))
    }

    @Test fun adbAndShizukuStartsShareAutomaticGrantInsteadOfDuplicatingCommands() {
        val source = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
        val shizuku = source.substringAfter("fun startShizuku(context: Context,").substringBefore("private val adbMain")
        assertTrue(shizuku.contains("Privilege.autoGrantWriteSecure(context, \"channel_connected\")"))
        val adb = source.substringAfter("fun startAdb(").substringBefore("fun refreshAdbState(")
        assertEquals(2, Regex("Privilege\\.autoGrantWriteSecure\\(").findAll(adb).count())
        assertFalse(adb.contains("pm grant"))
        assertFalse(adb.contains("PrivilegedTouch.prepare("))
        assertFalse(adb.contains("restoreAsync("))
        val page = File("src/main/java/com/sheepskip/app/ui/pages/PrivilegePage.kt").readText()
        assertTrue(page.contains("PrivilegeService.startShizuku(context)"))
    }

    @Test fun automaticRecoverySharesOneBoundedWindowAcrossFailureTypes() {
        val budget = RecoveryBudget()
        assertTrue(budget.acquire(1_000L).allowed)
        assertFalse(budget.acquire(2_999L).allowed)
        assertTrue(budget.acquire(3_000L).allowed)
        assertFalse(budget.acquire(8_999L).allowed)
        assertTrue(budget.acquire(9_000L).allowed)
        assertFalse(budget.acquire(309_000L).allowed)
        assertTrue(budget.acquire(601_000L).allowed)
    }

    @Test fun restartingProcessDoesNotResetRecoveryBudget() {
        val first = RecoveryBudget()
        assertTrue(first.acquire(1_000L).allowed)
        assertTrue(first.acquire(3_000L).allowed)
        assertTrue(first.acquire(9_000L).allowed)
        val (times, until) = first.snapshot()
        val replacement = RecoveryBudget()
        replacement.restore(times, until, 10_000L)
        assertFalse(replacement.acquire(10_000L).allowed)
        assertFalse(replacement.acquire(309_000L).allowed)
        assertTrue(replacement.acquire(601_000L).allowed)
    }

    @Test fun explicitStartAndResetElapsedClockCanRecoverAgain() {
        val budget = RecoveryBudget()
        assertTrue(budget.acquire(100_000L).allowed)
        assertFalse(budget.acquire(100_001L).allowed)
        budget.clear()
        assertTrue(budget.acquire(100_001L).allowed)
        assertTrue(budget.acquire(1_000L).allowed)
        val replacement = RecoveryBudget()
        replacement.restore(listOf(900_000L), 902_000L, 1_000L)
        assertTrue(replacement.acquire(1_000L).allowed)
    }

    @Test fun fgsPromotionHandlesFailuresWithoutChangingUserIntentOrResettingChannels() {
        val source = File("src/main/java/com/sheepskip/app/KeepAliveService.kt").readText()
        val start = source.substringAfter("override fun onStartCommand(").substringBefore("override fun onDestroy(")
        assertTrue(start.contains("ServiceCompat.startForeground("))
        assertTrue(start.contains("if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0"))
        assertTrue(start.contains("failForeground(this, attempt, error, \"promote\")"))
        assertTrue(start.contains("return START_NOT_STICKY"))
        assertTrue(start.contains("return START_STICKY"))
        assertTrue(source.contains("NotificationCompat.PRIORITY_LOW"))
        assertTrue(source.contains("NotificationManager.IMPORTANCE_LOW"))
        assertTrue(source.contains("setSound(null, null)"))
        assertFalse(source.contains("deleteNotificationChannel"))
        assertTrue(source.contains("ForegroundStartException.caused(error)"))
        assertTrue(source.contains("val request = starts.request(retryFailed)"))
        assertFalse(source.contains("it === startFailure"))
        assertFalse(start.contains("recordExplicitDisable"))
    }

    @Test fun stoppedOrChangedIntentInvalidatesRecoveryAndOnlyConfirmedRestartCanRewriteAuthorization() {
        val source = File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
        assertTrue(source.contains("worker.removeCallbacksAndMessages(recoveryToken)"))
        assertTrue(source.contains("epoch == recoveryEpoch.get()"))
        assertTrue(source.contains("recovery_budget_boot"))
        val recovery = source.substringAfter("private fun recover(").substringBefore("fun installBootScript(")
        assertTrue(recovery.contains("epoch != recoveryEpoch.get() || stopping || isExplicitOff(context)"))
        assertTrue(recovery.contains("isMainAuthorized(context)"))
        assertTrue(recovery.contains("if (!decision.shouldAttempt)"))
        assertTrue(recovery.contains("acquireAutomaticRecovery(context, reason)"))
        assertTrue(recovery.indexOf("if (!decision.shouldAttempt)") < recovery.indexOf("Settings.Secure.put"))
        val sync = File("src/main/java/com/sheepskip/app/priv/Privilege.kt").readText()
            .substringAfter("fun autoGrantWriteSecure(").substringBefore("private fun prepareAuthorizedRoot(")
        assertFalse(recovery.contains("ensureExempt("))
        assertTrue(sync.contains("prepareAuthorizedRoot(app, reason)"))
        assertFalse(sync.contains("RootShell.probe(allowPrompt = true)"))
        assertTrue(sync.contains("val rootKnown = RootShell.alreadyAuthorized()"))
        assertFalse(source.contains("restoreStripped("))
        assertFalse(sync.contains("ensureExempt("))
        assertFalse(sync.contains("deviceidle whitelist"))
        assertFalse(sync.contains("ensureAutomatic("))
        val automation = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        assertTrue(automation.contains("acquireAutomaticRecovery(context, \"automation_connect\")"))
        val scoped = File("src/main/java/com/sheepskip/app/priv/ScopedServiceController.kt").readText()
        assertTrue(scoped.contains("A11yRestore.invalidateRecovery()"))
        val guard = File("src/main/java/com/sheepskip/app/priv/PrivilegedGuardMain.kt").readText()
        assertFalse(guard.contains("Settings.Secure.putString"))
        assertFalse(guard.contains("Settings.Secure.putInt"))
        val script = File("src/main/assets/sheepskip_guard.sh").readText()
        assertFalse(script.contains("settings put secure"))
        assertTrue(automation.contains("KeepAliveService.causedStartFailure(error)"))
    }

    @Test fun privilegeTabsAndWirelessPageFollowSimplifiedFlow() {
        val source = File("src/main/java/com/sheepskip/app/ui/pages/PrivilegePage.kt").readText()
        assertTrue(source.contains("tabs = listOf(\"无线ADB\", \"Root\", \"Shizuku\", \"手动\")"))
        assertTrue(source.contains("0 -> AdbTab()"))
        assertTrue(source.contains("1 -> RootTab("))
        assertTrue(source.contains("3 -> ManualTab()"))
        assertTrue(source.contains("if (tab != 3)"))
        val adb = source.substringAfter("private fun AdbTab(").substringBefore("private fun ManualTab(")
        assertFalse(adb.contains("启用 ADB 通道"))
        assertFalse(adb.contains("指定连接端口"))
        assertFalse(adb.contains("发现的无线调试服务"))
        assertFalse(adb.contains("KeyValueRow(\"执行命令\""))
        assertTrue(adb.contains("GreenPill(\"使用说明\""))
        assertTrue(adb.contains("PrimaryButton(\"1、配对\""))
        assertTrue(adb.contains("\"2、启动\""))
        assertTrue(adb.contains("Text(\"前往开发者选项\""))
        assertFalse(adb.contains("查看配对教程"))
        val start = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
            .substringAfter("fun startAdb(").substringBefore("fun refreshAdbState(")
        assertFalse(start.contains("adbChannelEnabled"))
    }

    @Test fun privilegeCardShowsIntroAndCircularFilledStartStopControls() {
        val source = File("src/main/java/com/sheepskip/app/ui/pages/PrivilegePage.kt").readText()
        val intro = "若已经完全允许后台运行、允许自启动，系统还是会杀进程、重启掉无障碍，或要使用自动化模式，均可开启特权服务，一键执行内置的ADB指令，增强应用保活能力。"
        assertTrue(source.contains("SubpageIntro(\"$intro\")"))
        assertTrue(source.indexOf(intro) < source.indexOf("// ---- 状态卡 ----"))
        val card = source.substringAfter("// ---- 状态卡 ----").substringBefore("SegmentedTabs(")
        assertTrue(card.contains("shape = CircleShape"))
        assertTrue(card.contains("Modifier.size(52.dp)"))
        assertTrue(card.contains("if (PrivilegeService.running) Icons.Filled.Stop else Icons.Filled.PlayArrow"))
        assertTrue(card.contains("if (PrivilegeService.running) showStopAsk = true"))
        assertTrue(card.contains("else startSelectedChannel()"))
        assertTrue(card.contains("PrivilegeService.running || tab != 3"))
        assertTrue(card.contains("color = if (controlEnabled) c.actionPillBg else c.neutralPillBg"))
        val start = source.substringAfter("fun startSelectedChannel()").substringBefore("fun runCommand(")
        assertTrue(start.contains("val missing = adbPermissions(context, pairing = false)"))
        assertTrue(start.contains("if (missing.isEmpty()) PrivilegeService.startAdb(context)"))
        assertTrue(start.contains("1 -> startRoot()"))
        assertTrue(start.contains("2 -> startShizuku()"))
        assertFalse(start.contains("3 ->"))
        val adb = source.substringAfter("private fun AdbTab(").substringBefore("private fun ManualTab(")
        val status = adb.substringBefore("PrimaryButton(\"1、配对\"").substringAfterLast("Text(\"无线调试\"")
        assertTrue(status.contains("color = c.actionPillBg"))
        assertTrue(status.contains("color = c.accentText"))
        assertTrue(status.contains("if (adbPaired) \"已配对\" else \"未配对\""))
    }

    @Test fun colorOsExemptionCanRunWithoutPlaceholdersAndKeepsItsPosition() {
        val command = BrandSetup.EXEMPT_PACKAGE
        assertFalse(command.contains("<原值>"))
        assertTrue(command.contains("current=\$(settings --user 0 get secure"))
        assertTrue(command.contains("\${current:+\$current:}com.sheepskip.app"))
        assertEquals(2, Regex("settings --user 0 get secure").findAll(command).count())
        assertEquals(1, Regex("settings --user 0 put secure").findAll(command).count())
        // libadb 3.1.1 opens shell with ByteBuffer.allocate(command.length() + 1) but writes UTF-8.
        // Keep the raw shell command ASCII-only; localized labels belong in BrandSetup titles/notes.
        assertTrue(BrandSetup.EXEMPT_PACKAGE.all { it.code in 0x20..0x7e })
        val setup = File("src/main/java/com/sheepskip/app/priv/BrandSetup.kt").readText()
        val color = setup.substringAfter("private fun colorOsCommands()").substringBefore("private fun genericCommands()")
        assertTrue(color.indexOf("title = \"WSS 授权\"") < color.indexOf("command = EXEMPT_PACKAGE"))
        assertFalse(setup.substringAfter("private fun genericCommands()").contains("EXEMPT_PACKAGE"))
        assertEquals("adb shell '$command'", BrandSetup.SetupCommand("test", command).displayCommand)
    }

    @Test fun rootStartChecksActualBootScriptsAndExistingScriptsNeverRunAgain() {
        val service = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
        val root = service.substringAfter("fun startRoot(").substringBefore("fun startShizuku(")
        assertTrue(root.indexOf("if (ok)") < root.indexOf("A11yRestore.installBootScript("))
        val install = File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
            .substringAfter("fun installBootScript(").substringBefore("fun ensureExempt(")
        assertTrue(install.contains("MessageDigest.getInstance(\"SHA-256\")"))
        assertTrue(install.contains("if (RootShell.exec(matches))"))
        assertFalse(install.contains("getLong(\"boot_script_version\""))
        val skip = install.substringAfter("if (RootShell.exec(matches))").substringBefore("val writes")
        assertTrue(skip.contains("return true"))
        assertTrue(install.indexOf("mkdir -p \$backup") < install.indexOf("sh \$dir/sheepskip_guard.sh once"))
        assertTrue(install.indexOf("if (!shouldRun(context)) return true") < install.indexOf("sh \$dir/sheepskip_guard.sh once"))
        val automatic = File("src/main/java/com/sheepskip/app/priv/Privilege.kt").readText()
        assertFalse(automatic.contains("A11yRestore.installBootScript("))
    }

    @Test fun automaticShortcutPreservesOtherAssistiveTools() {
        assertEquals(listOf("talkback/.Service", "sheep/.Service"),
            KeepAlivePolicy.mergeShortcut(listOf("talkback/.Service", "null", ""), "sheep/.Service"))
        assertEquals(listOf("sheep/.Service"),
            KeepAlivePolicy.mergeShortcut(listOf("sheep/.Service", "sheep/.Service"), "sheep/.Service"))
    }
}
