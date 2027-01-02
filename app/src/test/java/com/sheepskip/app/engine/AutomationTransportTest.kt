package com.sheepskip.app.engine

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class AutomationTransportTest {
    @Test fun auxiliaryGuardRechecksTheHandshakeAfterFailedLaunchAndBoundsRetries() {
        val file = File("src/main/java/com/sheepskip/app/priv/PrivilegedKeepAlive.kt").readText()
        val source = file
            .substringAfter("if (channel == Privilege.Channel.NONE) return@execute")
            .substringBefore("/** Called on recovery worker")
        assertFalse(source.contains("if (launch.ok) connect()"))
        assertTrue(source.contains("repeat(2)"))
        assertTrue(source.indexOf("Privilege.exec(") < source.lastIndexOf("if (connect()) return@execute"))
        assertTrue(file.contains("generation == intentGeneration.get() && PrivilegeService.isCurrent(privilegeTicket)"))
        assertTrue(file.contains("A11yRestore.shouldRun(app) && !AutomationRuntime.isSelected(app)"))
        assertTrue(source.contains("if (!allowed()) return@execute"))
        assertFalse(source.contains("enableByUser"))
        assertFalse(source.contains("disableSelf"))
    }

    @Test fun privilegedInputChecksTheActualServerAfterLaunchFailureWithoutStoppingAccessibility() {
        val source = File("src/main/java/com/sheepskip/app/priv/PrivilegedTouch.kt").readText()
            .substringAfter("fun prepare(").substringBefore("/** A surviving server")
        assertFalse(source.contains("check(result.ok)"))
        assertTrue(source.contains("repeat(2)"))
        val launch = source.indexOf("Privilege.exec(")
        assertTrue(launch >= 0 && source.indexOf("BinderPrivilege.connectReadyServer()", launch) > launch)
        assertTrue(source.contains("withTimeoutOrNull(8_000L)"))
        assertTrue(source.contains("lifecycleBinder?.isBinderAlive == true"))
        assertTrue(source.contains("if (available) return@withLock"))
        assertTrue(source.contains("ticket != generation"))
        assertFalse(source.contains("disableSelf"))
        assertFalse(source.contains("recordExplicitDisable"))
    }

    @Test fun frameworkServicesUseFreshAppProcessBindersAfterSoftRestart() {
        for (name in listOf("AutomationConnection", "PrivilegedTouch", "ScopedServiceController")) {
            val source = File("src/main/java/com/sheepskip/app/priv/$name.kt").readText()
            assertFalse("$name must bypass the surviving server's system-service cache",
                source.contains("PrivilegeBinderWrapper.fromSystemService("))
            assertTrue(source.contains("PrivilegedSystemServices.require("))
        }
        val resolver = File("src/main/java/com/sheepskip/app/priv/PrivilegedSystemServices.kt").readText()
        assertTrue(resolver.contains("android.os.ServiceManager"))
        assertTrue(resolver.contains("binder.isBinderAlive"))
        assertTrue(resolver.contains("PrivilegeBinderWrapper.fromBinder("))
        assertTrue(resolver.contains("getDeclaredField(\"sCache\")"))
        assertTrue(resolver.contains("cache[name] === binder && !binder.isBinderAlive"))
        assertTrue(resolver.contains("cache.remove(name)"))
        assertFalse(resolver.contains("cache.clear()"))
        val guard = File("src/main/java/com/sheepskip/app/priv/PrivilegedGuardMain.kt").readText()
        assertTrue(guard.contains("PrivilegedSystemServices.resolve(\"accessibility\")"))
        val touch = File("src/main/java/com/sheepskip/app/priv/PrivilegedTouch.kt").readText()
        val reset = touch.substringAfter("fun frameworkRecreated()").substringBefore("fun stop()")
        assertTrue(reset.indexOf("generation++") < reset.indexOf("ready = null"))
        assertTrue(reset.indexOf("ready = null") < reset.indexOf("refresh("))
        assertFalse(resolver.contains("HashMap"))
        assertFalse(resolver.contains("REMOTE_PROCESS"))
    }

    @Test fun deadBinderIsEvictedOnceAndReplacementMustBeAlive() {
        fun binder(alive: Boolean): android.os.IBinder = java.lang.reflect.Proxy.newProxyInstance(
            android.os.IBinder::class.java.classLoader, arrayOf(android.os.IBinder::class.java)) { _, method, _ ->
                when (method.name) { "isBinderAlive" -> alive; else -> null }
            } as android.os.IBinder
        val dead = binder(false)
        val live = binder(true)
        var cached = dead
        var reads = 0
        var removals = 0
        val resolved = com.sheepskip.app.priv.PrivilegedSystemServices.resolveLive({ reads++; cached }) {
            assertSame(dead, it); removals++; cached = live
        }
        assertSame(live, resolved)
        assertEquals(2, reads)
        assertEquals(1, removals)
        assertSame(live, com.sheepskip.app.priv.PrivilegedSystemServices.resolveLive({ live }) { fail("live binder removed") })
        assertNull(com.sheepskip.app.priv.PrivilegedSystemServices.resolveLive({ null }) { fail("missing binder removed") })
        assertNull(com.sheepskip.app.priv.PrivilegedSystemServices.resolveLive({ dead }) { })
    }

    @Test fun unlockAndForegroundReturnReconcileTheExistingSession() {
        val runtime = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        val check = runtime.substringAfter("fun checkEvent(").substringBefore("fun reloadCurrentRules(")
        assertTrue("首页恢复不能只在会话断开时重启，已有会话也必须核对屏幕", check.contains("AutomationScreenPolicy.reconciles(reason)"))
        assertTrue(check.contains("session?.screenChanged(reason)"))
        assertTrue(runtime.contains("val ticket = screenRevision.incrementAndGet()"))
        assertTrue(runtime.contains("ticket != screenRevision.get()"))
        assertTrue(runtime.contains("handler.removeCallbacks(unlockSettledCheck)"))
        val close = runtime.substringAfter("override fun close()")
        assertTrue(close.contains("main.removeCallbacks(unlockSettledCheck)"))
    }

    @Test fun protectedUnlockBroadcastAcceptsSystemUiOutsideTheSystemUid() {
        val runtime = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        val register = runtime.substringAfter("fun prepare()").substringBefore("fun screenChanged(")
        assertTrue(register.contains("Context.RECEIVER_EXPORTED"))
        assertTrue(register.contains("Intent.ACTION_USER_PRESENT"))
        assertTrue(register.contains("Intent.ACTION_USER_UNLOCKED"))
        val keepalive = File("src/main/java/com/sheepskip/app/KeepAliveRuntime.kt").readText()
        val receiver = keepalive.substringAfter("val receiver = object : BroadcastReceiver()").substringBefore("val manager =")
        assertTrue(receiver.contains("Context.RECEIVER_EXPORTED"))
        assertTrue(receiver.contains("else -> return"))
        assertFalse(receiver.contains("addAction(\"com.sheepskip.app."))
    }

    @Test fun serverLossPreservesIntentAndRechecksTheChannelAfterClosing() {
        val runtime = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        val loss = runtime.substringAfter("BinderPrivilege.serverState.collect { info ->")
            .substringBefore("if (info != null")
        assertFalse("Unexpected disconnect must not clear the user's ON intent", loss.contains("writeIntent("))
        assertFalse(loss.contains("recordExplicitDisable"))
        assertTrue(loss.contains("stop("))
        assertTrue(loss.contains("keepSelected = true"))
        assertTrue("A replacement arriving during close must be checked again",
            loss.indexOf("checkEvent(context, \"channel_connected\")") > loss.indexOf("KeepAliveService.sync(context, false)"))
    }

    @Test fun automaticReconnectWaitsForALiveChannelBeforeSpendingTheBudget() {
        val runtime = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        val start = runtime.substringAfter("fun start(").substringBefore("fun stop(")
        val gate = start.indexOf("if (!explicit && !recoveryChannelAvailable())")
        assertTrue("No channel must wait rather than fail and latch recovery", gate >= 0)
        assertTrue(gate < start.indexOf("A11yRestore.acquireAutomaticRecovery"))
        val waiting = start.substring(gate).substringBefore("A11yRestore.acquireAutomaticRecovery")
        assertFalse(waiting.contains("writeIntent("))
        assertFalse(waiting.contains("recoveryExhausted = true"))
        val availability = runtime.substringAfter("private fun recoveryChannelAvailable()").substringBefore("fun initialize(")
        assertTrue(availability.contains("lifecycleBinder?.isBinderAlive == true"))
        assertFalse(availability.contains("AdbConnectionClient.isConnected()"))
        assertTrue(availability.contains("Privilege.shizukuReady()"))
        assertFalse(availability.contains("Privilege.exec("))
        assertFalse(availability.contains("startAdb("))
        assertTrue(start.contains("!desired(context) || A11yRestore.isExplicitOff(context)"))
    }

    @Test fun supersededCloseCannotPublishOrRunItsRecoveryCallback() {
        val runtime = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        val stop = runtime.substringAfter("fun stop(").substringBefore("fun disableByUser(")
        val drained = stop.substringAfter("current?.host?.awaitClosed()")
        assertTrue(drained.indexOf("if (generation.get() != ticket) return@withLock") >= 0)
        assertTrue(drained.indexOf("if (generation.get() != ticket) return@withLock") <
            drained.indexOf("if (!keepSelected)"))
        assertTrue(stop.contains("main.post { if (generation.get() == ticket && session == null && !status.value.busy) done() }"))
    }

    @Test fun wakeAndChannelReadinessCanRecoverWithoutOverridingUserOff() {
        val runtime = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        val check = runtime.substringAfter("fun checkEvent(").substringBefore("fun reloadCurrentRules(")
        for (reason in listOf("screen_on", "user_present", "user_unlocked", "root_server_connected"))
            assertTrue("Missing recovery event: $reason", check.contains("reason == \"$reason\""))
        assertTrue(check.indexOf("A11yRestore.isExplicitOff(context)") < check.indexOf("start(context, explicit = false)"))
        assertTrue(check.indexOf("ScopedServiceController.blocks(context)") < check.indexOf("start(context, explicit = false)"))
        assertTrue(check.contains("!recoveryExhausted"))
        assertTrue(runtime.contains("if (explicit) A11yRestore.recordExplicitEnable(context, true)"))
    }

    @Test fun channelLostDuringAutomaticConnectWaitsWithoutLatchingFailure() {
        val runtime = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        val failure = runtime.substringAfter("} catch (error: Exception) {").substringBefore("fun stop(")
        val waiting = failure.substringAfter("else if (!explicit && !recoveryChannelAvailable()) {")
            .substringBefore("} else")
        assertTrue(waiting.contains("waiting_channel"))
        assertFalse(waiting.contains("recoveryExhausted = true"))
        assertFalse(waiting.contains("writeIntent("))
        assertTrue(failure.indexOf("KeepAliveService.causedStartFailure(error)") <
            failure.indexOf("else if (!explicit && !recoveryChannelAvailable())"))
    }

    @Test fun connectionTimeoutDuringAutomaticRecoveryNeverBecomesUserDisable() {
        val runtime = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText().replace("\r\n", "\n")
        val failure = runtime.substringAfter("} catch (error: Exception) {").substringBefore("fun stop(")
        assertTrue(failure.contains("AutomationRecoveryPolicy.isConnectionTimeout(error)"))
        val timeout = failure.substringAfter("if (AutomationRecoveryPolicy.isConnectionTimeout(error) || error is AutomationRecoveryPolicy.ChannelStartFailure) {").substringBefore("} else")
        assertTrue(timeout.contains("scheduleConnectionRecovery(context, ticket, error)"))
        assertFalse("连接超时不能清除用户运行意图", timeout.contains("writeIntent("))
        assertFalse("连接超时不能伪造用户关闭", timeout.contains("runtimeStopAfterFailure("))
        val stop = runtime.substringAfter("fun stop(").substringBefore("fun disableByUser(")
        assertTrue(stop.contains("cancelConnectionRecovery()"))
    }

    @Test fun lateBootReadinessReachesAutomationWithoutOverridingUserOff() {
        val restore = File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
        val system = restore.substringAfter("fun markSystemEvent(").substringBefore("fun onSettingsChanged(")
        assertTrue(system.contains("if (shouldSchedule && com.sheepskip.app.priv.AutomationRuntime.isSelected(context))"))
        assertTrue(system.contains("AutomationRuntime.checkEvent(context, token)"))
        val runtime = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        val check = runtime.substringAfter("fun checkEvent(").substringBefore("fun reloadCurrentRules(")
        assertTrue(check.indexOf("A11yRestore.isExplicitOff(context)") < check.indexOf("val bootReady"))
        assertTrue(check.contains("reason.startsWith(\"boot:\")"))
        assertTrue(check.contains("(bootReady || (newOpportunity && timeoutExhausted)) && !active && !status.value.busy"))
        assertTrue(check.contains("reason == \"wireless_enabled\""))
        assertTrue(check.contains("reason == \"shizuku_ready\""))
    }

    @Test fun explicitAutomationStartChecksActualRootWithoutRequiringAnInternalMarker() {
        val source = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        val select = source.substringAfter("private fun selectAutomationChannel(").substringBefore("fun start(")
        assertTrue(select.contains("if (!explicit) return"))
        assertTrue(select.contains("Privilege.exec(context, Privilege.Channel.ROOT, \"id\", 8_000L)"))
        assertTrue(select.indexOf("if (!explicit) return") < select.indexOf("Privilege.exec("))
        assertTrue(select.contains("putBoolean(\"root_authorized\", true).commit()"))
        assertTrue(source.contains("KeepAliveDiagnostics.record(context, \"automation_start_failed\""))
    }

    @Test fun modeAndFilterMenusShareTranslucentContainerAndChoices() {
        val components = File("src/main/java/com/sheepskip/app/ui/Components.kt").readText()
        assertTrue(components.contains("internal fun LsDropdownMenu("))
        assertTrue(components.contains("containerColor = c.card.copy(alpha = 0.80f)"))
        val menu = components.substringAfter("internal fun LsDropdownMenu(").substringBefore("internal fun LsMenuChoice(")
        assertFalse(menu.contains("Modifier.background"))
        assertTrue(menu.contains("shadowElevation = 0.dp"))
        assertTrue(menu.contains("border = BorderStroke(1.dp"))
        assertTrue(components.contains("Brush.linearGradient(listOf(c.edgeTop, c.edgeBottom, c.edgeTop))"))
        val apps = File("src/main/java/com/sheepskip/app/ui/pages/AppsPage.kt").readText()
        val settings = File("src/main/java/com/sheepskip/app/ui/pages/AboutPage.kt").readText()
        assertTrue(apps.contains("LsDropdownMenu(expanded = expanded"))
        assertTrue(settings.contains("LsDropdownMenu(expanded = expanded"))
        assertTrue(apps.contains("LsMenuChoice(text = order.label"))
        assertTrue(settings.contains("LsMenuChoice(text = \"自动化\""))
        assertTrue(apps.contains("LSSwitch(checked = checked, onCheckedChange = onCheckedChange)"))
    }

    @Test fun capturesOwnerAndDoesNotReplayFailedPhysicalInput() = runBlocking {
        var calls = 0
        val selected = AutomationActions({ _, _, _ -> calls++; false }, { _, _, _, _, _ -> calls++; false }, { calls++; false })
        withContext(selected) {
            val owner = kotlin.coroutines.coroutineContext[AutomationActions]!!
            assertSame(selected, owner)
            assertFalse(owner.tap(10f, 20f, 100))
            assertEquals(1, calls)
        }
        assertNull(kotlin.coroutines.coroutineContext[AutomationActions])
    }
    @Test fun learningTapCoexistsWithAutomationForOneActionOnly() = runBlocking {
        val durations = mutableListOf<Long>()
        val owner = AutomationActions({ _, _, ms -> durations.add(ms); false }, { _, _, _, _, _ -> false }, { false })
        for (tap in listOf(LearnedTap(), LearnedTap(TapRoute.PRIVILEGED, 175))) {
            withContext(owner + TapContext(tap)) {
                val context = kotlin.coroutines.coroutineContext
                assertSame(owner, context[AutomationActions])
                assertEquals(tap, context[TapContext]?.tap)
                assertFalse(context[AutomationActions]!!.tap(10f, 20f, context[TapContext]!!.tap.millis))
            }
            assertNull(kotlin.coroutines.coroutineContext[TapContext])
            assertNull(kotlin.coroutines.coroutineContext[AutomationActions])
        }
        assertEquals(listOf(120L, 175L), durations)
    }

    @Test fun commonHostReadsInjectedNodesAndPreservesNativeActionChain() {
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertTrue(host.contains("private val readRoot:"))
        assertTrue(host.contains("readRoot()?.setGeneratedTime()"))
        assertTrue(host.contains("} + actionContext + (model.learnedTap?.let(::TapContext) ?: kotlin.coroutines.EmptyCoroutineContext)"))
        assertTrue(host.contains("ActionPerformer.getAction(action).perform(node, rule.parameters)"))
        val screen = File("src/main/java/li/gkd/app/util/ScreenUtils.kt").readText()
        assertTrue(screen.contains("AutomationRuntime.contextForScreen()"))
        assertFalse(screen.contains("checkNotNull(SkipService.instance)"))
    }
    @Test fun automationUsesSameSubscriptionHostWithoutSecondMatchingEngineOrPolling() {
        val runtime = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        assertTrue(runtime.contains("GkdExecutionHost(context, settings, repo"))
        val mask = runtime.substringAfter("private fun updateMask()").substringBefore("@Suppress(\"DEPRECATION\") fun event(")
        assertTrue(mask.contains("NativeEventSubscription.mask("))
        assertTrue(mask.contains("interactive = effective,"))
        assertTrue(mask.contains("if (!interactive && maskReady) return"))
        val sleep = runtime.substringAfter("if (!on) {").substringBefore("handler.post {")
        assertTrue(sleep.contains("host.pause(); queue.invalidate()"))
        assertFalse(sleep.contains("onForegroundChanged(context, null)"))
        assertFalse(sleep.contains("maskReady = false"))
        assertTrue(runtime.contains("screenChanged(\"window_wake\")"))
        for (quiet in listOf(false,true)) for (manual in listOf(false,true)) for (clicks in listOf(false,true))
            assertEquals("inactive automation never subscribes",0,NativeEventSubscription.mask(false,quiet,manual,clicks))
        assertTrue(runtime.contains("checkGkdActionGuard()"))
        assertTrue(runtime.contains("connection.server.lifecycleBinder"))
        assertFalse(runtime.contains("Timer("))
        assertFalse(runtime.contains("WakeLock"))
        assertFalse(runtime.contains("while (true)"))
        assertFalse(runtime.contains("delay("))
    }
    @Test fun recoveryAndServiceCannotRestartSecondExecutorDuringAutomation() {
        val restore = File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
        val recovery = restore.substring(restore.indexOf("private fun recover("), restore.indexOf("fun installBootScript"))
        assertTrue(recovery.indexOf("AutomationRuntime.isSelected(context)") < recovery.indexOf("val enabled ="))
        val service = File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
        assertTrue(service.contains("if (com.sheepskip.app.priv.AutomationRuntime.selected) return"))
        assertTrue(service.contains("internal fun suspendForAutomation(): RuleEngine?"))
    }
    @Test fun disposedEngineCannotLazilyCreateAnUnclosedHostDuringModeHandoff() {
        val source = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        assertTrue(source.contains("private val gkdHost get() = synchronized(gkdHostDelegate)"))
        assertTrue(source.contains("gkdHostDelegate.value.also { if (disposed) it.close() }"))
        assertTrue(source.contains("if (gkdHostDelegate.isInitialized()) gkdHostDelegate.value.close()"))
    }
    @Test fun automationStopsBeforeReleasingConnectionAndNeverGloballyDisablesAccessibility() {
        val runtime = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        assertTrue(runtime.contains("putBoolean(\"automation_desired\", enabled).commit()"))
        assertTrue(runtime.contains("old?.effective = false"))
        assertTrue(runtime.contains("generation.get() != ticket"))
        assertFalse(runtime.contains("putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0)"))
        val connection = File("src/main/java/com/sheepskip/app/priv/AutomationConnection.kt").readText()
        assertTrue(connection.contains("FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES"))
        assertTrue(connection.contains("server.lifecycleBinder"))
    }
}
