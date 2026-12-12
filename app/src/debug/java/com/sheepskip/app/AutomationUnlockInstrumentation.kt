package com.sheepskip.app

import android.app.Instrumentation
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import com.sheepskip.app.priv.AutomationConnection
import com.sheepskip.app.priv.AutomationRuntime
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import priv.kit.core.Privilege as BinderPrivilege

/** Emulator-only test; a separate host driver operates screen keys, never UiAutomation. */
class AutomationUnlockInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = JSONObject()
        try {
            check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk_gphone"))
            val context = targetContext
            val power = context.getSystemService(PowerManager::class.java)
            fun stage(name: String) { sendStatus(1, Bundle().apply { putString("stage", name) }) }
            fun await(name: String, condition: () -> Boolean) {
                val end = SystemClock.elapsedRealtime() + 20000
                while (!condition()) {
                    check(SystemClock.elapsedRealtime() < end) { "$name timeout: ${AutomationRuntime.status.value}" }
                    SystemClock.sleep(50)
                }
                result.put(name, true)
            }
            AutomationConnection.enableHiddenApiAccess()
            runBlocking { BinderPrivilege.connectReadyServer() }
            val ready = java.util.concurrent.CountDownLatch(1)
            AutomationRuntime.start(context) { ready.countDown() }
            check(ready.await(20, java.util.concurrent.TimeUnit.SECONDS))
            await("initial_matching") { AutomationRuntime.status.value.matching }
            repeat(3) { index ->
                stage("sleep_$index")
                await("sleep_$index") { !power.isInteractive && AutomationRuntime.status.value.message == "息屏待机" &&
                    !AutomationRuntime.status.value.matching }
                SystemClock.sleep(600)
                stage("wake_$index")
                await("wake_$index") { power.isInteractive && AutomationRuntime.status.value.matching }
            }
            // Simulate a missed unlock with a stale internal OFF state, without a second physical screen-on.
            val field = AutomationRuntime::class.java.getDeclaredField("session").apply { isAccessible = true }
            val session = checkNotNull(field.get(AutomationRuntime))
            session.javaClass.getDeclaredMethod("screenChanged", String::class.java).apply { isAccessible = true }
                .invoke(session, "screen_off")
            await("stale_off") { AutomationRuntime.status.value.message == "息屏待机" }
            AutomationRuntime.checkEvent(context, "activity_resume")
            await("resume_repairs_stale_off") { AutomationRuntime.status.value.matching }
            stage("finished")
            result.put("passed", true)
            finish(0, Bundle().apply { putString("result", result.toString()) })
        } catch (error: Throwable) {
            result.put("passed", false).put("error", error.stackTraceToString())
            finish(1, Bundle().apply { putString("result", result.toString()) })
        }
    }
}
