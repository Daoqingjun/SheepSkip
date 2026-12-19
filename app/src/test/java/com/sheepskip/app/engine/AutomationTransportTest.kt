package com.sheepskip.app.engine

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class AutomationTransportTest {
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
        assertTrue(resolver.contains("PrivilegeBinderWrapper.fromBinder(binder)"))
        assertFalse(resolver.contains("HashMap"))
        assertFalse(resolver.contains("REMOTE_PROCESS"))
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
        val register = runtime.substringAfter("fun begin()").substringBefore("fun screenChanged(")
        assertTrue(register.contains("Context.RECEIVER_EXPORTED"))
        assertTrue(register.contains("Intent.ACTION_USER_PRESENT"))
        assertTrue(register.contains("Intent.ACTION_USER_UNLOCKED"))
        val keepalive = File("src/main/java/com/sheepskip/app/KeepAliveRuntime.kt").readText()
        val receiver = keepalive.substringAfter("val receiver = object : BroadcastReceiver()").substringBefore("val manager =")
        assertTrue(receiver.contains("Context.RECEIVER_EXPORTED"))
        assertTrue(receiver.contains("else -> return"))
        assertFalse(receiver.contains("addAction(\"com.sheepskip.app."))
    }

    @Test fun connectionTimeoutDuringAutomaticRecoveryNeverBecomesUserDisable() {
        val runtime = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText().replace("\r\n", "\n")
        val failure = runtime.substringAfter("} catch (error: Exception) {").substringBefore("fun stop(")
        assertTrue(failure.contains("AutomationRecoveryPolicy.isConnectionTimeout(error)"))
        val timeout = failure.substringAfter("if (AutomationRecoveryPolicy.isConnectionTimeout(error)) {").substringBefore("} else")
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
        assertTrue(check.contains("bootReady && !active && !status.value.busy"))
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
        assertTrue(runtime.contains("!interactive || !effective -> 0"))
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
