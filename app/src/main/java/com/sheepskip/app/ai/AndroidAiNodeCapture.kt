package com.sheepskip.app.ai

import android.graphics.Rect
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import li.gkd.app.matching.query.getVid
import kotlinx.serialization.json.*

internal fun emptySearchInput(type: Int, showingHint: Boolean, hint: CharSequence?, text: () -> CharSequence?): Boolean {
    if (type != InputType.TYPE_NULL && (type and InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT) return false
    when (type and InputType.TYPE_MASK_VARIATION) {
        InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> return false
    }
    val value = text()
    return value.isNullOrEmpty() || (showingHint && hint != null && value.contentEquals(hint))
}

internal class AndroidAiCaptureNode(private val node: AccessibilityNodeInfo) : AiCaptureNode {
    override val childCount get() = node.childCount
    override val sensitive get() = node.isPassword || node.isEditable
    override fun emptySearchBounds(): JsonObject? {
        if (android.os.Build.VERSION.SDK_INT < 30 || node.isPassword || !node.isEditable || node.isFocused ||
            node.isAccessibilityFocused || node.childCount != 0) return null
        val hint = node.hintText
        val search = node.getVid()?.contains("search", ignoreCase = true) == true ||
            hint?.contains("搜索") == true || hint?.contains("search", ignoreCase = true) == true
        if (!search || !emptySearchInput(node.inputType, node.isShowingHintText, hint) { node.text }) return null
        val b = Rect().also(node::getBoundsInScreen)
        if (b.isEmpty) return null
        return buildJsonObject {
            put("left", b.left); put("top", b.top); put("right", b.right); put("bottom", b.bottom)
            put("width", b.width()); put("height", b.height())
        }
    }
    override fun maskedBounds(): JsonObject {
        val b = Rect().also(node::getBoundsInScreen)
        return buildJsonObject {
            put("left", b.left); put("top", b.top); put("right", b.right); put("bottom", b.bottom)
            put("width", b.width()); put("height", b.height())
        }
    }
    override fun attributes(index: Int, depth: Int): JsonObject {
        val bounds = Rect().also(node::getBoundsInScreen)
        fun text(value: CharSequence?): String? = value?.toString()?.also {
            require(it.length <= 4096) { "节点文字过长，未保存" }
        }
        val id = node.viewIdResourceName
        return buildJsonObject {
            put("id", id?.let(::JsonPrimitive) ?: JsonNull)
            put("vid", node.getVid()?.toString()?.let(::JsonPrimitive) ?: JsonNull)
            put("name", node.className?.toString()?.let(::JsonPrimitive) ?: JsonNull)
            put("text", text(node.text)?.let(::JsonPrimitive) ?: JsonNull)
            put("desc", text(node.contentDescription)?.let(::JsonPrimitive) ?: JsonNull)
            put("clickable", node.isClickable); put("longClickable", node.isLongClickable)
            put("focusable", node.isFocusable); put("checkable", node.isCheckable); put("checked", node.isChecked)
            put("editable", node.isEditable); put("enabled", node.isEnabled); put("visibleToUser", node.isVisibleToUser)
            put("left", bounds.left); put("top", bounds.top); put("right", bounds.right); put("bottom", bounds.bottom)
            put("width", bounds.width()); put("height", bounds.height())
        }
    }
    override fun child(index: Int): AiCaptureNode? = node.getChild(index)?.let(::AndroidAiCaptureNode)
    @Suppress("DEPRECATION")
    override fun release() { node.recycle() }
}
