package com.sheepskip.app

import android.content.Context
import android.provider.Settings

/** Retires SheepSkip's former volume-key shortcut without changing other assistive tools. */
object AccessibilityShortcut {
    private const val KEY_TARGET = "accessibility_shortcut_target_service"

    @Synchronized
    fun removeOwnedShortcut(context: Context, current: () -> Boolean = { true }): Boolean = runCatching {
        if (!current() || !SkipService.canWriteSecure(context)) return false
        val cr = context.contentResolver
        val existing = Settings.Secure.getString(cr, KEY_TARGET)
        val next = remainingTargets(existing, context.packageName)
        if (next == splitTargets(existing)) return true
        // Do not overwrite a newer system/user choice or touch the shortcut's global enabled flag.
        if (!current() || Settings.Secure.getString(cr, KEY_TARGET) != existing) return false
        val wrote = Settings.Secure.putString(cr, KEY_TARGET, next.joinToString(":"))
        val verified = wrote && splitTargets(Settings.Secure.getString(cr, KEY_TARGET)) == next
        KeepAliveDiagnostics.record(context, "volume_shortcut_removed", result = if (verified) "verified" else "failed")
        verified
    }.getOrDefault(false)

    internal fun remainingTargets(existing: String?, packageName: String): List<String> =
        splitTargets(existing).filterNot {
            it.substringBefore('/', "") == packageName && it.substringAfter('/').isNotBlank()
        }

    private fun splitTargets(value: String?): List<String> = value.orEmpty()
        .split(':')
        .map(String::trim)
        .filter { it.isNotEmpty() && it != "null" }
}
