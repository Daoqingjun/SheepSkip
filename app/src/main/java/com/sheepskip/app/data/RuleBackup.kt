package com.sheepskip.app.data

import android.content.Context
import com.sheepskip.app.engine.ActionKind
import com.sheepskip.app.engine.GkdRuleDocument
import com.sheepskip.app.engine.LttNativeImport
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.io.File
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import com.sheepskip.app.engine.Rule
import com.sheepskip.app.engine.RuleCategory
import com.sheepskip.app.engine.RuleRepository
import com.sheepskip.app.engine.RuleSource
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** User-selected rule exports and portable data backup via the Storage Access Framework. */
internal object RuleBackup {
    enum class Scope(val title: String, val mime: String = "application/json", val extension: String = "json") {
        LOCAL("导出本地规则"), ALL("导出所有规则"), FULL("导出全部数据", "application/zip", "zip")
    }

    const val FILE_VERSION = 3
    private const val RULES_ENTRY = "rules.json"
    private const val SETTINGS_ENTRY = "settings.json"
    private const val MAX_DOCUMENT_BYTES = 64 * 1024 * 1024

    /** TXT/JSON share the same content parser; only an explicit BOM selects UTF-16. */
    internal fun decodeDocument(bytes: ByteArray): String {
        val charset = when {
            bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> Charsets.UTF_16LE
            bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> Charsets.UTF_16BE
            else -> Charsets.UTF_8
        }
        return charset.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            .removePrefix("\uFEFF").also { require(it.isNotBlank()) { "规则文档为空" } }
    }

    internal fun knownPackages(snapshot: RuleRepository.NativeSnapshot): Set<String> = buildSet {
        val subscriptions = snapshot.sources.map { it.subscription } +
            listOfNotNull(snapshot.brand?.subscription, snapshot.local?.subscription)
        for (subscription in subscriptions) {
            subscription.apps.mapTo(this) { it.id }
            for (group in subscription.globalGroups) {
                group.apps.orEmpty().mapTo(this) { it.id }
                for (rule in group.rules) rule.apps.orEmpty().mapTo(this) { it.id }
            }
        }
        snapshot.models.mapTo(this) { it.pkg }
        remove("")
    }

    /** Called on IO dispatcher. The backup stores definitions and portable preferences only. */
    fun writeDocument(context: Context, uri: android.net.Uri, nativeRulesText: String, settings: Settings, scope: Scope): String {
        val native = GkdRuleDocument.load(GkdRuleDocument.parse(nativeRulesText))
        val packages = native.models.mapTo(hashSetOf()) { it.pkg }
        val configs = if (scope == Scope.LOCAL) null else settings.backupAuxSources()
        val rules = buildJsonObject {
            put("app", "sheepskip")
            put("formatVersion", FILE_VERSION)
            put("exportedAt", System.currentTimeMillis())
            put("scope", scope.name)
            put("rules", native.document)
            put("switches", settings.backupPreferences(full = false, packages = packages.takeIf { scope == Scope.LOCAL },
                localRuleKeys = native.models.mapTo(hashSetOf()) { "${it.pkg}|${it.id}" }))
            if (configs != null) {
                put("auxSources", configs)
                put("sourceRules", BackupRuleSources.build(context, configs))
            }
        }
        val output = context.contentResolver.openOutputStream(uri, "wt")
            ?: throw IOException("无法打开目标文档")
        output.use { stream ->
            if (scope == Scope.FULL) ZipOutputStream(stream.buffered()).use { zip ->
                writeEntry(zip, RULES_ENTRY, rules)
                writeEntry(zip, SETTINGS_ENTRY, buildJsonObject {
                    put("app", "sheepskip")
                    put("formatVersion", FILE_VERSION)
                    put("preferences", settings.backupPreferences(full = true))
                    put("overlayPositions", RuleBackupPreferences.exportOverlay(
                        context.getSharedPreferences("overlay_positions", Context.MODE_PRIVATE).all))
                })
            } else stream.write(rules.toString().toByteArray(Charsets.UTF_8))
        }
        val summary = when (scope) {
            Scope.LOCAL -> "导出成功，已保存 ${native.models.distinctBy { it.pkg to it.id }.size} 条本地规则及开关"
            Scope.ALL -> "导出成功，已保存所有规则及开关"
            Scope.FULL -> "导出成功，已保存全部规则和应用设置"
        }
        return summary
    }

    private fun writeEntry(zip: ZipOutputStream, name: String, value: JsonObject) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(value.toString().toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    data class Input(val rules: String?, val settings: String? = null, val issues: List<String> = emptyList())

    fun readDocument(context: Context, uri: android.net.Uri): Input {
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("无法打开规则文档")
        return input.buffered().use { readInput(it, context.cacheDir) }
    }

    internal fun readInput(input: InputStream, tempDirectory: File? = null): Input {
        val stream = if (input.markSupported()) input else input.buffered()
        stream.mark(4)
        val zipSignature = stream.read() == 'P'.code && stream.read() == 'K'.code
        stream.reset()
        if (!zipSignature) return Input(decodeDocument(readLimited(stream, MAX_DOCUMENT_BYTES)))
        var rules: String? = null
        var settings: String? = null
        var remaining = MAX_DOCUMENT_BYTES
        val issues = mutableListOf<String>()
        val seen = hashSetOf<String>()
        val temp = File.createTempFile("sheepskip-import-", ".zip", tempDirectory)
        try {
            temp.outputStream().use { copyLimited(stream, it, MAX_DOCUMENT_BYTES) }
            ZipFile(temp).use { zip ->
                for (entry in zip.entries()) {
                    if (entry.name !in setOf(RULES_ENTRY, SETTINGS_ENTRY) || entry.isDirectory) continue
                    if (!seen.add(entry.name)) {
                        issues += "${entry.name}：备份条目重复"
                        continue
                    }
                    runCatching {
                        require(entry.size in 0..remaining.toLong()) { "备份条目超过可读取大小" }
                        val bytes = zip.getInputStream(entry).use { readLimited(it, remaining) }
                        remaining -= bytes.size
                        require(CRC32().apply { update(bytes) }.value == entry.crc) { "备份条目校验失败" }
                        decodeDocument(bytes)
                    }.onSuccess {
                        if (entry.name == RULES_ENTRY) rules = it else settings = it
                    }.onFailure { issues += "${entry.name}：${it.message ?: "无法读取此条目"}" }
                }
            }
        } finally {
            temp.delete()
        }
        require(seen.isNotEmpty()) { issues.firstOrNull() ?: "ZIP 内没有羊跳跳备份数据" }
        for (missing in setOf(RULES_ENTRY, SETTINGS_ENTRY) - seen) issues += "$missing：备份中缺少此条目"
        return Input(rules, settings, issues)
    }

    private fun readLimited(input: InputStream, limit: Int): ByteArray = ByteArrayOutputStream().let {
        copyLimited(input, it, limit)
        it.toByteArray()
    }

    private fun copyLimited(input: InputStream, output: OutputStream, limit: Int) {
        val buffer = ByteArray(8192)
        var remaining = limit
        while (true) {
            val count = input.read(buffer)
            if (count == -1) return
            if (count > remaining) throw IOException("备份超过可读取大小")
            output.write(buffer, 0, count)
            remaining -= count
        }
    }

    fun suggestedFileName(scope: Scope): String {
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
        return "羊跳跳-${scope.title.removePrefix("导出")}-$ts.${scope.extension}"
    }

    fun parseBackup(input: Input, knownPackages: Set<String>): Parsed {
        val issues = input.issues.toMutableList()
        val zip = input.settings != null || input.issues.isNotEmpty()
        val parsed = input.rules?.let { text ->
            runCatching { parseRulesDocument(text, knownPackages) }.getOrElse {
                if (!zip) throw it
                issues += "rules.json：${it.message.orEmpty().take(180)}"
                null
            }
        } ?: Parsed(sourceLabel = "羊跳跳完整备份")
        val settings = input.settings?.let { raw ->
            runCatching {
                val root = GkdRuleDocument.parse(raw)
                require(checkVersion(root) == FILE_VERSION && root.containsKey("preferences")) { "设置备份格式有误" }
                RuleBackupPreferences.parse(root["preferences"], full = true, issues) to
                    RuleBackupPreferences.parseOverlay(root["overlayPositions"], issues)
            }.onFailure { issues += "settings.json：${it.message.orEmpty().take(180)}" }.getOrNull()
        }
        return parsed.copy(appSettings = parsed.appSettings + settings?.first.orEmpty(),
            overlayPositions = settings?.second.orEmpty(), issues = parsed.issues + issues)
    }

    private fun checkVersion(json: JsonObject): Int {
        val version = json["formatVersion"]?.jsonPrimitive?.int ?: 1
        require((json["app"] as? JsonPrimitive)?.content == "sheepskip" && version in 1..FILE_VERSION) {
            "不支持的规则或备份格式"
        }
        return version
    }

    private fun parseRulesDocument(text: String, knownPackages: Set<String>): Parsed {
        val content = text.removePrefix("\uFEFF")
        val json = runCatching { GkdRuleDocument.parse(content) }.getOrNull()
        if (json == null || (!GkdRuleDocument.isNative(json) && (json["app"] as? JsonPrimitive)?.content != "sheepskip")) {
            val result = LttNativeImport.parse(content, knownPackages)
            val models = GkdRuleDocument.load(result.document).models.distinctBy { it.pkg to it.id }
            return Parsed(models, result.document.toString(), sourceLabel = "李跳跳规则库",
                issues = result.issues, notices = result.notices)
        }
        val direct = GkdRuleDocument.isNative(json)
        val version = if (direct) FILE_VERSION else checkVersion(json)
        val scope = if (!direct && version == FILE_VERSION) {
            Scope.entries.firstOrNull { it.name == (json["scope"] as? JsonPrimitive)?.content }
                ?: error("备份范围有误")
        } else null
        val issues = mutableListOf<String>()
        val damaged = mutableSetOf<Pair<String, Int>>()
        val document = runCatching {
            when {
                direct -> GkdRuleDocument.checkImport(json, issues, "GKD 规则库", damaged)
                "rules" in json -> {
                    val entry = json.getValue("rules")
                    val rules = if (entry is JsonPrimitive && entry.isString) GkdRuleDocument.parse(entry.content)
                        else entry as? JsonObject ?: error("规则数据应为对象")
                    GkdRuleDocument.checkImport(rules, issues, "本地规则", damaged)
                }
                version < FILE_VERSION -> {
                    val legacy = listOf("learnedRules", "userRules").flatMap { key ->
                        val entry = json[key]
                        when (entry) {
                            null -> emptyList()
                            is JsonArray -> parseRules(JSONArray(entry.toString()), issues, key)
                            else -> { issues += "$key：应为数组"; emptyList() }
                        }
                    }.distinctBy { it.pkg to it.id }
                    GkdRuleDocument.load(runCatching { GkdRuleDocument.fromModels(legacy) }.getOrElse {
                        val valid = legacy.filter { rule ->
                            runCatching { GkdRuleDocument.fromModels(listOf(rule)) }.onFailure {
                                issues += "${rule.pkg} / ${rule.id}：${it.message.orEmpty().take(180)}"
                            }.isSuccess
                        }
                        GkdRuleDocument.fromModels(valid)
                    })
                }
                else -> error("备份中缺少规则数据")
            }
        }.onFailure { issues += "规则数据：${it.message.orEmpty().take(180)}" }.getOrNull()
        val models = document?.models.orEmpty().distinctBy { it.pkg to it.id }
        val packages = models.mapTo(hashSetOf()) { it.pkg }
        return Parsed(
            models = models,
            nativeRulesText = document?.document?.toString(),
            switches = if (version < FILE_VERSION) {
                val ltt = (json["settings"] as? JsonObject)?.get("lttEnabled")
                RuleBackupPreferences.parse(ltt?.let { JsonObject(mapOf("cat_ltt" to it)) }, full = false, issues)
            } else RuleBackupPreferences.parse(json["switches"], full = false, issues).filterKeys { key ->
                scope != Scope.LOCAL || packages.isNotEmpty() && RuleBackupPreferences.withinLocalScope(key, packages)
            },
            appSettings = if (version < FILE_VERSION) parseLegacySettings(json["settings"], issues) else emptyMap(),
            disabledTypes = if (version < FILE_VERSION) legacyTypeKeys(json["disabledTypes"], "已关闭分类", issues) else emptySet(),
            enabledTypes = if (version < FILE_VERSION) legacyTypeKeys(json["enabledTypes"], "已开启分类", issues) else emptySet(),
            sources = BackupRuleSources.parse(json["sourceRules"], issues),
            auxSources = BackupRuleSources.configs(json["auxSources"], issues),
            damagedGroups = damaged,
            localScope = scope == Scope.LOCAL,
            sourceLabel = if (direct) "GKD 规则库" else when (scope) {
                Scope.LOCAL -> "羊跳跳本地规则"
                Scope.ALL -> "羊跳跳所有规则"
                Scope.FULL -> "羊跳跳完整备份"
                null -> "羊跳跳旧版备份"
            },
            issues = issues,
        )
    }

    data class Parsed(
        val models: List<Rule> = emptyList(),
        val nativeRulesText: String? = null,
        val switches: Map<String, Any> = emptyMap(),
        val appSettings: Map<String, Any> = emptyMap(),
        val overlayPositions: Map<String, Float> = emptyMap(),
        val disabledTypes: Set<String> = emptySet(),
        val enabledTypes: Set<String> = emptySet(),
        val sources: List<BackupRuleSources.Source> = emptyList(),
        val auxSources: BackupRuleSources.Configs? = null,
        val damagedGroups: Set<Pair<String, Int>> = emptySet(),
        val localScope: Boolean = false,
        val sourceLabel: String,
        val issues: List<String> = emptyList(),
        val notices: List<String> = emptyList(),
    ) {
        val hasData get() = models.isNotEmpty() || switches.isNotEmpty() || appSettings.isNotEmpty() || overlayPositions.isNotEmpty() ||
            disabledTypes.isNotEmpty() || enabledTypes.isNotEmpty() || sources.isNotEmpty() ||
            auxSources?.let { !it.partial || it.values.isNotEmpty() } == true
    }

    private fun legacyTypeKeys(raw: JsonElement?, label: String, issues: MutableList<String>): Set<String> {
        if (raw == null) return emptySet()
        if (raw !is JsonArray) { issues += "$label：应为数组"; return emptySet() }
        return raw.mapIndexedNotNull { index, item ->
            (item as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?.takeIf { it.substringBefore('|').isNotBlank() && it.substringAfter('|', "").isNotBlank() }
                ?: run { issues += "$label / 第 ${index + 1} 项：分类标识无效"; null }
        }.toSet()
    }

    private fun parseLegacySettings(raw: JsonElement?, issues: MutableList<String>): Map<String, Any> {
        if (raw == null) return emptyMap()
        if (raw !is JsonObject) { issues += "旧版应用设置：应为对象"; return emptyMap() }
        val appKeys = mapOf("recordEnabled" to "record", "vibrateEnabled" to "vibrate", "toastEnabled" to "toast_enabled",
            "fluidCloudEnabled" to "fluid_cloud_enabled", "toastText" to "toast_text", "themeMode" to "theme_mode")
        val migrated = raw.mapNotNull { (old, value) -> appKeys[old]?.let { it to value } }.toMap()
        return RuleBackupPreferences.parse(JsonObject(migrated), full = true, issues)
    }

    private fun parseRules(arr: JSONArray, issues: MutableList<String>, label: String): List<Rule> =
        (0 until arr.length()).mapNotNull { i ->
            runCatching { parseLegacyRule(arr.getJSONObject(i), i) }
                .onFailure { issues += "$label / 第 ${i + 1} 条：${it.message.orEmpty().take(180)}" }.getOrNull()
        }

    private fun parseLegacyRule(o: JSONObject, i: Int): Rule {
            val rule = Rule(
                id = o.optString("id", "imported:$i:${System.currentTimeMillis()}"),
                source = runCatching { RuleSource.valueOf(o.optString("src", "LEARNED")) }
                    .getOrDefault(RuleSource.LEARNED),
                category = runCatching { RuleCategory.valueOf(o.optString("cat", "POPUP")) }
                    .getOrDefault(RuleCategory.POPUP),
                pkg = o.getString("pkg"),
                matchSelector = o.optString("m"),
                skipType = o.optString("ty"),
                activityIds = o.optJSONArray("a")?.let { a -> List(a.length()) { a.getString(it) } },
                excludeSelector = o.optString("x").ifEmpty { null },
                actionKind = runCatching { ActionKind.valueOf(o.optString("ak", "CLICK")) }
                    .getOrDefault(ActionKind.CLICK),
                actionSelector = o.optString("asel").ifEmpty { null },
                gestureBounds = if (o.has("gb")) {
                    val b = o.getJSONArray("gb")
                    IntArray(b.length()) { b.getInt(it) }
                } else null,
                coordPoint = o.optJSONArray("pt")?.let { a ->
                    if (a.length() < 2) null else {
                        val fx = a.optDouble(0, Double.NaN).toFloat()
                        val fy = a.optDouble(1, Double.NaN).toFloat()
                        if (fx in 0f..1f && fy in 0f..1f) fx to fy else null
                    }
                },
                edge = o.optString("edge").ifEmpty { null },
                dxDp = if (o.has("dx")) o.optDouble("dx", 0.0).toFloat() else null,
                dyDp = if (o.has("dy")) o.optDouble("dy", 0.0).toFloat() else null,
                key = if (o.has("k")) o.optInt("k") else null,
                preKeys = o.optJSONArray("p")?.let { a -> List(a.length()) { a.getInt(it) } }
                    ?: emptyList(),
                matchTimeMs = o.optLong("t", 0L),
                actionMax = o.optInt("n", 0),
                actionCdS = o.optInt("cd", 0),
                nativeActionCdMs = if (o.has("cd")) o.getLong("cd") * 1000L else null,
                nativeActionMaximum = if (o.has("n")) o.getInt("n") else null,
                groupName = o.optString("g"),
                clickTimes = o.optInt("times", 1),
                forceClick = o.optBoolean("force", false),
                note = o.optString("note"),
                appName = o.optString("appName")
            )
            /*
             * 坐标类规则 (开屏固化) 没有选择器, 只有落点, 不能按「选择器为空」丢掉。
             *
             * 判据必须覆盖全部三种落点写法：gb（旧绝对像素）、pt（相对坐标）、
             * edge+dx+dy（锚点 dp）。原来只认 gb，于是新版规则导出→导入必丢。
             */
            val pointRule = rule.actionKind == ActionKind.GESTURE &&
                (rule.gestureBounds != null || rule.coordPoint != null || rule.edge != null)
            require(rule.matchSelector.isNotBlank() || pointRule) { "旧备份第 ${i + 1} 条规则缺少匹配条件" }
            rule.compile()
            require(rule.valid) { "旧备份规则无效：${rule.id}" }
            return rule
    }

    data class Imported(val rules: Int, val settings: Int, val sources: Int, val issues: List<String>,
                        val notices: List<String>) {
        val hasData get() = rules + settings + sources > 0
        val message get() = if (hasData) "导入成功 · 本地规则 $rules 条 · 设置 $settings 项 · 订阅 $sources 份"
            else "未导入任何数据"
    }

    fun applyBackup(context: Context, parsed: Parsed, settings: Settings, store: Store, repo: RuleRepository): Imported {
        val issues = parsed.issues.toMutableList()
        val notices = parsed.notices.toMutableList()
        fun <T> restore(label: String, action: () -> T): T? = runCatching(action)
            .onFailure { issues += "$label：${it.message.orEmpty().take(180)}" }.getOrNull()
        val rules = if (parsed.models.isEmpty()) 0 else restore("本地规则") {
            store.importNativeRules(checkNotNull(parsed.nativeRulesText), parsed.damagedGroups, issues)
        } ?: 0
        var savedSettings = 0
        val packages = parsed.models.mapTo(hashSetOf()) { it.pkg }.takeIf { parsed.localScope }
        restore("规则开关") {
            settings.restoreBackupPreferences(parsed.switches, packages,
                parsed.models.mapTo(hashSetOf()) { "${it.pkg}|${it.id}" })
            if (parsed.disabledTypes.isNotEmpty()) settings.setTypeEnabledBulk(parsed.disabledTypes, disabled = true)
            if (parsed.enabledTypes.isNotEmpty()) settings.setTypeEnabledBulk(parsed.enabledTypes, disabled = false)
            savedSettings += parsed.switches.size + parsed.disabledTypes.size + parsed.enabledTypes.size
        }
        parsed.auxSources?.takeIf { !it.partial || it.values.isNotEmpty() }?.let {
            restore("辅助订阅源设置") {
                settings.restoreBackupAuxSources(it.values, it.partial)
                savedSettings++
            }
        }
        val sources = parsed.sources.sortedBy { it.slot == "main" }.count { source ->
            restore(source.slot) {
                BackupRuleSources.restore(context, settings, source).also { used ->
                    if (!used) notices += "${source.slot}：已使用本机较新规则"
                }
            } == true
        }
        if (sources > 0 || parsed.auxSources != null || "sub_enabled" in parsed.switches) {
            restore("重新加载订阅") { repo.reload() }
        }
        restore("应用设置") {
            settings.restoreBackupPreferences(parsed.appSettings)
            savedSettings += parsed.appSettings.size
        }
        if (parsed.overlayPositions.isNotEmpty()) restore("悬浮控件位置") {
            val editor = context.getSharedPreferences("overlay_positions", Context.MODE_PRIVATE).edit()
            parsed.overlayPositions.forEach { (key, value) -> editor.putFloat(key, value) }
            check(editor.commit()) { "无法保存悬浮控件位置" }
            savedSettings += parsed.overlayPositions.size
        }
        return Imported(rules, savedSettings, sources, issues, notices)
    }
}
