package com.sheepskip.app.data

import android.content.Context
import com.sheepskip.app.engine.GkdRuleDocument
import com.sheepskip.app.engine.SubscriptionClient
import kotlinx.serialization.json.*

/** A backup of the rule definitions themselves, in their original source namespaces. */
internal object BackupRuleSources {
    private val auxKey = Regex("(?:seed|user)-[0-9]{1,10}")
    private val builtins = setOf("gkd.json5", "rules_brand.json", "rules_features.json5")
    private val bundledAux = Regex("auxiliary/[0-9]+\\.json5")
    data class Source(val slot: String, val text: String, val id: Long, val version: Int)
    data class Configs(val values: JsonArray, val partial: Boolean)

    fun build(context: Context, configs: JsonArray): JsonObject = buildJsonObject {
        val active = SubscriptionClient.subFile(context)
        for (name in builtins + context.assets.list("auxiliary").orEmpty().map { "auxiliary/$it" }.filter(bundledAux::matches)) {
            put("builtin:$name", context.assets.open(name).bufferedReader().use { it.readText() })
        }
        if (active.isFile) put("main", active.readText())
        for ((id, file) in SubscriptionClient.historyFiles(active)) put("history:$id", file.readText())
        for (config in configs) {
            val key = config.jsonObject.getValue("key").jsonPrimitive.content
            if (!auxKey.matches(key)) continue
            val file = SubscriptionClient.auxFile(context, key)
            if (file.isFile) put("aux:$key", file.readText())
        }
    }

    fun configs(raw: JsonElement?, issues: MutableList<String>): Configs? {
        if (raw == null) return null
        if (raw !is JsonArray) {
            issues += "辅助订阅源：应为数组"
            return null
        }
        val seen = hashSetOf<String>()
        val accepted = raw.mapIndexedNotNull { index, entry ->
            val obj = entry as? JsonObject
            val key = (obj?.get("key") as? JsonPrimitive)?.takeIf { it.isString }?.content
            val strings = setOf("key", "name", "primaryUrl", "cacheFile", "license", "attribution", "detachedUrlHash")
            val booleans = setOf("builtin", "enabled", "addressChanged")
            if (obj == null || key == null || !auxKey.matches(key) || key == "seed-5506" || key in seen ||
                strings.any { (obj[it] as? JsonPrimitive)?.isString != true } ||
                booleans.any { (obj[it] as? JsonPrimitive)?.takeUnless { p -> p.isString }?.booleanOrNull == null } ||
                (obj["expectedId"] as? JsonPrimitive)?.longOrNull == null ||
                (obj["expectedVersion"] as? JsonPrimitive)?.intOrNull == null ||
                (obj["mirrorUrls"] as? JsonArray)?.all { (it as? JsonPrimitive)?.isString == true } != true ||
                obj["migratedEndpoint"]?.let { it != JsonNull && (it as? JsonPrimitive)?.isString != true } == true) {
                issues += "辅助订阅源 ${key ?: "第 ${index + 1} 项"}：配置无效或重复"
                null
            } else {
                seen.add(key)
                obj
            }
        }
        return Configs(JsonArray(accepted), accepted.size != raw.size)
    }

    fun parse(raw: JsonElement?, issues: MutableList<String>): List<Source> {
        if (raw == null) return emptyList()
        if (raw !is JsonObject) {
            issues += "规则来源：应为对象"
            return emptyList()
        }
        return raw.mapNotNull { (slot, content) ->
            if (slot.startsWith("builtin:")) {
                val asset = slot.removePrefix("builtin:")
                // The installed APK owns its built-in rules. These copies are part of the export for inspection.
                if (asset !in builtins && !bundledAux.matches(asset) ||
                    (content as? JsonPrimitive)?.takeIf { it.isString }?.content?.let {
                        runCatching { GkdRuleDocument.isNative(GkdRuleDocument.parse(it)) }.getOrDefault(false)
                    } != true) issues += "$slot：内置规则副本格式有误"
                return@mapNotNull null
            }
            runCatching {
                require(slot == "main" || slot.startsWith("history:") && slot.removePrefix("history:").toLongOrNull() != null ||
                    slot.startsWith("aux:") && auxKey.matches(slot.removePrefix("aux:"))) { "未知规则来源" }
                val text = (content as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("规则原文应为字符串")
                val root = GkdRuleDocument.parse(text)
                val before = issues.size
                val checked = GkdRuleDocument.checkImport(root, issues, slot)
                val sub = checked.subscription
                require(checked.models.isNotEmpty()) { "没有可导入的规则" }
                require(!slot.startsWith("history:") || slot.removePrefix("history:").toLong() == sub.id) { "订阅身份与来源不符" }
                Source(slot, if (issues.size == before) text else checked.document.toString(), sub.id, sub.version)
            }.onFailure { issues += "$slot：${it.message.orEmpty().take(180)}" }.getOrNull()
        }
    }

    fun restore(context: Context, settings: Settings, source: Source): Boolean {
        val active = SubscriptionClient.subFile(context)
        val (slot, text, id, version) = source
        if (slot == "main") {
            val bundled = SubscriptionClient.bundledIdentity(context)
            if (!SubscriptionClient.canOverrideBundled(SubscriptionClient.Identity(id, version), bundled)) return false
            val saved = SubscriptionClient.commitMain(active, text, bundled)
            return saved.ok && saved.id == id && saved.version == version
        }
        val target = if (slot.startsWith("history:")) SubscriptionClient.historyFile(active, id) else {
            val key = slot.removePrefix("aux:")
            val config = settings.backupAuxSources().firstOrNull {
                it.jsonObject.getValue("key").jsonPrimitive.content == key
            }?.jsonObject ?: error("缺少此辅助订阅的配置")
            val expected = config.getValue("expectedId").jsonPrimitive.long
            require(expected == 0L || expected == id) { "订阅身份与配置不符" }
            SubscriptionClient.auxFile(context, key)
        }
        return SubscriptionClient.restoreBackupSource(target, text, id, version)
    }
}
