package com.sheepskip.app

import com.sheepskip.app.priv.AutomationStartRequirements
import com.sheepskip.app.priv.registerAutomationClient
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class AutomationStartRequirementsTest {
    @Test fun registrationUsesActualSystemResultAndCanSucceedAfterRelease() {
        var attempts = 0
        val conflict = IllegalStateException("UiAutomationService android.os.BinderProxy@12already registered!")
        val wrapped = java.lang.reflect.InvocationTargetException(conflict)
        for (error in listOf(conflict, wrapped)) {
            val reported = runCatching { registerAutomationClient { attempts++; throw error } }.exceptionOrNull()!!
            assertSame(error, reported.cause)
            assertTrue(reported.message.orEmpty().contains("一次只能连接一个服务"))
            assertFalse(reported.message.orEmpty().contains("其他应用"))
        }
        assertEquals(2, attempts)
        registerAutomationClient { attempts++ }
        assertEquals(3, attempts)
    }

    @Test fun unrelatedRegistrationFailuresStayDistinctFromOccupancy() {
        for (error in listOf(SecurityException("UiAutomationService already registered"),
            IllegalStateException("Service already registered"), IllegalStateException("UiAutomationService not registered!"),
            java.util.concurrent.TimeoutException("UiAutomation connection timed out"))) {
            val actual = runCatching { registerAutomationClient { throw error } }.exceptionOrNull()
            assertSame(error, actual)
        }
    }

    @Test fun ordinaryServiceDumpsCannotVetoAutomationOrGrantClientOwnership() {
        val dir = File("src/main/java/com/sheepskip/app/priv")
        val bridge = dir.resolve("AutomationConnection.kt").readText()
        assertFalse(bridge.contains("binder.dump("))
        assertFalse(dir.resolve("AutomationRuntime.kt").readText().contains("AutomationConnection.isOccupied()"))
        val register = bridge.indexOf("registerAutomationClient { invoke { register.invoke(")
        assertTrue(register in 0 until bridge.indexOf("client = target"))
        assertTrue(register < bridge.indexOf("registered = true"))
        assertTrue(bridge.contains("val old = client ?: return"))
    }

    @Test fun permissionChecksRespectActualApiBoundaries() {
        assertNotNull(AutomationStartRequirements.permissionError(25, true))
        assertNotNull(AutomationStartRequirements.permissionError(37, false))
        assertNull(AutomationStartRequirements.permissionError(26, true, foreground = false, specialUse = false))
        assertNotNull(AutomationStartRequirements.permissionError(28, true, foreground = false))
        assertNull(AutomationStartRequirements.permissionError(29, true, specialUse = false, appOpDenied = true))
        assertNotNull(AutomationStartRequirements.permissionError(34, true, specialUse = false))
        assertNotNull(AutomationStartRequirements.permissionError(37, true, appOpDenied = true))
        assertNull(AutomationStartRequirements.permissionError(37, true))
    }

    @Test fun readinessAndPermissionsPrecedePersistentModeAndAccessibilityTeardown() {
        val source = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        val start = source.substringAfter("fun start(").substringBefore("fun stop(")
        val commit = start.indexOf("writeIntent(context, true, true)")
        assertTrue(commit > 0)
        for (check in listOf("checkStartPermissions(context)", "android.permission.RETRIEVE_WINDOW_CONTENT",
            "android.permission.INJECT_EVENTS", "candidate.connection.connect(candidate::event)",
            "KeepAliveService.awaitReady(context, retryFailed = explicit)", "candidate.prepare()"))
            assertTrue(check, start.indexOf(check) in 0 until commit)
        assertTrue(commit < start.indexOf("suspendForAutomation()"))
        assertTrue(start.indexOf("candidate.begin()") < start.indexOf("A11yRestore.recordExplicitEnable(context, true)"))
        assertFalse(start.contains("recordExplicitDisable("))
        assertTrue(start.contains("if (switchingMode && modeCommitted && ticket == generation.get())"))
        assertTrue(start.contains("writeIntent(context, false, previousDesired)"))
        assertTrue(start.contains("if (accessibilitySuspended && restoreAccessibility)"))
        val gate = start.substringAfter("} catch (error: Exception) {")
        assertFalse(gate.contains("if (explicit && !selected) A11yRestore.restoreAsync(context)"))
    }

    @Test fun foregroundPreparationIsTemporaryAndDoesNotWriteModeOrUserEnable() {
        val source = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        assertTrue(source.contains("finally {"))
        assertTrue(source.contains("foregroundPreparation = null"))
        val service = File("src/main/java/com/sheepskip/app/KeepAliveService.kt").readText()
        assertTrue(service.contains("AutomationRuntime.preparingForeground"))
        assertTrue(source.contains("unsafeCheckOpNoThrow("))
        assertTrue(source.contains("SkipService.canWriteSecure(context)"))
    }
}
