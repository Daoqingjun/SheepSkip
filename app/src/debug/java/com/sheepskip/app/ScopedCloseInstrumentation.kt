package com.sheepskip.app

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import com.sheepskip.app.priv.*
import com.sheepskip.app.data.Settings
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import priv.kit.core.Privilege as BinderPrivilege

/** Debug-only device acceptance. No exported production entry point. */
class ScopedCloseInstrumentation : Instrumentation() {
    private lateinit var args: Bundle
    override fun onCreate(arguments: Bundle) { super.onCreate(arguments); args = arguments; start() }
    override fun onStart() {
        val result = JSONObject()
        try {
            val context = targetContext
            val mode = args.getString("mode") ?: "accessibility"
            val settings = Settings(context)
            fun await(label: String, condition: () -> Boolean) {
                val deadline = SystemClock.elapsedRealtime() + 45000
                while (!condition()) {
                    check(SystemClock.elapsedRealtime() < deadline) { "timeout: $label; scoped=${ScopedServiceController.status.value}; auto=${AutomationRuntime.status.value}" }
                    SystemClock.sleep(100)
                }
                result.put(label, true)
            }
            fun app(action: String) {
                context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            AutomationConnection.enableHiddenApiAccess()
            runBlocking { BinderPrivilege.connectReadyServer() }
            if (args.getString("action") == "starter") {
                result.put("command", BinderPrivilege.nativeStarterCommand)
            } else if (args.getString("action") == "status") {
                ScopedServiceController.reconnect(context)
                SystemClock.sleep(1000)
                result.put("scoped", ScopedServiceController.status.value.toString())
            } else {
                check(SkipService.canWriteSecure(context)) { "WSS missing" }
                runBlocking { withTimeout(8000) { BinderPrivilege.serverState.first { it != null } } }
                ScopedServiceController.reconnect(context)
                await("listener_ready") { ScopedServiceController.status.value.available }
                if (A11yRestore.isExplicitOff(context)) ScopedServiceController.onUserStopped(context)
                check(settings.setScopedServiceEnabled(false))
                await("temporary_state_cleared") { !ScopedServiceController.blocks(context) }
                app(android.provider.Settings.ACTION_SETTINGS)
                if (mode == "automation") {
                    val latch = java.util.concurrent.CountDownLatch(1)
                    var success = false
                    AutomationRuntime.start(context, explicit = false) { success = it; latch.countDown() }
                    // First-time start is explicit, all permissions/server already supplied by test harness.
                    if (!latch.await(12, java.util.concurrent.TimeUnit.SECONDS) || !success) {
                        val second = java.util.concurrent.CountDownLatch(1)
                        AutomationRuntime.start(context) { success = it; second.countDown() }
                        check(second.await(15, java.util.concurrent.TimeUnit.SECONDS) && success)
                    }
                    await("started") { AutomationRuntime.active }
                } else {
                    val latch = java.util.concurrent.CountDownLatch(1)
                    AutomationRuntime.useAccessibility(context) { latch.countDown() }
                    check(latch.await(12, java.util.concurrent.TimeUnit.SECONDS))
                    await("started") { SkipService.instance != null }
                }
                check(settings.setScopedServiceApp("com.android.settings", true))
                check(settings.setScopedServiceEnabled(true))
                ScopedServiceController.refresh()
                await("held_on_entry") { ScopedServiceController.blocks(context) }
                await("service_actually_closed") { SkipService.instance == null && !AutomationRuntime.active &&
                    !AutomationRuntime.status.value.busy && !PureCompanionController.bound }
                val listed = android.provider.Settings.Secure.getString(context.contentResolver,
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
                check(!listed.contains(context.packageName)) { "own component still enabled: $listed" }
                result.put("own_components_removed", true)
                // Stay beyond the legacy delayed recovery check; it must not revive a scoped stop.
                SystemClock.sleep(9000)
                check(ScopedServiceController.blocks(context) && SkipService.instance == null && !AutomationRuntime.active)
                result.put("no_self_heal_revive", true)
                app(Intent.ACTION_MAIN.let { android.provider.Settings.ACTION_SETTINGS })
                context.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                await("resumed_on_exit") { !ScopedServiceController.blocks(context) &&
                    (if (mode == "automation") AutomationRuntime.active else SkipService.instance != null) }
                repeat(3) { index ->
                    app(android.provider.Settings.ACTION_SETTINGS)
                    await("reentry_$index") { ScopedServiceController.blocks(context) }
                    context.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    await("reexit_$index") { !ScopedServiceController.blocks(context) &&
                        (if (mode == "automation") AutomationRuntime.active else SkipService.instance != null) }
                }
                app(android.provider.Settings.ACTION_SETTINGS)
                await("entry_before_user_stop") { ScopedServiceController.blocks(context) }
                val stop = java.util.concurrent.CountDownLatch(1)
                A11yRestore.disableByUserAsync(context) { stop.countDown() }
                check(stop.await(45000, java.util.concurrent.TimeUnit.MILLISECONDS))
                context.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                SystemClock.sleep(1500)
                check(A11yRestore.isExplicitOff(context) && SkipService.instance == null && !AutomationRuntime.active)
                result.put("user_stop_wins", true)
                check(settings.setScopedServiceEnabled(false))
                check(settings.setScopedServiceApp("com.android.settings", false))
                ScopedServiceController.refresh()
                result.put("mode", mode)
            }
            result.put("passed", true)
            finish(0, Bundle().apply { putString("result", result.toString()) })
        } catch (error: Throwable) {
            result.put("passed", false).put("error", error.stackTraceToString())
            finish(1, Bundle().apply { putString("result", result.toString()) })
        }
    }
}
