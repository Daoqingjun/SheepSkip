package com.sheepskip.app.engine

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import com.sheepskip.app.data.*

/** Physical-result recording uses the existing ad-only statistics contract; never reads the screen. */
internal class RuleActionRecorder(
    private val context: Context,
    private val settings: Settings,
    private val store: Store,
    private val prompt: (String, SkipRecord) -> Unit,
) {
    private val splashRecords = SplashRecordMerger()
    private var lastToastShownAt = 0L

    fun hit(record: SkipRecord) { store.recordRuleHit(record) }

    fun skip(incoming: SkipRecord, showToast: Boolean) {
        if (!incoming.isAdSkip()) return
        val merged = splashRecords.merge(incoming)
        val record = merged.record
        if (!merged.isNew) {
            if (settings.recordEnabled) store.commitRecord(record, merge = true)
            val last = AppState.lastSkip.value
            if (last?.pkg == record.pkg && last.splashSession == record.splashSession) AppState.lastSkip.value = record
            RunLog.event("record.merged", "pkg" to record.pkg, "ruleId" to record.ruleId,
                "type" to record.category, "success" to true, "enabled" to settings.recordEnabled)
            return
        }
        val now = System.currentTimeMillis()
        val counts = settings.recordAdSkip(now)
        val tip = settings.toastText.trim()
        if (showToast && (settings.toastEnabled || settings.fluidCloudEnabled) && tip.isNotEmpty()) {
            if (lastToastShownAt > 0L && now - lastToastShownAt < 2_100L) {
                RunLog.event("feedback.suppressed", "pkg" to record.pkg, "ruleId" to record.ruleId,
                    "reason" to "toast_interval", "elapsedMs" to (now - lastToastShownAt))
            } else {
                lastToastShownAt = now
                if (settings.toastEnabled) prompt(tip, record)
                if (settings.fluidCloudEnabled) FluidCloudNotification.show(context, tip)
            }
        }
        AppState.todayCount.value = counts.today
        AppState.monthCount.value = counts.month
        AppState.totalCount.value = settings.totalCount
        com.sheepskip.app.KeepAliveService.refreshStats()
        AppState.lastSkip.value = record
        if (settings.recordEnabled) store.commitRecord(record, merge = false)
        RunLog.event("record.committed", "pkg" to record.pkg, "ruleId" to record.ruleId,
            "type" to record.category, "success" to true, "enabled" to settings.recordEnabled)
        if (incoming.shouldVibrateOnSkip(settings.vibrateEnabled)) runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= 31)
                context.getSystemService(android.os.VibratorManager::class.java).defaultVibrator
            else @Suppress("DEPRECATION") (context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator)
            if (Build.VERSION.SDK_INT >= 26) vibrator.vibrate(VibrationEffect.createOneShot(14,
                if (vibrator.hasAmplitudeControl()) 45 else VibrationEffect.DEFAULT_AMPLITUDE))
            else @Suppress("DEPRECATION") vibrator.vibrate(14)
        }
    }
}
