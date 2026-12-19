package com.sheepskip.app.data

import android.view.accessibility.AccessibilityEvent

/** Called on the bounded native node-reader, never the service/main/event lane. */
internal fun recordUserOperation(event: AccessibilityEvent, current: () -> Boolean = { true }) {
    val pkg = event.packageName?.toString().orEmpty()
    val window = event.windowId
    val node = runCatching { event.source }.getOrNull()
    if (node == null) {
        RunEvidence.record(pkg, window, 0, "operation", "target", "source_unavailable", source = "unknown")
        return
    }
    try {
        if (!current()) return
        if (node.isPassword || node.isEditable || node.packageName?.toString() != pkg || node.windowId != window) {
            RunEvidence.record(pkg, window, 0, "operation", "target", "sensitive_or_changed", source = "unknown")
            return
        }
        val key = node.hashCode()
        RunEvidence.record(pkg, window, key, "operation", "eventType", event.eventType)
        RunEvidence.record(pkg, window, key, "operation", "eventUptimeMs", event.eventTime)
        val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
        // No event.text or TYPE_VIEW_TEXT_CHANGED collection; provenance remains unknown (may be action echo).
        RunEvidence.record(pkg, window, key, "operation", "id", node.viewIdResourceName, source = "unknown")
        RunEvidence.record(pkg, window, key, "operation", "name", node.className, source = "unknown")
        RunEvidence.record(pkg, window, key, "operation", "text", node.text, source = "unknown")
        RunEvidence.record(pkg, window, key, "operation", "desc", node.contentDescription, source = "unknown")
        RunEvidence.record(pkg, window, key, "operation", "bounds", bounds.toShortString(), source = "unknown")
    } finally {
        @Suppress("DEPRECATION") node.recycle()
    }
}
