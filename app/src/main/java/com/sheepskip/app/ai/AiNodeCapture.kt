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

internal fun captureAiNodes(appId: String, activity: String?, root: AiCaptureNode,
    current: () -> Boolean, clock: () -> Long = System::nanoTime, maskEmptySearch: Boolean = false,
    maskSensitive: Boolean = false): AiSnapshot {
    val started = clock()
    val rows = arrayListOf<AiSnapshotNode>()
    var complete = true
    fun checkCurrent() {
        check(current()) { "采集已取消或页面已变化" }
        check(clock() - started <= 2_000_000_000L) { "节点采集超时" }
    }
    fun visit(node: AiCaptureNode, parent: Int, index: Int, depth: Int) {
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
        if (depth >= 64 || rows.size >= 600) { if (count > 0) complete = false; return }
        for (i in 0 until count) {
            checkCurrent()
            if (rows.size >= 600) { complete = false; break }
            val child = node.child(i)
            if (child == null) { complete = false; continue }
            try { visit(child, id, i, depth + 1) } finally { child.release() }
        }
    }
    try {
        visit(root, -1, 0, 0)
        checkCurrent()
        return AiSnapshot(appId, activity, rows.toList(), complete).also {
            it.validate()
            require(Json.encodeToString(AiSnapshot.serializer(), it).encodeToByteArray().size <= 2 * 1024 * 1024) { "快照超过2MiB" }
        }
    } finally { root.release() }
}
