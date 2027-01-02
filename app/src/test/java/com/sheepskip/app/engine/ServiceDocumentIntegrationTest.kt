package com.sheepskip.app.engine

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ServiceDocumentIntegrationTest {
    @Test fun localRuleMigrationDoesNotRunOnServiceMainThread() {
        val service = File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
        val connected = service.substring(service.indexOf("    override fun onServiceConnected()"),
            service.indexOf("        val bindingSettings = settings", service.indexOf("    override fun onServiceConnected()")))
        assertFalse(connected.contains("store.loadUserRules()"))
        assertFalse(connected.contains("store.saveUserRules("))
        assertTrue(connected.contains("ensureEngine()"))
        val startup = service.substring(service.indexOf("    private fun ensureEngine("), service.indexOf("    private fun setPaymentQuiet("))
        assertTrue(startup.indexOf("Thread {") < startup.indexOf("bindingStore.loadUserRules()"))
        assertTrue(startup.contains("bindingStore.saveUserRules(user)"))
    }

    @Test fun homePauseAndResumeNotifyNativeHostWithoutWaitingForWindowEvent() {
        val engine = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        val body = engine.substring(engine.indexOf("    fun onSilentModeChanged()"), engine.indexOf("    fun onRulesChanged()"))
        assertTrue(body.contains("nativeIngress.invalidate()"))
        assertTrue(body.contains("gkdHost.pause()"))
        assertTrue(body.contains("gkdHost.resume()"))
        assertFalse(body.contains("gkdHost.screenOn()"))
        assertTrue(body.contains("!paymentSuspended && screenWorkAllowed()"))
        val home = File("src/main/java/com/sheepskip/app/ui/pages/HomePage.kt").readText()
        assertTrue(home.contains("A11yRestore.disableByUserAsync(context)"))
        assertTrue(home.contains("A11yRestore.enableFromHome(context)"))
        val restore = File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
        val resume = restore.substringAfter("fun enableFromHome(").substringBefore("fun disableByUserAsync(")
        assertEquals(1, (home + resume).split("onSilentModeChanged()").size - 1)
        val notify = resume.indexOf("SkipService.instance?.engine?.onSilentModeChanged()")
        assertTrue(resume.indexOf("silentMode = false") in 0 until notify)
        assertTrue(notify in 0 until resume.indexOf("enableByUserAsync(app)"))
        val stop = restore.substringAfter("fun disableByUserAsync(").substringBefore("fun disableByUser(")
        assertTrue(stop.indexOf("service.engine?.onSilentModeChanged()") < stop.indexOf("service.disableSelf()"))
    }

    @Test fun documentProviderFailureCannotBeReportedAsSuccessfulExport() {
        val source = File("src/main/java/com/sheepskip/app/data/RuleBackup.kt").readText()
        val write = source.substring(source.indexOf("    fun writeDocument("), source.indexOf("    fun readDocument("))
        assertTrue(write.contains("openOutputStream(uri, \"wt\")"))
        assertTrue(write.contains("?: throw IOException"))
        assertTrue(write.indexOf("output.use") < write.indexOf("return summary"))
        val ui = File("src/main/java/com/sheepskip/app/ui/pages/RulesPage.kt").readText()
        assertTrue(ui.contains("RuleBackup.writeDocument(context, uri, store.nativeRulesText(), settings, selected)"))
        assertTrue(ui.contains("RuleBackup.readDocument(context, uri)"))
        assertFalse(ui.contains("openOutputStream(uri)?.use"))
    }
}
