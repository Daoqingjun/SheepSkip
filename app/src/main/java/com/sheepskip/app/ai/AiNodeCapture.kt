package com.sheepskip.app.ai

import kotlinx.serialization.json.*

/** Bounded one-shot traversal; platform handles never escape this call. */
internal interface AiCaptureNode {
    val childCount: Int
    val sensitive: Boolean
    // Only a verified empty search leaf may supply bounds instead of its attributes.
    fun emptySearchBounds(): JsonObject? = null
    fun maskedBounds(): JsonObject? = null
    fun attributes(index: Int, depth: Int): JsonObject
    fun child(index: Int): AiCaptureNode?
    fun release()
}

internal const val SNAPSHOT_NODES = 5_000
private const val MAX_DIRECT_CHILDREN = 512
internal const val EXTRA_WINDOW_NODES = SNAPSHOT_NODES + 1_800

internal fun captureAiNodes(appId: String, activity: String?, root: AiCaptureNode,
    current: () -> Boolean, clock: () -> Long = System::nanoTime, maskEmptySearch: Boolean = false,
    maskSensitive: Boolean = false, remainingNodes: Int = SNAPSHOT_NODES): AiSnapshot {
    val maxNodes = minOf(SNAPSHOT_NODES, remainingNodes)
    val started = clock()
    val rows = arrayListOf<AiSnapshotNode>()
    var complete = true
    fun checkCurrent() {
        check(current()) { "采集已取消或页面已变化" }
        check(clock() - started <= 2_000_000_000L) { "节点采集超时" }
    }
    // The active path owns the live handles. Do not recurse on application-provided depth.
    class Frame(val node: AiCaptureNode, val id: Int, var count: Int = 0, var next: Int = 0)
    val path = ArrayDeque<Frame>()
    fun visit(node: AiCaptureNode, parent: Int, index: Int, depth: Int) {
        val frame = Frame(node, rows.size)
        path.addLast(frame)
        checkCurrent()
        val id = rows.size
        val sensitive = node.sensitive
        val count = if (sensitive && maskSensitive) 0 else node.childCount
        require(count >= 0)
        val attributes = if (sensitive) {
            val bounds = if (maskSensitive) node.maskedBounds()
                else if (maskEmptySearch && count == 0) node.emptySearchBounds() else null
            requireNotNull(bounds) { "页面包含密码或可编辑控件，未保存节点" }
            buildJsonObject {
                for (key in listOf("left", "top", "right", "bottom", "width", "height")) {
                    put(key, bounds.getValue(key).jsonPrimitive.int)
                }
                put("editable", true); put("enabled", false); put("visibleToUser", false)
            }
        } else node.attributes(index, depth)
        rows.add(AiSnapshotNode(id, parent, JsonObject(attributes + buildJsonObject {
            put("childCount", count); put("index", index); put("depth", depth)
        })))
        // Keep the reported count for replay, but never claim a clipped branch is complete.
        frame.count = minOf(count, MAX_DIRECT_CHILDREN)
        if (frame.count < count) complete = false
    }
    try {
        visit(root, -1, 0, 0)
        while (path.isNotEmpty()) {
            val parent = path.last()
            if (parent.next == parent.count) {
                path.removeLast().node.release()
                continue
            }
            if (rows.size >= maxNodes) { complete = false; break }
            checkCurrent()
            val index = parent.next++
            val child = parent.node.child(index)
            if (child == null) { complete = false; continue }
            visit(child, parent.id, index, path.size)
        }
        checkCurrent()
    } finally {
        while (path.isNotEmpty()) path.removeLast().node.release()
    }
    return AiSnapshot(appId, activity, rows, complete).also { it.validate() }
}
