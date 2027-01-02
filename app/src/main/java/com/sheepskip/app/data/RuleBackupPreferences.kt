package com.sheepskip.app.data

import kotlinx.serialization.json.*

/** Portable preferences only. Device authorizations, live sessions and derived caches stay on the device. */
internal object RuleBackupPreferences {
    private val ruleBooleans = setOf("fallback_enabled", "sub_enabled", "cat_ltt", "silent_mode")
    fun isSharedSet(key: String) = key in ruleSets
    private val ruleSets = setOf("disabled_types", "enabled_types", "paused_types", "disabled_rules",
        "whitelist_pkgs", "system_whitelist_excluded", "brand_adapt_on", "brand_adapt_off",
        "brand_adapt_off_v2", "custom_splash_labels", "text_fallback_excluded")
    private val groupPrefixes = listOf("disabled_groups_", "enabled_groups_", "aux_disabled_groups_",
        "aux_enabled_groups_", "groups_inited_")
    private val appPrefixes = listOf("app_touched_", "danmu_opt_in_667_", "app_")
    private val fullBooleans = setOf("apps_show_system", "apps_show_user", "apps_show_whitelist",
        "service_scope_show_system", "service_scope_show_user", "glass_blur",
        "record", "vibrate", "toast_enabled", "fluid_cloud_enabled", "foreground_service",
        "hide_from_recents", "run_log_enabled")
    private val fullStrings = setOf("apps_sort_order", "service_scope_sort_order", "theme_mode", "toast_text",
        "update_url", "skip_zone", "stat_date", "stat_month", "stat_week")
    private val fullInts = setOf("scan_interval", "scan_window_sec", "node_limit", "today_count", "total_count",
        "month_count", "week_count")
    private val appId = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)*")
    private val overlayPosition = Regex("(?:recording|diagnostics|snapshot|marking)_[xy]")

    fun exportOverlay(values: Map<String, *>): JsonObject = buildJsonObject {
        for ((key, value) in values) if (overlayPosition.matches(key) && value is Float && value in 0f..1f) put(key, value)
    }

    fun parseOverlay(raw: JsonElement?, issues: MutableList<String>): Map<String, Float> {
        if (raw == null) return emptyMap()
        if (raw !is JsonObject) { issues += "悬浮控件位置：应为对象"; return emptyMap() }
        return raw.mapNotNull { (key, value) ->
            val offset = (value as? JsonPrimitive)?.takeUnless { it.isString }?.floatOrNull
            if (overlayPosition.matches(key) && offset != null && offset in 0f..1f) key to offset
            else { issues += "悬浮控件位置 $key：格式有误"; null }
        }.toMap()
    }
    private enum class Kind { BOOLEAN, TEXT, INTEGER, SET }

    private fun appFor(key: String): String? = (groupPrefixes + appPrefixes).firstOrNull(key::startsWith)
        ?.let(key::removePrefix)?.takeIf { it.isEmpty() || appId.matches(it) }

    private fun kind(key: String, full: Boolean): Kind? = when {
        !full && key in setOf("sub_url", "sub_url_backup") -> Kind.TEXT
        full && key in fullBooleans -> Kind.BOOLEAN
        full && key in fullStrings -> Kind.TEXT
        full && key in fullInts -> Kind.INTEGER
        full && key == "week_partial" -> Kind.BOOLEAN
        full && key == "service_scope_apps" -> Kind.SET
        !full && key in ruleBooleans -> Kind.BOOLEAN
        !full && key in ruleSets -> Kind.SET
        !full && appFor(key) != null && groupPrefixes.any(key::startsWith) -> Kind.SET
        !full && appFor(key) != null && appPrefixes.any(key::startsWith) -> Kind.BOOLEAN
        else -> null
    }

    private val sharedGlobal = setOf("sub_url", "sub_url_backup", "sub_enabled", "cat_ltt",
        "custom_splash_labels", "fallback_enabled", "silent_mode")

    fun export(values: Map<String, *>, full: Boolean, packages: Set<String>?,
               localRuleKeys: Set<String> = emptySet()): JsonObject = buildJsonObject {
        if (packages?.isEmpty() == true) return@buildJsonObject
        val complete = values.toMutableMap()
        if (!full) {
            val groupApps = packages ?: values.keys.filter { groupPrefixes.any(it::startsWith) }.mapNotNull(::appFor).toSet()
            for (pkg in groupApps) for (prefix in groupPrefixes) complete.putIfAbsent(prefix + pkg, emptySet<String>())
            // An empty opposite set is meaningful when importing over old switch choices.
            ruleSets.filterNot { it == "custom_splash_labels" }.forEach { complete.putIfAbsent(it, emptySet<String>()) }
        }
        for ((key, value) in complete.toSortedMap()) {
            val kind = kind(key, full) ?: continue
            val pkg = appFor(key)
            if (pkg != null && packages != null && pkg !in packages) continue
            if (packages != null && key in sharedGlobal) continue
            when (kind) {
                Kind.BOOLEAN -> if (value is Boolean) put(key, value)
                Kind.TEXT -> if (value is String) put(key, value)
                Kind.INTEGER -> if (value is Int) put(key, value)
                Kind.SET -> if (value is Set<*>) {
                    val members = value.filterIsInstance<String>().filter {
                        packages == null || !isSharedSet(key) || inScope(key, it, packages, localRuleKeys)
                    }
                    put(key, JsonArray(members.sorted().map(::JsonPrimitive)))
                }
            }
        }
    }

    fun withinLocalScope(key: String, packages: Set<String>): Boolean =
        key !in sharedGlobal && (appFor(key)?.let { it in packages } ?: isSharedSet(key))

    fun inScope(key: String, value: String, packages: Set<String>, localRuleKeys: Set<String>): Boolean = when (key) {
        "disabled_rules" -> value in localRuleKeys
        "enabled_types", "disabled_types", "paused_types" -> value.substringBefore('|') in packages
        else -> value in packages
    }

    fun parse(value: JsonElement?, full: Boolean, issues: MutableList<String>): Map<String, Any> {
        if (value == null) return emptyMap()
        if (value !is JsonObject) {
            issues += "${if (full) "应用设置" else "规则开关"}：应为对象"
            return emptyMap()
        }
        return buildMap {
            for ((key, entry) in value) {
                val scalar = entry as? JsonPrimitive
                val before = issues.size
                val checked = when (kind(key, full)) {
                    Kind.BOOLEAN -> scalar?.takeUnless { it.isString }?.booleanOrNull
                    Kind.TEXT -> scalar?.takeIf { it.isString }?.content?.takeIf { validText(key, it) }
                    Kind.INTEGER -> scalar?.takeUnless { it.isString }?.intOrNull?.takeIf { validInt(key, it) }
                    Kind.SET -> (entry as? JsonArray)?.let { members ->
                        val good = members.mapIndexedNotNull { index, member ->
                            (member as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { validMember(key, it) }
                                ?: run { issues += "$key 第 ${index + 1} 项：值格式有误"; null }
                        }
                        // A damaged member must not erase the receiving device's previous setting.
                        if (good.size == members.size) good.toSet()
                        else if (good.isNotEmpty()) PartialSet(good.toSet()) else null
                    }
                    null -> null
                }
                if (checked != null) put(key, checked)
                else if (issues.size == before) issues += "$key：选项未知或值格式有误"
            }
        }
    }

    data class PartialSet(val values: Set<String>)

    private fun validMember(key: String, value: String): Boolean {
        if (value.isBlank()) return false
        return when (key) {
            "disabled_rules", "disabled_types", "enabled_types", "paused_types" -> {
                val pkg = value.substringBefore('|')
                (appId.matches(pkg) || key == "disabled_rules" && pkg.isEmpty()) && value.substringAfter('|', "").isNotBlank()
            }
            "whitelist_pkgs", "system_whitelist_excluded", "brand_adapt_on", "brand_adapt_off", "brand_adapt_off_v2",
            "text_fallback_excluded", "service_scope_apps" -> appId.matches(value)
            else -> true
        }
    }

    private fun validInt(key: String, value: Int): Boolean = when (key) {
        "node_limit" -> value in setOf(100, 200, 300, 500, 600)
        "scan_window_sec" -> value in Settings.SCAN_WINDOW_MIN..Settings.SCAN_WINDOW_MAX
        "scan_interval" -> value in 0..1_000
        else -> value >= 0
    }

    private fun validText(key: String, value: String): Boolean = when (key) {
        "theme_mode" -> value in setOf("system", "light", "dark")
        "apps_sort_order", "service_scope_sort_order" -> value in setOf("NAME", "RECENT_INSTALL", "RECENT_SKIP", "ENABLED_FIRST")
        "skip_zone" -> value in setOf("auto", "tr", "br", "bl", "tl")
        "sub_url", "sub_url_backup", "update_url" -> value.isBlank() ||
            runCatching { java.net.URI(value).let { it.scheme in setOf("http", "https") && it.host != null } }.getOrDefault(false)
        else -> true
    }
}
