package com.sheepskip.app.engine

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import li.gkd.app.matching.query.MatchNodeReader

/** Bounded display-geometry reads on an isolated node copy, never on the UI thread. */
@Suppress("DEPRECATION")
internal object InAppAdTargetReader : InAppAdActionSafety.Tree<AccessibilityNodeInfo> {
    override fun part(node: AccessibilityNodeInfo): InAppAdActionSafety.Part {
        val screen = Rect().also(node::getBoundsInScreen)
        val parent = Rect().also(node::getBoundsInParent)
        val window = if (Build.VERSION.SDK_INT >= 34) Rect().also(node::getBoundsInWindow) else null
        return InAppAdActionSafety.Part("${node.windowId}:${node.hashCode()}",
            InAppAdActionSafety.Box(screen.left, screen.top, screen.right, screen.bottom),
            parent.right.toLong() - parent.left, parent.bottom.toLong() - parent.top,
            id = node.viewIdResourceName.orEmpty(), visible = node.isVisibleToUser, enabled = node.isEnabled,
            clickable = node.isClickable, order = node.drawingOrder, scrollable = node.isScrollable,
            appId = node.packageName?.toString().orEmpty(), className = node.className?.toString().orEmpty(),
            windowBox = window?.takeUnless { it.isEmpty }?.let {
                InAppAdActionSafety.Box(it.left, it.top, it.right, it.bottom) })
    }
    override fun parent(node: AccessibilityNodeInfo) = node.parent
    override fun count(node: AccessibilityNodeInfo) = node.childCount
    override fun child(node: AccessibilityNodeInfo, index: Int) = node.getChild(index)
    override fun same(a: AccessibilityNodeInfo, b: AccessibilityNodeInfo) = a == b
    override fun release(node: AccessibilityNodeInfo) { node.recycle() }

    data class Checked(val decision: InAppAdActionSafety.Decision, val target: AccessibilityNodeInfo)

    fun inspect(flow: InAppAdActionSafety.Flow, node: AccessibilityNodeInfo, screen: InAppAdActionSafety.Box,
        root: AccessibilityNodeInfo?, reader: MatchNodeReader, timeout: Long): Checked {
        // A timed-out Binder read may finish later: never refresh a shared query/source node.
        val target = AccessibilityNodeInfo.obtain(node)
        val windowId = node.windowId
        val packageName = node.packageName
        val decision = reader.read(timeout, block = {
            when {
                !target.refresh() -> InAppAdActionSafety.Decision("ad_target_stale")
                target.windowId != windowId || target.packageName != packageName ||
                    root != null && (root.windowId != windowId || root.packageName != packageName) ->
                    InAppAdActionSafety.Decision("ad_root_unavailable", detail = "window_or_package")
                else -> InAppAdActionSafety.inspect(flow, target, screen, this)
            }
        })
        return Checked(decision, target)
    }
}
