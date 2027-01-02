package com.sheepskip.app

import com.sheepskip.app.priv.BrandSetup
import com.sheepskip.app.priv.Privilege.Channel
import com.sheepskip.app.priv.homePrivilegeChannel
import com.sheepskip.app.priv.homeInputReady
import com.sheepskip.app.priv.guardFailure
import com.sheepskip.app.priv.guardLaunchDetail
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class KeepAlivePolicyTest {
    @Test fun successfulAutomationReconnectsDoNotTripConsecutiveFailureLimit() {
        val budget = RecoveryBudget()
        for (now in listOf(0L, 76000L, 90000L, 114000L, 160000L)) {
            assertTrue(budget.acquire(now).allowed)
            budget.clear()
        }
        for (now in listOf(170000L, 172000L, 178000L)) assertTrue(budget.acquire(now).allowed)
        assertFalse(budget.acquire(190000L).allowed)
        val success = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
            .substringAfter("candidate.begin()").substringBefore("status.value = Status(connected = true")
        assertTrue(success.contains("A11yRestore.resetRecoveryBudget(context)"))
    }

    @Test fun homeResumeUsesLastSuccessfulRouteAfterProcessLoss() {
        for (channel in listOf(Channel.ADB, Channel.ROOT, Channel.SHIZUKU)) {
            assertEquals(channel, homePrivilegeChannel(false, null, channel.name, true, true))
            assertEquals(Channel.NONE, homePrivilegeChannel(true, null, channel.name, true, true))
        }
        // A uid0 Shizuku server can initially be reported as Root by the Binder observer.
        assertEquals(Channel.SHIZUKU, homePrivilegeChannel(false, "Root", "SHIZUKU", false, true))
        assertEquals(Channel.SHIZUKU, homePrivilegeChannel(false, "Shizuku", null, false, true))
        assertEquals(Channel.ADB, homePrivilegeChannel(false, "ADB", null, false, true))
    }

    @Test fun homeResumeMigrates218WithoutTreatingPairingOrWssAsANewGrant() {
        assertEquals(Channel.ROOT, homePrivilegeChannel(false, null, null, false, true))
        assertEquals(Channel.ADB, homePrivilegeChannel(false, null, null, true, true))
        assertEquals(Channel.NONE, homePrivilegeChannel(false, null, null, false, false))
        assertEquals(Channel.NONE, homePrivilegeChannel(false, null, "NONE", false, true))
        assertEquals(Channel.NONE, homePrivilegeChannel(false, null, "unknown", true, true))
        assertEquals(Channel.NONE, homePrivilegeChannel(true, "ADB", "ADB", true, true))
    }

    @Test fun homeResumeNeedsInputOnTheSameLiveOwnerAndCurrentIntent() {
        val owner = Any()
        assertTrue(homeInputReady(true, owner, owner, true, true))
        assertFalse(homeInputReady(false, owner, owner, true, true))
        assertFalse(homeInputReady(true, owner, Any(), true, true))
        assertFalse(homeInputReady(true, owner, null, true, true))
        assertFalse(homeInputReady(true, owner, owner, false, true))
        assertFalse(homeInputReady(true, owner, owner, true, false))
    }

    @Test fun homeSwitchRechecksBothModesWithoutChangingBackgroundStartPolicy() {
        val base = File("src/main/java/com/sheepskip/app")
        val home = base.resolve("ui/pages/HomePage.kt").readText()
        assertTrue(home.contains("A11yRestore.enableFromHome(context)"))
        assertTrue(home.contains("AutomationRuntime.startFromHome(context)"))
        val normal = base.resolve("A11yRestore.kt").readText().substringAfter("fun enableFromHome(").substringBefore("fun disableByUserAsync(")
        assertTrue(normal.indexOf("PrivilegeService.resumeFromHome(") in 0 until normal.indexOf("enableByUserAsync(app)"))
        val auto = base.resolve("priv/AutomationRuntime.kt").readText().substringAfter("fun startFromHome(")
        assertTrue(auto.contains("PrivilegeService.resumeFromHome("))
        assertTrue(auto.contains("home.owner === server.lifecycleBinder"))
        assertTrue(auto.indexOf("check(home == null)") in 0 until auto.indexOf("val channel = selectAutomationChannel"))
        val resume = base.resolve("priv/PrivilegeService.kt").readText().substringAfter("fun resumeFromHome(").substringBefore("internal fun recoverAdb(")
        assertTrue(resume.contains("startRootWithTicket(app, ticket"))
        assertTrue(resume.contains("startShizukuWithTicket(app, ticket"))
        assertTrue(resume.contains("localShizukuServer() != null"))
        assertTrue(resume.contains("AdbKey.hasStoredIdentity(app)"))
        assertTrue(resume.contains("recovery = { isCurrent(ticket) }"))
        assertTrue(resume.contains("PrivilegedTouch.recheckFromHome("))
        assertFalse(resume.contains("beginStart("))
        assertFalse(resume.contains("requestShizukuPermission"))
    }

    @Test fun bindingAfterRootSetupDoesNotWaitForGrantCooldown() {
        val setup = 152561347L
        assertFalse(KeepAlivePolicy.allowGrantRetry(setup + 2514, setup, true, false))
        assertFalse(KeepAlivePolicy.allowGrantRetry(setup + 2517, setup, true, false))
        val bind = File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
            .substringAfter("fun recordBind(").substringBefore("fun recordUnbind(")
        assertTrue("A real service binding must sync the privileged guard independently",
            bind.contains("PrivilegedKeepAlive.onBound(context, generation)"))
        assertFalse(bind.contains("autoGrantWriteSecure"))
    }

    @Test fun localSocketConnectsBeforeSettingTheReadTimeout() {
        val client = File("src/main/java/com/sheepskip/app/priv/PrivilegedKeepAlive.kt").readText()
        val connect = client.indexOf("client.connect(")
        val timeout = client.indexOf("client.soTimeout = 2_000")
        assertTrue(connect >= 0 && connect < timeout && timeout < client.indexOf("reader.readLine()"))
        val bound = client.substringAfter("fun onBound(").substringBefore("fun sync(")
        assertTrue(bound.contains("Privilege.liveRootServer()"))
        assertFalse(bound.contains("Privilege.detect") || bound.contains("autoGrantWriteSecure"))
        assertTrue(client.contains("binding == SkipService.instance?.connectionGeneration"))
        assertTrue(client.contains("ScopedServiceController.blocks(app)") && client.contains(".silentMode"))
    }

    @Test fun guardStatusKeepsOnlyStructuredDiagnostics() {
        val failure = guardFailure("listen", java.io.IOException("bind /private/path EADDRINUSE"))
        assertEquals("listen:IOException:EADDRINUSE", failure)
        assertEquals(failure, guardLaunchDetail("irrelevant warning\nGUARD $failure\n", null))
        assertEquals("ready", guardLaunchDetail("GUARD ready", null))
        assertEquals("observer:NullPointerException", guardFailure("observer",
            java.lang.reflect.InvocationTargetException(NullPointerException("private"))))
        assertEquals("command_error", guardLaunchDetail("GUARD listen:IOException /private/path", "secret"))
        assertEquals("no_reply", guardLaunchDetail("", null))
    }

    @Test fun rootPreparationRequiresKnownIdentityAndBoundedLifecycleEvent() {
        assertFalse(KeepAlivePolicy.allowRootSetup(false, "app_start", false, false))
        assertTrue(KeepAlivePolicy.allowRootSetup(true, "app_start", false, false))
        assertTrue(KeepAlivePolicy.allowRootSetup(true, "activity_resume", false, false))
        assertTrue(KeepAlivePolicy.allowRootSetup(true, "channel_connected", false, true))
        assertFalse(KeepAlivePolicy.allowRootSetup(false, "activity_resume", false, false))
        assertFalse(KeepAlivePolicy.allowRootSetup(true, "window_event", false, false))
        assertTrue(KeepAlivePolicy.allowRootSetup(true, "activity_resume", false, true))
        assertTrue(KeepAlivePolicy.allowRootSetup(true, "root_server_connected", false, true))
        assertFalse(KeepAlivePolicy.allowRootSetup(false, "root_server_connected", true, true))
        assertTrue(KeepAlivePolicy.allowRootSetup(true, "activity_resume", true, true))
        val root = File("src/main/java/com/sheepskip/app/priv/Privilege.kt").readText()
        val setup = root.substringAfter("private fun prepareAuthorizedRoot(").substringBefore("fun requestShizukuPermission(")
        assertTrue(setup.contains("execRootServer("))
        assertFalse(setup.contains("RootShell.alreadyAuthorized()"))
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

    @Test fun dismissedOrMissingNotificationIsRestoredOnlyForLiveWantedService() {
        fun restore(current: Boolean = true, wanted: Boolean = true, stopped: Boolean = false,
                    allowed: Boolean = true, dismissed: Boolean = true, present: Boolean = false) =
            shouldRestoreNotification(current, wanted, stopped, allowed, dismissed, present)
        assertTrue(restore())
        assertTrue(restore(present = true)) // stale list immediately after a swipe
        assertTrue(restore(dismissed = false)) // resume without a delete callback
        assertFalse(restore(dismissed = false, present = true))
        for (dismissed in listOf(true, false)) {
            assertFalse(restore(current = false, dismissed = dismissed))
            assertFalse(restore(wanted = false, dismissed = dismissed))
            assertFalse(restore(stopped = true, dismissed = dismissed))
            assertFalse(restore(allowed = false, dismissed = dismissed))
        }
    }

    @Test fun notificationRepairUsesPrivateCallbackAndRechecksOnResumeAndBind() {
        val dir = File("src/main/java/com/sheepskip/app")
        val service = dir.resolve("KeepAliveService.kt").readText()
        assertTrue(service.contains(".setDeleteIntent(PendingIntent.getBroadcast("))
        assertTrue(service.contains("ContextCompat.RECEIVER_NOT_EXPORTED"))
        assertTrue(service.contains("Intent(dismissalAction).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE"))
        assertTrue(service.contains("main.removeCallbacks(repostDismissed)"))
        assertTrue(service.contains("unregisterReceiver(dismissalReceiver)"))
        assertTrue(service.contains("instance?.checkNotification(dismissed = false)"))
        assertTrue(dir.resolve("A11yRestore.kt").readText().contains("KeepAliveService.onAccessibilityBound(context)"))
        val repair = service.substringAfter("private fun checkNotification(").substringBefore("private val dateReceiver")
        assertTrue(repair.contains("nm.activeNotifications.any"))
        assertTrue(repair.contains("lastStatsText = \"\""))
        assertFalse(repair.contains("requestStart("))
        assertFalse(repair.contains("postDelayed"))
    }

    @Test fun notificationOpensAppAndTileTogglesOnlyOrdinaryAccessibility() {
        assertEquals(TileAction.OPEN_SETTINGS, tileAction(false, false, false))
        assertEquals(TileAction.ENABLE, tileAction(false, false, true))
        for (writable in listOf(false, true)) {
            assertEquals(TileAction.DISABLE, tileAction(false, true, writable))
            for (on in listOf(true, false)) assertEquals(TileAction.OPEN_APP, tileAction(true, on, writable))
        }
        val dir = File("src/main/java/com/sheepskip/app")
        val card = dir.resolve("KeepAliveService.kt").readText().substringAfter("private fun buildNotification(").substringBefore(".build()")
        assertTrue(card.contains(".setContentIntent(PendingIntent.getActivity("))
        assertTrue(card.contains("MainActivity::class.java"))
        assertTrue(card.contains(".setOngoing(true)"))
        val tile = dir.resolve("SkipTileService.kt").readText()
        assertTrue(tile.contains("MainActivity::class.java"))
        assertTrue(tile.contains("Settings.ACTION_ACCESSIBILITY_SETTINGS"))
        assertTrue(tile.contains("unlockAndRun"))
        assertTrue(tile.contains("startActivityAndCollapse(pending)"))
        assertTrue(tile.contains("startActivityAndCollapse(intent)"))
        assertTrue(tile.contains("t.label = \"羊跳跳\""))
        assertTrue(tile.contains("t.subtitle = null"))
        assertTrue(tile.contains("R.drawable.ic_sheep_tile)"))
        assertTrue(File("src/main/AndroidManifest.xml").readText().contains("@drawable/ic_sheep_tile\""))
        assertFalse(tile.contains("打开应用\""))
        assertFalse(tile.contains("silentMode ="))
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android.service.quicksettings.action.QS_TILE_PREFERENCES"))
        assertTrue(manifest.substringAfter(".SkipTileService").substringBefore("</service>")
            .contains("TOGGLEABLE_TILE\" android:value=\"true\""))
        assertTrue(tile.contains("A11yRestore.enableFromHome"))
        assertTrue(tile.contains("A11yRestore.disableByUserAsync"))
    }

    @Test fun notificationUsesAnUnpaddedMonochromeSheepWithoutReplacingOtherArtwork() {
        val root = File("src/main/java/com/sheepskip/app")
        val res = File("src/main/res")
        val icon = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(res, "drawable/ic_sheep_notification.xml")).documentElement
        assertEquals("24dp", icon.getAttribute("android:width"))
        assertEquals("24dp", icon.getAttribute("android:height"))
        assertEquals("24", icon.getAttribute("android:viewportWidth"))
        assertEquals("24", icon.getAttribute("android:viewportHeight"))
        assertEquals(0, icon.getElementsByTagName("group").length)
        val paths = icon.getElementsByTagName("path")
        assertEquals(1, paths.length)
        val path = paths.item(0) as org.w3c.dom.Element
        assertEquals("#FFFFFFFF", path.getAttribute("android:fillColor"))
        assertEquals("evenOdd", path.getAttribute("android:fillType"))
        val outline = path.getAttribute("android:pathData")
        val points = Regex("-?\\d+(?:\\.\\d+)?").findAll(outline).map { it.value.toFloat() }.toList()
        assertTrue(points.size % 2 == 0)
        val xs = points.filterIndexed { index, _ -> index % 2 == 0 }
        val ys = points.filterIndexed { index, _ -> index % 2 == 1 }
        assertEquals(2f, xs.minOrNull()!!, 0f)
        assertEquals(22f, xs.maxOrNull()!!, 0f)
        assertEquals(2f, ys.minOrNull()!!, 0f)
        assertEquals(22f, ys.maxOrNull()!!, 0f)
        assertTrue(root.resolve("KeepAliveService.kt").readText().contains(".setSmallIcon(R.drawable.ic_sheep_notification)"))
        val fluid = root.resolve("data/FluidCloudNotification.kt").readText()
        assertEquals(2, Regex("setSmallIcon\\(R.drawable.ic_sheep_notification\\)").findAll(fluid).count())
        assertFalse(fluid.contains(".setSmallIcon(R.drawable.ic_sheep)"))
        // Full-color card / island artwork and app / tile branding retain their existing resources.
        assertEquals(3, Regex("Icon.createWithResource\\(context, R.drawable.ic_sheep\\)").findAll(fluid).count())
        assertTrue(root.resolve("ui/Components.kt").readText().contains("R.drawable.ic_sheep)"))
        assertTrue(root.resolve("SkipTileService.kt").readText().contains("R.drawable.ic_sheep_tile)"))
        assertTrue(File(res, "mipmap-anydpi-v26/ic_launcher.xml").readText().contains("@drawable/yangtiaotiao_icon_foreground"))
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
        assertFalse(setup.contains("RootShell.alreadyAuthorized()"))
        assertTrue(setup.contains("execRootServer("))
        assertTrue(setup.contains("ACCESS_RESTRICTED_SETTINGS allow"))
        assertTrue(setup.contains("restrictedAllowed()"))
        assertTrue(setup.contains("server.lifecycleBinder, current"))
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

    @Test fun authorizedSetupGrantsOnceAndChecksColorOsSettingsIndependently() {
        var wss = false
        val calls = mutableListOf<String>()
        fun prepare(colorOs: Boolean) = BrandSetup.preparePermissions({ true }, { wss },
            { calls += "grant"; wss = true }, colorOs, { calls += "entry"; false }, { calls += "exempt"; true })
        assertEquals("wss=true,entry=false,exempt=true", prepare(true))
        assertEquals(listOf("grant", "entry", "exempt"), calls)
        calls.clear()
        prepare(true)
        assertEquals(listOf("entry", "exempt"), calls)
        calls.clear()
        wss = false
        assertEquals("wss=true", prepare(false))
        assertEquals(listOf("grant"), calls)
    }

    @Test fun failedReadbackAndChangedOwnerCannotApplyColorOsSettings() {
        fun unexpected(): Nothing = error("unexpected setup")
        assertEquals("wss=false", BrandSetup.preparePermissions({ true }, { false }, {}, true,
            { unexpected() }, { unexpected() }))
        var live = false
        assertEquals("cancelled", BrandSetup.preparePermissions({ live }, { false }, { unexpected() }, true,
            { unexpected() }, { unexpected() }))
        live = true
        assertEquals("cancelled", BrandSetup.preparePermissions({ live }, { false }, { live = false }, true,
            { unexpected() }, { unexpected() }))
        live = true
        assertEquals("cancelled", BrandSetup.preparePermissions({ live }, { true }, { unexpected() }, true,
            { live = false; true }, { unexpected() }))
    }

    @Test fun grantCallbacksTakePriorityOverResumeAndUnrelatedEvents() {
        assertTrue(BrandSetup.setupPriority("shizuku_permission_granted") > BrandSetup.setupPriority("activity_resume"))
        assertTrue(BrandSetup.setupPriority("channel_connected") > BrandSetup.setupPriority("app_start"))
        assertEquals(0, BrandSetup.setupPriority("window_event"))
        assertEquals(0, BrandSetup.setupPriority("wifi_available"))
    }

    @Test fun adbAndShizukuStartsShareAutomaticGrantInsteadOfDuplicatingCommands() {
        val source = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
        val shizuku = source.substringAfter("fun startShizuku(context: Context,").substringBefore("private val adbMain")
        assertTrue(shizuku.contains("Privilege.autoGrantWriteSecure(context, \"channel_connected\", ticket)"))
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
        assertTrue(sync.contains("prepareAuthorizedRoot(app, reason, root, ticket, ::current)"))
        assertFalse(sync.contains("RootShell.probe(allowPrompt = true)"))
        assertTrue(sync.contains("val root = liveRootServer(connect = true)"))
        assertFalse(sync.contains("RootShell.alreadyAuthorized()"))
        assertTrue(sync.contains("PrivilegeService.isCurrent(ticket)"))
        assertTrue(sync.contains("PrivilegedTouch.prepare(app, channel, ticket)"))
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
        assertTrue(source.contains("0 -> AdbTab(manualPairing)"))
        assertTrue(source.contains("1 -> RootTab("))
        assertTrue(source.contains("3 -> ManualTab()"))
        assertTrue(source.contains("if (tab != 3)"))
        val adb = source.substringAfter("private fun AdbTab(").substringBefore("private fun ManualTab(")
        assertFalse(adb.contains("启用 ADB 通道"))
        assertFalse(adb.contains("指定连接端口"))
        assertFalse(adb.contains("发现的无线调试服务"))
        assertFalse(adb.contains("KeyValueRow(\"执行命令\""))
        assertTrue(adb.contains("GreenPill(\"使用说明\""))
        assertTrue(adb.contains("else -> \"1、配对\""))
        assertTrue(adb.contains("\"2、启动\""))
        assertTrue(adb.contains("Text(\"前往开发者选项\""))
        assertFalse(adb.contains("查看配对教程"))
        val start = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
            .substringAfter("fun startAdb(").substringBefore("fun refreshAdbState(")
        assertFalse(start.contains("adbChannelEnabled"))
    }

    @Test fun shizukuIdentityUsesTheSdkHandshakeRatherThanRawUidTransaction() {
        val source = File("src/main/java/com/sheepskip/app/priv/Privilege.kt").readText()
            .substringAfter("fun shizukuUid(): Int").substringBefore("private fun rootReady(")
        assertTrue("Use the public SDK getter and its attachApplication identity", source.contains("Shizuku.getUid()"))
        assertFalse("Fork raw UID transactions may be mis-dispatched", source.contains("IShizukuService.Stub.asInterface"))
        assertTrue(source.contains("Shizuku.getBinder() === binder"))
        assertTrue(source.contains("binder.isBinderAlive"))
        assertFalse(source.contains("exec("))
        assertFalse(source.contains("2000"))
    }

    @Test fun unknownShizukuIdentityFailsBeforeCommandProbeWithoutSilentRejection() {
        val source = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
            .substringAfter("private fun startShizukuWithTicket(").substringBefore("internal fun localShizukuServer(")
        val invalid = source.indexOf("if (uid < 0)")
        val probe = source.indexOf("val r = Privilege.exec(")
        assertTrue("Unknown identity must not become an accepted shell identity", invalid in 0 until probe)
        val block = source.substring(invalid, source.indexOf("val who =", invalid))
        assertTrue(block.contains("log("))
        assertTrue(block.contains("onDone(false)"))
        assertTrue(block.contains("return"))
    }

    @Test fun shizukuCompatibilityPreservesPermissionBinderAndCommandIdentityChecks() {
        val source = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
            .substringAfter("private fun startShizukuWithTicket(").substringBefore("internal fun localShizukuServer(")
        assertTrue(source.contains("Privilege.shizukuReady()"))
        assertTrue(source.contains("rikka.shizuku.Shizuku.getBinder() === external"))
        assertTrue(source.contains("Privilege.shizukuUid() == uid"))
        assertTrue(source.contains("containsMatchIn(r.output)"))
        assertTrue(source.contains("!r.ok || external == null || !authorized()"))
        val rejection = source.substringAfter("containsMatchIn(r.output)) {").substringBefore("val local =")
        assertTrue("Rejected startup must state its reason", rejection.contains("log("))
        assertTrue(rejection.contains("onDone(false)"))
        assertTrue(source.indexOf("containsMatchIn(r.output)") < source.indexOf("running = true"))
    }

    @Test fun shizukuHandoffRequiresTheSameLiveOwnerAndIdentityAfterExternalDeath() {
        for (uid in listOf(0, 2000)) {
            val owner = String(charArrayOf('a'))
            val session = com.sheepskip.app.priv.ShizukuHandoff(42L, uid, "external", owner)
            assertTrue(session.accepts(true, false, owner, uid, true))
            assertFalse(session.accepts(true, true, owner, uid, true))
            assertFalse(session.accepts(false, false, owner, uid, true))
            assertFalse(session.accepts(true, false, String(charArrayOf('a')), uid, true))
            assertFalse(session.accepts(true, false, owner, 2000 - uid, true))
            assertFalse(session.accepts(true, false, owner, uid, false))
            assertFalse(session.accepts(true, false, null, null, false))
        }
        val owner = Any()
        assertFalse(com.sheepskip.app.priv.ShizukuHandoff(1L, 10001, Any(), owner)
            .accepts(true, false, owner, 10001, true))
    }

    @Test fun onlyRunningAdbAndShizukuCanBeStoppedFromThePrivilegeCard() {
        for (source in listOf("ADB", "Root", "Shizuku", null, "unknown")) {
            for (running in listOf(false, true)) for (starting in listOf(false, true)) {
                val expected = if (running && !starting && source in listOf("ADB", "Shizuku")) source else null
                assertEquals("$source running=$running starting=$starting", expected,
                    com.sheepskip.app.priv.stoppablePrivilegeSource(running, source, starting))
            }
        }
        val service = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
        val stop = service.substringAfter("fun stop(expectedSource: String)")
        assertTrue(stop.substringBefore("stopped = true").contains("if (stoppableSource != expectedSource) return"))
    }

    @Test fun privilegeCardShowsIntroAndCircularFilledStartStopControls() {
        val source = File("src/main/java/com/sheepskip/app/ui/pages/PrivilegePage.kt").readText()
        val intro = "若已经完全允许后台运行、允许自启动，系统还是会杀进程、重启掉无障碍，或要使用自动化模式，均可开启特权服务，一键执行内置的ADB指令，增强应用保活能力。"
        assertTrue(source.contains("SubpageIntro(\"$intro\")"))
        assertTrue(source.indexOf(intro) < source.indexOf("// ---- 状态卡 ----"))
        val card = source.substringAfter("// ---- 状态卡 ----").substringBefore("SegmentedTabs(")
        assertTrue(card.contains("shape = CircleShape"))
        assertTrue(card.contains("Modifier.size(52.dp)"))
        assertTrue(source.contains("val stopSource = PrivilegeService.stoppableSource"))
        assertTrue(card.contains("canStop -> Icons.Filled.Stop"))
        assertTrue(card.contains("PrivilegeService.running || rootReadyWithoutStart -> Icons.Filled.Check"))
        assertTrue(card.contains("!PrivilegeService.running && !rootReadyWithoutStart && tab != 3"))
        assertTrue(card.contains("(canStop || canStart)"))
        assertTrue(card.contains("if (canStop && stopSource == PrivilegeService.stoppableSource) showStopAsk = true"))
        assertTrue(card.contains("else if (canStart && !PrivilegeService.running) startSelectedChannel()"))
        assertTrue(source.contains("remember(stopSource)"))
        assertTrue(source.contains("if (showStopAsk && stopSource != null)"))
        assertTrue(source.contains("PrivilegeService.stop(stopSource)"))
        assertTrue(card.contains("color = if (controlEnabled) c.actionPillBg else c.neutralPillBg"))
        val start = source.substringAfter("fun startSelectedChannel()").substringBefore("fun runCommand(")
        assertTrue(start.contains("val missing = adbPermissions(context, pairing = false)"))
        assertTrue(start.contains("if (missing.isEmpty()) PrivilegeService.startAdb(context)"))
        assertTrue(start.contains("1 -> startRoot()"))
        assertTrue(start.contains("2 -> startShizuku()"))
        assertFalse(start.contains("3 ->"))
        val adb = source.substringAfter("private fun AdbTab(").substringBefore("private fun ManualTab(")
        val status = adb.substringBefore("else -> \"1、配对\"").substringAfterLast("Text(\"无线调试\"")
        assertTrue(status.contains("color = c.actionPillBg"))
        assertTrue(status.contains("color = c.accentText"))
        assertTrue(status.contains("if (adbPaired) \"已配对\" else \"未配对\""))
    }

    @Test fun rootAuthorizationBlocksDuplicateStartAndAdbPairingButtonsStayOrdered() {
        val page = File("src/main/java/com/sheepskip/app/ui/pages/PrivilegePage.kt").readText()
        assertTrue(page.contains("rootServer?.let { it.uid == 0 && it.lifecycleBinder.isBinderAlive }"))
        assertTrue(page.contains("Root 服务已连接"))
        assertTrue(page.contains("授权状态以 Root 管理器为准"))
        assertFalse(page.contains("Root 已授权"))
        val root = page.substringAfter("private fun RootTab(").substringBefore("private fun AdbTab(")
        assertTrue(root.contains("authorized && !stopped -> \"已连接\""))
        assertTrue(root.contains("stopped -> \"恢复服务\""))
        assertTrue(root.contains("enabled = !busy && (!authorized || stopped)"))
        val start = page.substringAfter("fun startRoot()").substringBefore("fun startShizuku()")
        assertTrue(start.contains("|| rootStartBlocked) return"))
        val adb = page.substringAfter("private fun AdbTab(").substringBefore("if (showNetworkTrust)")
        val pair = adb.indexOf("else -> \"1、配对\"")
        val connect = adb.indexOf("\"2、启动中…\"")
        assertTrue(pair >= 0 && connect > pair)
        val actions = adb.substringAfter("Spacer(Modifier.height(LsSpace.card))").substringBefore("if (networkNextStep)")
        assertTrue(actions.contains("Row(Modifier.fillMaxWidth()"))
        assertEquals(1, actions.split("Modifier.weight(1f)").size - 1)
        assertEquals(1, actions.split("Modifier.weight(2f)").size - 1)
        assertTrue(actions.indexOf("Modifier.weight(1f)") < actions.indexOf("Modifier.weight(2f)"))
        assertFalse(actions.contains("Spacer("))
        assertFalse(adb.contains("PrimaryButton(\"手动配对\""))
        val notification = File("src/main/java/com/sheepskip/app/priv/AdbPairService.kt").readText()
            .substringAfter("private fun buildNotification()")
        assertTrue(notification.contains("\"手动配对\", manualPi"))
        assertTrue(notification.contains(".putExtra(EXTRA_MANUAL_PAIRING, true)"))
        assertTrue(page.contains("mutableStateOf(manualPairing)"))
        assertTrue(page.contains("if (showManualPair && android.os.Build.VERSION.SDK_INT >= 30)"))
        assertFalse(adb.contains("GreenPill(\"开发者选项\""))
        assertFalse(adb.contains("GreenPill(\"手动配对\""))
        assertTrue(page.contains("Text(\"前往开发者选项\""))
        val service = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
            .substringAfter("fun startRoot(context:").substringBefore("fun startShizuku(")
        assertTrue(service.indexOf("if (existing != null && existingTicket != null)") <
            service.indexOf("val ticket = beginStart(app)"))
    }

    @Test fun colorOsGuideCommandIsExplicitReversibleAndNotPartOfBackgroundRecovery() {
        val setup = File("src/main/java/com/sheepskip/app/priv/BrandSetup.kt").readText()
        val color = setup.substringAfter("private fun colorOsCommands()").substringBefore("private fun genericCommands()")
        val generic = setup.substringAfter("private fun genericCommands()")
        assertTrue(color.contains("command = DISABLE_A11Y_GUIDE"))
        assertTrue(color.contains("restoreCommand = RESTORE_A11Y_GUIDE"))
        assertFalse(generic.contains("A11Y_GUIDE"))
        assertTrue(setup.contains("com.oplus.safecenter/.accessibility.AccessibilityGuideCloseActivity"))
        assertFalse(setup.contains("pm disable --user 0 com.oplus.safecenter\""))
        val page = File("src/main/java/com/sheepskip/app/ui/pages/PrivilegePage.kt").readText()
        assertTrue(page.contains("cmd.restoreCommand?.let"))
        assertTrue(page.contains("BrandSetup.verifyGuideResult"))
        assertTrue(page.contains("BrandSetup.isGuideCommand(command)"))
        for (file in listOf("A11yRestore.kt", "SkipService.kt", "priv/Privilege.kt")) {
            val source = File("src/main/java/com/sheepskip/app/$file").readText()
            assertFalse(source.contains("BrandSetup.DISABLE_A11Y_GUIDE"))
        }
    }

    @Test fun colorOsGuideCardIsAbsentOnOtherBrandsAndHasExactComponentCommands() {
        val card = BrandSetup.commands(true).single { BrandSetup.isGuideCommand(it.command) }
        assertEquals("pm disable --user 0 com.oplus.safecenter/.accessibility.AccessibilityGuideCloseActivity", card.command)
        assertEquals("pm enable --user 0 com.oplus.safecenter/.accessibility.AccessibilityGuideCloseActivity", card.restoreCommand)
        assertEquals("禁用系统的无障碍提醒页，对其它应用的同类提醒也会生效。", card.note)
        assertTrue(BrandSetup.commands(false).none { BrandSetup.isGuideCommand(it.command) || it.restoreCommand != null })
        assertTrue(card.command.all { it.code in 0x20..0x7e })
    }

    @Test fun colorOsGuideRequiresMatchingReadbackAndPreservesShellFailures() {
        val ok = com.sheepskip.app.priv.Privilege.Result(true, 0, "done", com.sheepskip.app.priv.Privilege.Channel.ADB)
        assertSame(ok, BrandSetup.verifyGuideResult(BrandSetup.DISABLE_A11Y_GUIDE, ok) { 2 })
        assertSame(ok, BrandSetup.verifyGuideResult(BrandSetup.RESTORE_A11Y_GUIDE, ok) { 1 })
        assertFalse(BrandSetup.verifyGuideResult(BrandSetup.DISABLE_A11Y_GUIDE, ok) { 1 }.ok)
        assertFalse(BrandSetup.verifyGuideResult(BrandSetup.RESTORE_A11Y_GUIDE, ok) { 2 }.ok)
        assertFalse(BrandSetup.verifyGuideResult(BrandSetup.DISABLE_A11Y_GUIDE, ok) { error("not supported") }.ok)
        val failed = ok.copy(ok = false, exitCode = 1, error = "Permission denied")
        assertSame(failed, BrandSetup.verifyGuideResult(BrandSetup.DISABLE_A11Y_GUIDE, failed) { fail("failed command read back"); 2 })
        assertSame(ok, BrandSetup.verifyGuideResult(BrandSetup.EXEMPT_PACKAGE, ok) { fail("unrelated command read back"); 2 })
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
        assertTrue(root.contains("Privilege.liveRootServer(connect = true)"))
        assertTrue(root.contains("Privilege.autoGrantWriteSecure(app, \"channel_connected\", ticket)"))
        assertTrue(root.contains("it?.uid == 0 && it.lifecycleBinder.isBinderAlive"))
        val install = File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
            .substringAfter("fun installBootScript(").substringBefore("fun ensureExempt(")
        assertTrue(install.contains("MessageDigest.getInstance(\"SHA-256\")"))
        assertTrue(install.contains("if (execute(matches))"))
        assertTrue(install.contains("if (executor != null) executor(command) else RootShell.exec(command)"))
        assertFalse(install.contains("getLong(\"boot_script_version\""))
        val skip = install.substringAfter("if (execute(matches))").substringBefore("val writes")
        assertTrue(skip.contains("return true"))
        assertTrue(install.indexOf("mkdir -p \$backup") < install.indexOf("sh \$dir/sheepskip_guard.sh once"))
        assertTrue(install.indexOf("if (!runOnce || !current() || !shouldRun(context)") <
            install.indexOf("sh \$dir/sheepskip_guard.sh once"))
        val automatic = File("src/main/java/com/sheepskip/app/priv/Privilege.kt").readText()
        assertTrue(automatic.contains("executor = { execute(it).ok }, current = current, runOnce = false"))
        val setup = automatic.substringAfter("private fun prepareAuthorizedRoot(").substringBefore("fun requestShizukuPermission(")
        assertFalse(setup.contains("RootShell"))
    }

    @Test fun successfulBootScriptPreparationIsReusedOnlyForTheSameRootIntent() {
        val source = File("src/main/java/com/sheepskip/app/priv/Privilege.kt").readText()
        assertTrue(source.contains("private var bootScriptsReady: Pair<android.os.IBinder, Long>? = null"))
        val auto = source.substringAfter("fun autoGrantWriteSecure(").substringBefore("private fun prepareAuthorizedRoot(")
        assertTrue(auto.contains("bootScriptsReady?.first !== root?.lifecycleBinder || bootScriptsReady?.second != ticket"))
        val setup = source.substringAfter("private fun prepareAuthorizedRoot(").substringBefore("fun requestShizukuPermission(")
        assertTrue(setup.contains("prepared.first === server.lifecycleBinder && prepared.second == ticket"))
        assertTrue(setup.contains("ready && current() &&"))
        assertTrue(setup.contains("liveRootServer()?.lifecycleBinder === server.lifecycleBinder) server.lifecycleBinder to ticket else null"))
        assertTrue(setup.indexOf("if (!SkipService.canWriteSecure(context))") < setup.indexOf("val prepared = bootScriptsReady"))
        assertTrue(setup.indexOf("restricted = restrictedAllowed()") < setup.indexOf("val prepared = bootScriptsReady"))
        assertTrue(setup.indexOf("A11yRestore.ensureExempt(context)") < setup.indexOf("val prepared = bootScriptsReady"))
        assertFalse(setup.contains("putBoolean(\"bootScriptsReady\""))
    }

    @Test fun stoppedPrivilegeKeepsOldSetupOutAndAutomaticRootNeverPrompts() {
        val service = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
        val stop = service.substringAfter("fun stop(expectedSource: String)")
        assertTrue(stop.indexOf("stopped = true") < stop.indexOf("PrivilegedTouch.stop()"))
        assertTrue(stop.contains("intentGeneration.incrementAndGet()"))
        assertTrue(stop.contains("putBoolean(\"service_stopped\", true)"))
        val source = File("src/main/java/com/sheepskip/app/priv/Privilege.kt").readText()
        val auto = source.substringAfter("fun autoGrantWriteSecure(").substringBefore("private fun prepareAuthorizedRoot(")
        assertTrue(auto.contains("pendingGrant = Triple(app, reason, ticket)"))
        assertTrue(auto.contains("autoGrantWriteSecure(context, event, generation)"))
        val exec = source.substringAfter("internal fun execRootServer(").substringBefore("fun autoGrantWriteSecure(")
        assertTrue(exec.contains("BinderPrivilege.startCommand("))
        assertTrue(exec.contains("process.awaitResult(64 * 1024)"))
        assertTrue(exec.contains("finally { process.close() }"))
        assertFalse(exec.contains("execRoot("))
        assertFalse(exec.contains("RootShell"))
        val automation = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        assertFalse(automation.contains("if (!explicit) return if (prefs.getBoolean(\"root_authorized\""))
        val script = File("src/main/assets/sheepskip_guard.sh").readText()
        assertEquals(2, Regex("name=\"service_stopped\" value=\"true\"").findAll(script).count())
    }

    @Test fun removedVolumeShortcutPreservesOtherAssistiveTools() {
        assertEquals(listOf("talkback/.Service"),
            AccessibilityShortcut.remainingTargets("talkback/.Service:sheep/.Service", "sheep"))
        val startup = File("src/main/java/com/sheepskip/app/SkipApp.kt").readText()
        assertTrue(startup.contains("AccessibilityShortcut.removeOwnedShortcut(this)"))
        val recovery = File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
        assertTrue(recovery.contains("AccessibilityShortcut.removeOwnedShortcut(context)"))
        assertFalse(recovery.contains("markShortcutToggle") || recovery.contains("shortcutOffUntil"))
        assertFalse(recovery.contains("AccessibilityShortcut.ensureAutomatic("))
        val privilege = File("src/main/java/com/sheepskip/app/priv/Privilege.kt").readText()
        assertTrue(privilege.contains("AccessibilityShortcut.removeOwnedShortcut(app, ::current)"))
    }
}
