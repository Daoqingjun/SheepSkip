package com.sheepskip.app

import android.app.Instrumentation
import android.os.Bundle
import com.sheepskip.app.data.Settings
import com.sheepskip.app.engine.*
import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.model.AppInfo
import li.gkd.app.rule.RuleMatchEnvironment
import li.gkd.app.rule.RuleRuntime
import li.gkd.app.rule.TopActivity
import org.json.JSONArray
import org.json.JSONObject

/** Isolated device scope checks only; never registered in release. No UI actions. */
class SystemAppScopeInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = JSONObject()
        try {
            val context = targetContext
            val repo = (context.applicationContext as SkipApp).repo
            repo.loadBlocking()
            val icons = repo.launchableSystemApps
            check(icons.isNotEmpty()) { "No launchable system apps visible" }
            val prefs = context.getSharedPreferences("system_scope_acceptance", 0)
            prefs.edit().clear().commit()
            val settings = Settings(prefs, context.packageName,
                hasDedicatedSplash = repo::hasDedicatedSplashRule,
                hasDedicatedTeen = repo::hasDedicatedTeenRule,
                hasGlobalSplash = repo::hasGlobalSplashRule,
                defaultSystemWhitelisted = repo::isDefaultWhitelistedSystemApp,
                hasGlobalSplashCandidate = repo::hasGlobalSplashCandidate)
            // Finish the existing lazy brand/whitelist migrations before the no-write baseline.
            settings.brandAdaptOffSet()
            settings.whitelist()
            val before = prefs.all
            val enabled = icons.filter { settings.isGlobalSplashEnabled(it) }
            check(enabled.isNotEmpty()) { "No default system splash apps" }
            val source = repo.nativeSnapshot()
            val graph = GkdExecutionCatalog(source.subscriptions, source.models,
                RuleRuntime(environment = { RuleMatchEnvironment(systemAppIds = icons) }),
                { pkg -> runCatching {
                    val info = context.packageManager.getPackageInfo(pkg, 0)
                    @Suppress("DEPRECATION")
                    AppInfo(pkg, pkg, info.versionCode, info.versionName, true, info.lastUpdateTime, false, 0)
                }.getOrNull() },
                { pkg, model -> settings.isRuleGroupEnabled(pkg, model) },
                nativeDocuments = listOfNotNull(source.local, source.brand), launchableSystemApps = icons)
            val nativeEnabled = enabled.filter { pkg ->
                ForegroundRuleSnapshot(TopActivity(pkg), false, graph.summary(pkg)).globalRules.any {
                    graph.identities[it]?.isUnifiedGlobalSplash == true }
            }
            check(nativeEnabled.isNotEmpty()) { "UI on but native scope blocked all apps" }
            check(prefs.all == before) { "Default reads changed: before=$before; after=${prefs.all}" }
            result.put("launchable_system_apps", JSONArray(icons.sorted()))
            result.put("default_enabled", JSONArray(enabled.sorted()))
            result.put("native_scope_enabled", JSONArray(nativeEnabled.sorted()))
            result.put("default_reads_do_not_write", true)
            val pkg = nativeEnabled.first()
            settings.setGlobalSplashEnabledFromAppDetail(pkg, false)
            check(!settings.isGlobalSplashEnabled(pkg))
            settings.setGlobalSplashEnabledFromAppDetail(pkg, true)
            settings.setAppEnabled(pkg, false)
            check(!settings.isGlobalSplashEnabled(pkg))
            settings.setAppEnabled(pkg, true)
            settings.setWhitelisted(pkg, true)
            check(settings.isWhitelisted(pkg) && !settings.isAppEnabled(pkg))
            result.put("manual_choices_preserved", true)
            val dedicated = source.models.filter { it.pkg.isNotBlank() }.map { it.pkg }.distinct()
                .filter { runCatching {
                    context.packageManager.getApplicationInfo(it, 0).flags and
                        android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
                }.getOrDefault(false) }
            for (id in dedicated) check(!repo.isDefaultWhitelistedSystemApp(id)) { "Dedicated system app whitelisted: $id" }
            result.put("dedicated_system_apps_not_auto_whitelisted", JSONArray(dedicated.sorted()))
            prefs.edit().clear().commit()
            result.put("passed", true)
            finish(0, Bundle().apply { putString("result", result.toString()) })
        } catch (error: Throwable) {
            result.put("error", error.stackTraceToString())
            finish(1, Bundle().apply { putString("result", result.toString()) })
        }
    }
}
