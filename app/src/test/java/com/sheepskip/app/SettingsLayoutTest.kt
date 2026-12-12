package com.sheepskip.app

import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import com.sheepskip.app.data.skipPeriodKeys
import org.junit.Assert.*
import org.junit.Test

class SettingsLayoutTest {
    @Test fun sharedScopeKeepsAutomationRulesActiveAndOneSettingsEntry() {
        val source = File("src/main/java/com/sheepskip/app/priv/ScopedServiceController.kt").readText()
        val reconcile = source.substringAfter("private suspend fun reconcile(ticket: Long)").substringBefore("private suspend fun suspendCurrent")
        assertTrue(reconcile.indexOf("if (AutomationRuntime.isSelected(context))") < reconcile.indexOf("val configured ="))
        assertFalse(source.contains("AutomationRuntime.stop("))
        assertTrue(source.contains("!AutomationRuntime.isSelected(context) && state(context)"))
        val page = File("src/main/java/com/sheepskip/app/ui/pages/AppsPage.kt").readText()
        assertTrue(page.contains("settings.setServiceScopeApp(pkg, next)"))
        assertTrue(page.contains("settings.serviceScopeApps()"))
        assertTrue(page.contains("自动化规则继续运行"))
        val about = File("src/main/java/com/sheepskip/app/ui/pages/AboutPage.kt").readText()
        assertTrue(about.contains("title = if (automationMode) \"暂停伴生\" else \"局部关闭\""))
        assertFalse(about.contains("SettingRow(title = \"暂停伴生\""))
    }

    @Test fun compactNotificationUsesSharedAppSwitchAndNeverWeeklyMonthlyText() {
        val service = File("src/main/java/com/sheepskip/app/KeepAliveService.kt").readText()
        assertTrue(service.contains("今日跳过"))
        assertTrue(service.contains("已启用"))
        assertTrue(service.contains("settings.isAppSwitchOn(it)"))
        assertTrue(service.contains("private var installedPackages: Set<String>? = null"))
        assertTrue(service.contains("preferences.unregisterOnSharedPreferenceChangeListener"))
        assertFalse(service.contains(".notificationText()"))
        assertFalse(service.contains("本周"))
        assertFalse(service.contains("本月"))
        val page = File("src/main/java/com/sheepskip/app/ui/pages/AppsPage.kt").readText()
        assertTrue(page.contains("fun appSwitchOn(app: AppEntry): Boolean = settings.isAppSwitchOn(app.pkg)"))
    }

    @Test fun logDescriptionStatesSpecificRedactionWithoutClaimingCompleteRedaction() {
        val about = File("src/main/java/com/sheepskip/app/ui/pages/AboutPage.kt").readText()
        val log = File("src/main/java/com/sheepskip/app/data/RunLog.kt").readText()
        assertTrue(about.contains("打包运行日志与诊断信息，隐私已脱敏。"))
        assertTrue(about.contains("SectionHeader(\"日志\")"))
        assertFalse(about.contains("SectionHeader(\"运行日志\")"))
        assertFalse(about.contains("学习与测试版本"))
        assertTrue(about.contains("LsSpace.navClearance"))
        assertFalse(about.contains("日志完全脱敏"))
        assertTrue(log.contains("旧文本日志对 MATCH / TOAST-CALL"))
        assertTrue(log.contains("matchFields.replace(s)"))
        assertTrue(log.contains("labelField.replace(s,"))
    }

    @Test fun mondayWeekKeysHandleYearAndMonthBoundaries() {
        val zone = TimeZone.getTimeZone("Asia/Shanghai")
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).apply { timeZone = zone }
        assertEquals("2026-12-07", skipPeriodKeys(format.parse("2026-12-13 23:59")!!.time, zone).week)
        assertEquals("2026-12-14", skipPeriodKeys(format.parse("2026-12-14 00:00")!!.time, zone).week)
        val jan = skipPeriodKeys(format.parse("2027-01-01 00:00")!!.time, zone)
        assertEquals("2026-12-28", jan.week)
        assertEquals("2027-01", jan.month)
    }
    @Test fun statementPagesKeepLicensesAndSharedNavigation() {
        val about = File("src/main/java/com/sheepskip/app/ui/pages/AboutPage.kt").readText()
        assertTrue(about.contains("title = \"Github项目地址\""))
        assertTrue(about.contains("CATEGORY_APP_BROWSER"))
        assertFalse(about.contains("title = \"无障碍快捷键\""))
        assertFalse(about.contains("始终使用浅色界面"))
        assertTrue(about.contains("onOpenStatement(kind)"))
        assertTrue(about.indexOf("SectionHeader(\"常见问题\"") < about.indexOf("KeepAliveSettings(settings,"))
        assertTrue(about.indexOf("KeepAliveSettings(settings,") < about.indexOf("SectionHeader(\"外观\""))
        val statement = File("src/main/java/com/sheepskip/app/ui/pages/StatementPage.kt").readText()
        assertTrue(statement.contains("SubpageHeader(title, onBack)"))
        assertTrue(statement.contains("SubpageIntro("))
        assertEquals(9, Regex("LicenseEntry\\(\\\"").findAll(statement).count())
        assertTrue(statement.contains("羊跳跳自2.1版本之后，在规则执行层直接内联了 GKD 规则引擎的相关源码"))
    }
    @Test fun statsNotificationCoalescesEventsWithoutPollingOrExtraPersistence() {
        val service = File("src/main/java/com/sheepskip/app/KeepAliveService.kt").readText()
        assertTrue(service.contains("main.postDelayed(updateStats, 1_500L)"))
        assertTrue(service.contains("if (!refreshQueued)"))
        assertTrue(service.contains("if (text != lastStatsText)"))
        assertTrue(service.contains("main.removeCallbacks(updateStats)"))
        assertFalse(service.contains("while (true)"))
        assertFalse(service.contains("TIME_TICK"))
        assertFalse(service.contains("putInt("))
        val recorder = File("src/main/java/com/sheepskip/app/engine/RuleActionRecorder.kt").readText()
        assertTrue(recorder.contains("settings.recordAdSkip(now)"))
        assertTrue(recorder.contains("KeepAliveService.refreshStats()"))
        assertFalse(recorder.contains("settings.todayCount +="))
    }
}
