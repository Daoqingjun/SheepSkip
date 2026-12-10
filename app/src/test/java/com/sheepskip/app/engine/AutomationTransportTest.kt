package com.sheepskip.app.engine

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class AutomationTransportTest {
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
    @Test fun commonHostReadsInjectedNodesAndPreservesNativeActionChain() {
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertTrue(host.contains("private val readRoot:"))
        assertTrue(host.contains("readRoot()?.setGeneratedTime()"))
        assertTrue(host.contains("} + actionContext)"))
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
