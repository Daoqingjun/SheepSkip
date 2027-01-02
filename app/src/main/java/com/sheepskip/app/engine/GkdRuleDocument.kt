package com.sheepskip.app.engine

import kotlinx.serialization.json.*
import li.gkd.app.subscription.RawSubscription
import li.gkd.app.subscription.SubscriptionJson
import li.songe.json5.Json5

/** GKD owns matching and positions. Local metadata also carries learned touch transport preferences. */
internal object GkdRuleDocument {
    const val LOCAL_ID = -2L
    const val BUILTIN_ID = -2026120401L
    private const val META = "_sheepskip"
    data class Loaded(val document: JsonObject, val subscription: RawSubscription, val models: List<Rule>)

    fun empty(id: Long = LOCAL_ID, name: String = "用户本地规则") = buildJsonObject {
        put("id", id); put("name", name); put("version", 1); put("apps", JsonArray(emptyList()))
    }

    fun parse(text: String): JsonObject = Json5.parseToJsonElement(text).jsonObject
    fun isNative(root: JsonObject): Boolean = root["apps"] !is JsonObject && root["id"] != null && root["version"] != null
    private fun list(value: JsonElement?): List<JsonElement> = when (value) {
        null, JsonNull -> emptyList()
        is JsonArray -> value.toList()
        else -> listOf(value)
    }
    private fun ruleObject(entry: JsonElement): JsonObject =
        entry as? JsonObject ?: buildJsonObject { put("matches", entry) }

    fun load(root: JsonObject, defaultSource: RuleSource = RuleSource.USER): Loaded {
        require(isNative(root)) { "不是原生 GKD 订阅格式" }
        val loaded = GkdNativeLoader.load(root.toString())
        val subscription = loaded.subscription
        val apps = list(root["apps"]).map { it.jsonObject }
        require(apps.map { it.getValue("id") }.distinct().size == apps.size) { "应用 id 重复" }
        for ((pkg, groups) in apps.map { it.getValue("id").jsonPrimitive.content to list(it["groups"]) } +
            listOf("" to list(root["globalGroups"]))) {
            require(groups.map { it.jsonObject.getValue("key") }.distinct().size == groups.size) { "分组 key 重复：$pkg" }
            for (entry in groups) {
                val group = entry.jsonObject
                val keys = list(group["rules"]).mapNotNull { ruleObject(it)["key"] }
                require(keys.distinct().size == keys.size) { "规则 key 重复：$pkg/${group["key"]}" }
            }
        }
        for (group in subscription.globalGroups + subscription.apps.flatMap { it.groups })
            require(group.valid) { "规则组 ${group.name} 无效：${group.validationError}" }
        val byApp = apps.associateBy { it.getValue("id").jsonPrimitive.content }
        val models = (loaded.byApp.values.flatten() + loaded.global).map { model ->
            val groups = if (model.pkg.isEmpty()) list(root["globalGroups"])
                else list(byApp.getValue(model.pkg)["groups"])
            val group = groups[model.nativeGroupIndex!!].jsonObject
            val native = ruleObject(list(group["rules"])[model.nativeRuleIndex!!])
            val meta = native[META] as? JsonObject
            val identity = meta?.get("id")?.jsonPrimitive?.content
                ?: "local:${model.pkg}:${model.groupKey}:${model.key ?: "index${model.nativeRuleIndex}"}"
            model.copy(id = identity, source = meta?.get("source")?.jsonPrimitive?.content?.let {
                    RuleSource.valueOf(it) } ?: defaultSource,
                category = meta?.get("category")?.jsonPrimitive?.content?.let { RuleCategory.valueOf(it) } ?: model.category,
                skipType = meta?.get("type")?.jsonPrimitive?.content ?: model.skipType,
                note = meta?.get("note")?.jsonPrimitive?.content ?: model.note,
                createdAt = (meta?.get("createdAt") as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 },
                appName = meta?.get("appName")?.jsonPrimitive?.content ?: byApp[model.pkg]?.get("name")?.jsonPrimitive?.content.orEmpty(),
                learnedRegion = meta?.get("source")?.jsonPrimitive?.content == RuleSource.LEARNED.name &&
                    meta["learnedRegion"]?.jsonPrimitive?.booleanOrNull == true,
                learnedTap = if (meta?.get("source")?.jsonPrimitive?.content == RuleSource.LEARNED.name)
                    meta["learnedTap"]?.let { Json.decodeFromJsonElement(LearnedTap.serializer(), it).checked() } ?: LearnedTap()
                    else null,
                nativeRuleJson = native.toString(), nativeGroupJson = JsonObject(group - "rules").toString())
                .also { it.isGlobal = model.pkg.isEmpty() }
        }
        // The UI adapter must not silently make an imported native rule disappear.
        val represented = models.map { Triple(it.pkg, it.groupKey, it.nativeRuleIndex) }.toSet()
        for ((pkg, groups) in subscription.apps.map { it.id to it.groups } + listOf("" to subscription.globalGroups))
            for (group in groups) for (index in group.rules.indices)
                require(Triple(pkg, group.key, index) in represented) { "规则无法映射：$pkg/${group.key}/$index（检查选择器与动作）" }
        val entries = models.distinctBy { Triple(it.pkg, it.groupKey, it.nativeRuleIndex) }
        require(entries.map { it.pkg to it.id }.distinct().size == entries.size) { "本地规则身份重复" }
        return Loaded(root, subscription, models)
    }

    /** Import validation is tolerant only at the file boundary. Storage and execution stay strict. */
    fun checkImport(root: JsonObject, issues: MutableList<String>, label: String,
                    damagedGroups: MutableSet<Pair<String, Int>> = mutableSetOf()): Loaded {
        runCatching { load(root) }.getOrNull()?.let { return it }
        require(isNative(root)) { "不是原生 GKD 订阅格式" }
        var header = JsonObject(root - "apps" - "globalGroups")
        if (header["categories"] != null && runCatching { load(header) }.isFailure) {
            val categories = list(header["categories"])
            val valid = categories.mapIndexedNotNull { index, entry ->
                val probe = JsonObject(header + ("categories" to JsonArray(listOf(entry))))
                if (runCatching { load(probe) }.isSuccess) entry else {
                    issues += "$label 分类 ${index + 1}：格式有误"
                    null
                }
            }
            header = JsonObject(header + ("categories" to JsonArray(valid)))
        }
        load(header)
        val ids = HashSet<Pair<String, String>>()
        fun withGroups(app: JsonObject?, groups: List<JsonElement>): JsonObject = if (app == null) {
            JsonObject(header + ("globalGroups" to JsonArray(groups)))
        } else JsonObject(header + ("apps" to JsonArray(listOf(JsonObject(app + ("groups" to JsonArray(groups)))))))

        fun checkedGroups(value: JsonElement?, app: JsonObject?, pkg: String): JsonArray {
            val keys = HashSet<Int>()
            val groups = list(value).mapIndexedNotNull { index, raw ->
                val group = raw as? JsonObject
                val key = (group?.get("key") as? JsonPrimitive)?.intOrNull
                val path = "$label ${pkg.ifEmpty { "全局规则" }} / ${key ?: "第 ${index + 1} 组"}"
                if (group == null || key == null || key in keys) {
                    issues += "$path：分组格式有误或 key 重复"
                    return@mapIndexedNotNull null
                }
                fun probe(entry: JsonObject) = load(withGroups(app, listOf(entry)))
                fun identify(entry: Loaded) = entry.models.map { it.pkg to it.id }.toSet()
                val original = runCatching { probe(group) }.getOrNull()
                val accepted = if (original != null && identify(original).none { it in ids }) group else {
                    damagedGroups += pkg to key
                    val rules = list(group["rules"])
                    val empty = JsonObject(group + ("rules" to JsonArray(emptyList())))
                    val groupError = runCatching { probe(empty) }.exceptionOrNull()
                    if (groupError != null) {
                        issues += "$path：${groupError.message.orEmpty().take(180)}"
                        return@mapIndexedNotNull null
                    }
                    val ruleKeys = HashSet<Int>()
                    val ruleIds = HashSet<Pair<String, String>>()
                    val good = rules.mapIndexedNotNull { ruleIndex, rule ->
                        val objectRule = ruleObject(rule)
                        val ruleKey = (objectRule["key"] as? JsonPrimitive)?.intOrNull
                        val checked = runCatching {
                            probe(JsonObject(group + ("rules" to JsonArray(listOf(rule)))))
                        }
                        val explicitId = ((objectRule[META] as? JsonObject)?.get("id") as? JsonPrimitive)?.content
                        val identity = pkg to (explicitId ?: "local:$pkg:$key:${ruleKey ?: "index$ruleIndex"}")
                        if (checked.isFailure || ruleKey != null && !ruleKeys.add(ruleKey) ||
                            identity in ids || !ruleIds.add(identity)) {
                            issues += "$path / 第 ${ruleIndex + 1} 条：${checked.exceptionOrNull()?.message?.take(180) ?: "规则身份重复"}"
                            null
                        } else ruleIndex to rule
                    }.toMutableList()
                    // Dropping a referenced step must not relax preconditions or shared action limits.
                    val originalKeys = rules.mapNotNull { (ruleObject(it)["key"] as? JsonPrimitive)?.intOrNull }.toSet()
                    var removed: Boolean
                    do {
                        val present = good.mapNotNull { (_, rule) -> (ruleObject(rule)["key"] as? JsonPrimitive)?.intOrNull }.toSet()
                        val missing = originalKeys - present
                        removed = good.removeAll { (ruleIndex, rule) ->
                            val obj = ruleObject(rule)
                            val references = list(obj["preKeys"]) + list(obj["actionCdKey"] ?: group["actionCdKey"]) +
                                list(obj["actionMaximumKey"] ?: group["actionMaximumKey"])
                            references.any { (it as? JsonPrimitive)?.intOrNull in missing }.also {
                                if (it) issues += "$path / 第 ${ruleIndex + 1} 条：依赖的规则已跳过"
                            }
                        }
                    } while (removed)
                    if (good.isEmpty()) return@mapIndexedNotNull null
                    JsonObject(group + ("rules" to JsonArray(good.map { it.second })))
                }
                val validated = runCatching { probe(accepted) }
                val acceptedIds = validated.getOrNull()?.let(::identify)
                if (acceptedIds == null || acceptedIds.any { it in ids }) {
                    issues += "$path：${validated.exceptionOrNull()?.message?.take(180) ?: "规则身份重复"}"
                    return@mapIndexedNotNull null
                }
                ids.addAll(acceptedIds)
                keys.add(key)
                accepted
            }
            return JsonArray(groups)
        }

        val packages = HashSet<String>()
        val apps = list(root["apps"]).mapIndexedNotNull { index, entry ->
            val app = entry as? JsonObject
            val pkg = (app?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (app == null || pkg.isNullOrBlank() || !packages.add(pkg)) {
                issues += "$label 第 ${index + 1} 个应用：包名缺失、格式有误或重复"
                return@mapIndexedNotNull null
            }
            val groups = checkedGroups(app["groups"], app, pkg)
            if (groups.isEmpty()) null else JsonObject(app + ("groups" to groups))
        }
        return load(JsonObject(header + mapOf("apps" to JsonArray(apps),
            "globalGroups" to checkedGroups(root["globalGroups"], null, ""))))
    }

    /** Legacy Rule conversion belongs only at the creation/import/migration boundary. */
    fun fromModels(models: List<Rule>, id: Long = LOCAL_ID, name: String = "用户本地规则"): JsonObject {
        for (entries in models.groupBy { it.pkg to it.id }.values) {
            require(entries.size == 1 || entries.all {
                it.nativeRuleJson != null && it.nativeRuleJson == entries.first().nativeRuleJson &&
                    it.nativeGroupJson == entries.first().nativeGroupJson
            }) { "本地规则 ID 冲突：${entries.first().id}" }
        }
        val unique = models.distinctBy { it.pkg to it.id }
        require(unique.all { (it.nativeRuleJson == null) == (it.nativeGroupJson == null) }) { "原生规则载荷不完整" }
        val converted = unique.filter { it.nativeRuleJson == null }
        val legacy = GkdSupplementRules.load(converted, userLocal = id == LOCAL_ID)
        require(legacy.suspendedIds.isEmpty()) { "无法等价转换：${legacy.suspendedIds.joinToString()}" }
        val legacyJson = parse(SubscriptionJson.toJson5String(legacy.subscription))
        val mapped = list(legacyJson["apps"]).flatMap { a ->
            val pkg = a.jsonObject.getValue("id").jsonPrimitive.content
            list(a.jsonObject["groups"]).flatMap { g ->
                val group = g.jsonObject
                val entries = legacy.models.getValue(pkg to group.getValue("key").jsonPrimitive.int)
                list(group["rules"]).mapIndexed { index, rule ->
                    (pkg to entries[index].id) to (JsonObject(group - "rules") to rule.jsonObject)
                }
            }
        }.toMap()
        fun groups(rules: List<Rule>): JsonArray {
            val definitions = rules.map { rule ->
                val pair = if (rule.nativeRuleJson != null && rule.nativeGroupJson != null)
                    parse(rule.nativeGroupJson) to parse(rule.nativeRuleJson)
                else mapped.getValue(rule.pkg to rule.id)
                Triple(rule, pair.first, withMetadata(pair.second, rule))
            }
            return JsonArray(definitions.groupBy { it.second.getValue("key") }.values.map { entries ->
                val first = entries.first().second
                require(entries.all { it.second == first }) { "同 key 分组定义冲突：${entries.first().first.pkg}" }
                JsonObject(first + ("rules" to JsonArray(entries.map { it.third })))
            })
        }
        val apps = unique.filter { it.pkg.isNotEmpty() }.groupBy { it.pkg }.map { (pkg, rules) ->
            buildJsonObject { put("id", pkg); put("groups", groups(rules)) }
        }
        return JsonObject(empty(id, name) + mapOf("apps" to JsonArray(apps),
            "globalGroups" to groups(unique.filter { it.pkg.isEmpty() }))).also { load(it) }
    }

    /** A visual recording chain is one native group; indexes are stable step keys, preKeys is OR. */
    fun recordingChain(models: List<Rule>, predecessors: List<Set<Int>>, groupKey: Int, name: String): JsonObject {
        require(models.size in 2..20 && predecessors.size == models.size)
        val pkg = models.first().pkg
        require(pkg.isNotBlank() && models.all { it.pkg == pkg && it.source == RuleSource.LEARNED })
        require(models.map { it.id }.distinct().size == models.size)
        require(predecessors.first().isEmpty()) { "第一步不能有前置步骤" }
        val rules = models.mapIndexed { index, model ->
            require(predecessors[index].all { it in 0 until index }) { "前置步骤只能选择之前的步骤，不能循环或越界" }
            require(model.preKeys.isEmpty() && model.actionMaximumKey == null && model.actionCdKey == null) { "已有依赖的规则不能重复拼接" }
            val raw = parse(requireNotNull(model.nativeRuleJson))
            withMetadata(JsonObject(raw + buildJsonObject {
                put("key", index)
                if (predecessors[index].isNotEmpty()) put("preKeys", JsonArray(predecessors[index].sorted().map(::JsonPrimitive)))
            }), model.copy(id = "learned:$pkg:chain:$groupKey:$index", createdAt = model.creationTime))
        }
        return JsonObject(empty() + ("apps" to buildJsonArray { add(buildJsonObject {
            put("id", pkg); put("name", models.first().appName)
            put("groups", buildJsonArray { add(buildJsonObject {
                put("key", groupKey); put("name", "多步录制-$name")
                put("rules", JsonArray(rules))
            }) })
        }) })).also { load(it) }
    }

    fun visualChainSteps(rule: Rule, all: List<Rule>): List<Rule> = all.filter {
        it.pkg == rule.pkg && it.groupKey == rule.groupKey && it.nativeSubscriptionId == LOCAL_ID &&
            it.groupName.startsWith("多步录制-") && it.source == RuleSource.LEARNED
    }.distinctBy { it.id }.sortedBy { it.nativeRuleIndex }

    private fun visualChainModels(document: JsonObject): List<Rule> {
        val loaded = load(document)
        val app = loaded.subscription.apps.singleOrNull()
        require(loaded.subscription.id == LOCAL_ID && loaded.subscription.globalGroups.isEmpty() &&
            app != null && app.groups.size == 1) { "多步编辑仅支持本机同应用的完整规则组" }
        val models = loaded.models.distinctBy { it.id }.sortedBy { it.nativeRuleIndex }
        require(models.size in 1..20 && models.all { it.source == RuleSource.LEARNED && it.groupName.startsWith("多步录制-") })
        models.forEachIndexed { index, rule ->
            require(rule.key == index && rule.preKeys.all { it in 0 until index }) { "步骤身份或前置关系无效" }
        }
        return models
    }

    /** Remove an erroneous step and bridge its predecessors; never retain dangling keys. */
    fun withoutChainStep(predecessors: List<Set<Int>>, removed: Int): List<Set<Int>> {
        require(removed in predecessors.indices && predecessors.size > 1)
        predecessors.forEachIndexed { index, keys -> require(keys.all { it in 0 until index }) }
        return predecessors.mapIndexedNotNull { index, keys ->
            if (index == removed) null else keys.flatMap { key ->
                if (key == removed) predecessors[removed] else setOf(key)
            }.map { if (it > removed) it - 1 else it }.toSet()
        }
    }

    fun editVisualChain(before: JsonObject, edits: List<CustomEdit>, predecessors: List<Set<Int>>,
        retainedIndices: List<Int>? = null): JsonObject {
        val originals = visualChainModels(before)
        val kept = retainedIndices ?: originals.indices.toList()
        require(kept.isNotEmpty() && kept == kept.distinct().sorted() && kept.all { it in originals.indices })
        val models = kept.map { originals[it] }
        require(edits.size == models.size && predecessors.size == models.size)
        var next = before
        models.forEachIndexed { index, original -> next = changeCustom(next, original, edits[index]) }
        val app = next.getValue("apps").jsonArray.single().jsonObject
        val group = app.getValue("groups").jsonArray.single().jsonObject
        val rawRules = kept.mapIndexed { index, oldIndex ->
            val raw = group.getValue("rules").jsonArray[oldIndex]
            require(predecessors[index].all { it in 0 until index }) { "前置步骤不能循环或越界" }
            val fields = raw.jsonObject.toMutableMap()
            fields["key"] = JsonPrimitive(index)
            if (predecessors[index].isEmpty()) fields.remove("preKeys")
            else fields["preKeys"] = JsonArray(predecessors[index].sorted().map(::JsonPrimitive))
            JsonObject(fields)
        }
        val updatedGroup = JsonObject(group + ("rules" to JsonArray(rawRules)))
        val updatedApp = JsonObject(app + ("groups" to JsonArray(listOf(updatedGroup))))
        return JsonObject(next + ("apps" to JsonArray(listOf(updatedApp)))).also { load(it) }
    }

    /** Replace an inspected native group without allowing stale or cross-group changes. */
    fun replaceVisualChain(root: JsonObject, before: JsonObject, after: JsonObject?): JsonObject {
        val original = visualChainModels(before)
        val current = load(root).models
        val live = visualChainSteps(original.first(), current)
        require(live.map { it.id } == original.map { it.id } && live.zip(original).all { (a,b) ->
            a.nativeRuleJson == b.nativeRuleJson && a.nativeGroupJson == b.nativeGroupJson }) { "规则组已变化，请重新打开" }
        if (after != null) {
            val next = visualChainModels(after)
            require(next.map { it.id } == original.filter { old -> next.any { it.id == old.id } }.map { it.id } &&
                next.all { it.pkg == original.first().pkg && it.groupKey == original.first().groupKey }) {
                "不能替换其他规则或改变保留步骤身份"
            }
            for ((index, model) in next.withIndex()) require(model.preKeys.all { it in 0 until index }) { "前置步骤不能循环或越界" }
            return merge(root, after)
        }
        val ids = original.mapTo(hashSetOf()) { it.pkg to it.id }
        return replace(root, emptyList()) { it.pkg to it.id in ids }
    }

    fun mergeImport(root: JsonObject, incoming: JsonObject, damaged: Set<Pair<String, Int>>,
                    issues: MutableList<String>): Pair<JsonObject, Int> {
        fun count(document: JsonObject) = load(document).models.distinctBy { it.pkg to it.id }.size
        if (damaged.isEmpty()) runCatching { merge(root, incoming) to count(incoming) }.getOrNull()?.let { return it }
        val existing = load(root).models.groupBy { it.pkg to it.groupKey }
        val existingGroups = buildMap {
            for (app in list(root["apps"]).map { it.jsonObject }) {
                val pkg = app.getValue("id").jsonPrimitive.content
                for (raw in list(app["groups"])) put(pkg to raw.jsonObject.getValue("key").jsonPrimitive.int, raw.jsonObject)
            }
            for (raw in list(root["globalGroups"])) put("" to raw.jsonObject.getValue("key").jsonPrimitive.int, raw.jsonObject)
        }
        val ids = existing.values.flatten().associate { (it.pkg to it.id) to it.groupKey }.toMutableMap()
        val imported = load(incoming).models.groupBy { it.pkg to it.groupKey }
        var importedCount = 0
        fun groups(pkg: String, raw: JsonElement?): JsonArray = JsonArray(list(raw).mapNotNull { entry ->
            val group = entry.jsonObject
            val key = group.getValue("key").jsonPrimitive.int
            val identity = pkg to key
            val original = existing[identity].orEmpty()
            val oldGroup = existingGroups[identity]
            val next = imported[identity].orEmpty().distinctBy { it.id }
            val incomplete = oldGroup != null && identity in damaged
            val path = "${pkg.ifEmpty { "全局规则" }} / $key"
            val error = when {
                oldGroup != null && oldGroup["name"] != group["name"] -> "分组 key 与本机冲突"
                incomplete && (checkNotNull(oldGroup) - "rules") != (group - "rules") -> "备份分组不完整，且分组配置与本机不同"
                next.any { rule -> ids[rule.pkg to rule.id]?.let { it != key } == true } -> "规则 ID 与本机其他分组冲突"
                else -> null
            }
            if (error != null) {
                issues += "$path：$error"
                return@mapNotNull null
            }
            if (incomplete) {
                val outdated = list(checkNotNull(oldGroup)["rules"])
                val updates = list(group["rules"]).mapNotNull { rule ->
                    ruleObject(rule)["key"]?.let { it to rule }
                }.toMap().toMutableMap()
                val stable = next.filter { rule ->
                    val previous = original.firstOrNull { it.id == rule.id }
                    rule.key != null && (previous == null || previous.key == rule.key) &&
                        original.none { it.key == rule.key && it.id != rule.id }
                }
                val stableKeys = stable.mapTo(hashSetOf()) { JsonPrimitive(it.key!!) }
                updates.keys.retainAll(stableKeys)
                if (stable.size != next.size) issues += "$path：${next.size - stable.size} 条规则缺少稳定 key 或与本机规则冲突"
                if (updates.isEmpty()) return@mapNotNull null
                val merged = outdated.map { rule -> updates.remove(ruleObject(rule)["key"]) ?: rule } + updates.values
                importedCount += stable.size
                stable.forEach { ids[it.pkg to it.id] = key }
                JsonObject(group + ("rules" to JsonArray(merged)))
            } else {
                original.forEach { ids.remove(it.pkg to it.id) }
                next.forEach { ids[it.pkg to it.id] = key }
                importedCount += next.size
                group
            }
        })
        val apps = list(incoming["apps"]).mapNotNull { entry ->
            val app = entry.jsonObject
            val accepted = groups(app.getValue("id").jsonPrimitive.content, app["groups"])
            if (accepted.isEmpty()) null else JsonObject(app + ("groups" to accepted))
        }
        val accepted = JsonObject(incoming + mapOf("apps" to JsonArray(apps),
            "globalGroups" to groups("", incoming["globalGroups"])))
        return (if (importedCount == 0) root else merge(root, accepted)) to importedCount
    }

    /** Native imports replace whole matching groups, never round-trip through the UI model. */
    fun merge(root: JsonObject, incoming: JsonObject): JsonObject {
        load(root); load(incoming)
        fun mergeGroups(old: List<JsonElement>, added: List<JsonElement>): JsonArray {
            val byKey = added.associate { it.jsonObject.getValue("key") to it.jsonObject }.toMutableMap()
            val merged = old.map { entry ->
                val group = entry.jsonObject
                val next = byKey.remove(group.getValue("key")) ?: return@map entry
                require(group["name"] == next["name"]) { "导入分组 key 冲突：${group["key"]}，请先调整原生分组 key" }
                next
            } + byKey.values
            return JsonArray(merged)
        }
        val apps = list(incoming["apps"]).associate { it.jsonObject.getValue("id") to it.jsonObject }.toMutableMap()
        val merged = list(root["apps"]).map { entry ->
            val app = entry.jsonObject
            val next = apps.remove(app.getValue("id")) ?: return@map entry
            JsonObject(app + next + ("groups" to mergeGroups(list(app["groups"]), list(next["groups"]))))
        } + apps.values
        val result = root.toMutableMap()
        for ((key, value) in incoming) {
            if (key in setOf("id", "name", "version", "apps", "globalGroups", "updateUrl", "checkUpdateUrl")) continue
            require(result[key] == null || result[key] == value) { "订阅字段冲突：$key，未写入" }
            result[key] = value
        }
        result["apps"] = JsonArray(merged)
        if (root["globalGroups"] != null || incoming["globalGroups"] != null)
            result["globalGroups"] = mergeGroups(list(root["globalGroups"]), list(incoming["globalGroups"]))
        return JsonObject(result).also { load(it) }
    }

    private fun withMetadata(raw: JsonObject, model: Rule) = JsonObject(raw + (META to JsonObject(
        (raw[META] as? JsonObject).orEmpty() + buildJsonObject {
            put("id", model.id); put("source", model.source.name); put("category", model.category.name)
            put("type", model.skipType); put("note", model.note); put("appName", model.appName)
            model.createdAt?.let { put("createdAt", it) }
            if (model.learnedRegion) put("learnedRegion", true)
            model.learnedTap?.let { put("learnedTap", Json.encodeToJsonElement(LearnedTap.serializer(), it.checked())) }
        })))

    /** Editable GKD fields; unexposed rule and group fields remain untouched. */
    data class CustomEdit(
        val targets: String,
        val note: String,
        val delay: String,
        val skipType: String? = null,
        val excludeMatches: String? = null,
        val excludeAllMatches: String? = null,
        val activityIds: String? = null,
        val matchTime: String? = null,
        val matchDelay: String? = null,
        val actionMaximum: String? = null,
        val actionCd: String? = null,
        val action: String? = null,
        val swipeDirection: String? = null,
        val swipeDuration: String? = null,
        val resetMatch: String? = null,
        val learnedTap: LearnedTap? = null,
        val contextMatches: String? = null,
        // UI-only consent, deliberately not written to the native rule document.
        val scopeAcknowledged: Boolean = false
    ) {
        fun needsScopeConfirmation(): Boolean = activityIds.orEmpty().lines().all { it.isBlank() } &&
            (matchTime?.trim()?.toLongOrNull() ?: 0L) <= 0L

        fun requireScopeAcknowledged() {
            require(!needsScopeConfirmation() || scopeAcknowledged) {
                "请限定页面或匹配窗口，或确认允许全应用范围匹配；未命中不会自动永久休眠"
            }
        }
    }

    fun manualSelector(text: String, vid: String, desc: String, name: String): String {
        fun esc(value: String) = value.trim().replace("\\", "\\\\").replace("\"", "\\\"")
        return buildString {
            if (text.isNotBlank()) append("[text*=\"${esc(text)}\"]")
            if (vid.isNotBlank()) append("[${if ('/' in vid) "id" else "vid"}=\"${esc(vid)}\"]")
            if (desc.isNotBlank()) append("[desc*=\"${esc(desc)}\"]")
            if (name.isNotBlank()) append("[name=\"${esc(name)}\"]")
        }
    }

    /** 快捷弹窗只生成本应用的一条原生规则；target 是弹窗文案/控件 ID，back=true 时命中后执行系统返回。 */
    fun quickPopupRule(pkg: String, appName: String, title: String, target: String, at: Long, back: Boolean = false,
        activityIds: List<String> = emptyList()): Rule {
        require(pkg.isNotBlank() && at > 0) { "应用信息无效，请重新打开页面" }
        val input = target.trim()
        require(input.isNotEmpty() && !input.contains('\n') && !input.contains('\r')) { "请输入单行弹窗文案或控件选择器" }
        val selector = when {
            input.startsWith("[") || input.startsWith("@") -> input
            input.contains(":id/") -> manualSelector("", input, "", "")
            else -> manualSelector(input, "", "", "")
        }
        val note = title.trim().ifBlank { "快捷弹窗 · $input" }
        return load(fromModels(listOf(Rule(
            id = "user:$pkg:$at", source = RuleSource.USER, category = RuleCategory.POPUP,
            pkg = pkg, matchSelector = selector, skipType = SkipType.FULL_AD.key,
            groupName = "全屏广告-快捷弹窗-$at", appName = appName, note = note,
            activityIds = activityIds.map { it.trim() }.filter { it.isNotEmpty() }.takeIf { it.isNotEmpty() },
            actionKind = if (back) ActionKind.BACK else ActionKind.CLICK,
            actionMax = 1, actionCdS = 1, resetMatch = "match", createdAt = at
        )))).models.single()
    }

    fun newManualRule(pkg: String, appName: String, at: Long): Rule = load(fromModels(listOf(Rule(
        id = "user:$pkg:$at", source = RuleSource.USER, category = RuleCategory.SPLASH,
        pkg = pkg, matchSelector = "[vid=\"__draft__\"]", skipType = SkipType.SPLASH.key,
        appName = appName, note = "${SkipType.SPLASH.label}·自建", createdAt = at
    )))).models.single()

    fun changeType(edit: CustomEdit, originalType: String, type: SkipType): CustomEdit {
        val previous = SkipType.of(edit.skipType ?: originalType)
        val automatic = previous != null && automaticNote(edit.note, previous) || edit.note.isBlank()
        val suffix = Regex("自建([0-9]+)$").find(edit.note)?.groupValues?.get(1).orEmpty()
        val note = if (automatic) "${type.label}·自建$suffix" else edit.note
        return edit.copy(skipType = type.key, note = note)
    }

    fun customEdit(rule: Rule): CustomEdit {
        val raw = parse(requireNotNull(rule.nativeRuleJson))
        val targets = list(raw["matches"]).takeLast(1).ifEmpty { list(raw["anyMatches"]) }
        fun strings(key: String) = list(raw[key]).joinToString("\n") { it.jsonPrimitive.content }
        return CustomEdit(
            targets = targets.joinToString("\n") { it.jsonPrimitive.content },
            note = rule.note,
            delay = raw["actionDelay"]?.jsonPrimitive?.contentOrNull ?: rule.actionDelayMs.takeIf { it > 0 }?.toString().orEmpty(),
            skipType = (raw[META] as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull
                ?: rule.skipType.ifBlank { SkipType.byGkdName(rule.groupName)?.key ?: SkipType.OTHER.key },

            excludeMatches = strings("excludeMatches"),
            excludeAllMatches = strings("excludeAllMatches"),
            activityIds = raw["activityIds"]?.let { strings("activityIds") }
                ?: rule.activityIds.orEmpty().joinToString("\n"),
            matchTime = raw["matchTime"]?.jsonPrimitive?.contentOrNull
                ?: rule.nativeMatchTimeMs?.toString() ?: rule.matchTimeMs.takeIf { it > 0 }?.toString().orEmpty(),
            matchDelay = raw["matchDelay"]?.jsonPrimitive?.contentOrNull
                ?: rule.matchDelayMs.takeIf { it > 0 }?.toString().orEmpty(),
            actionMaximum = raw["actionMaximum"]?.jsonPrimitive?.contentOrNull
                ?: rule.nativeActionMaximum?.toString() ?: rule.actionMax.takeIf { it > 0 }?.toString().orEmpty(),
            actionCd = raw["actionCd"]?.jsonPrimitive?.contentOrNull
                ?: rule.nativeActionCdMs?.toString() ?: rule.actionCdS.takeIf { it > 0 }?.let { (it * 1000L).toString() }.orEmpty(),

            action = when (rule.actionKind) {
                ActionKind.CLICK -> if (rule.position == null) "click" else "clickCenter"
                ActionKind.CLICK_NODE -> "clickNode"
                ActionKind.CLICK_CENTER -> "clickCenter"
                ActionKind.LONG_CLICK -> "longClick"
                ActionKind.LONG_CLICK_NODE -> "longClickNode"
                ActionKind.LONG_CLICK_CENTER -> "longClickCenter"
                ActionKind.BACK -> "back"
                ActionKind.SWIPE_LEFT, ActionKind.SWIPE_ARG -> "swipe"
                else -> "click"
            },
            swipeDirection = swipeDirection(rule.swipeStartX, rule.swipeStartY, rule.swipeEndX, rule.swipeEndY),
            swipeDuration = rule.swipeDurationMs.toString(),
            learnedTap = rule.learnedTap,
            resetMatch = raw["resetMatch"]?.jsonPrimitive?.contentOrNull ?: rule.resetMatch,
            contextMatches = list(raw["matches"]).dropLast(1).joinToString("\n") { it.jsonPrimitive.content }
        )
    }

    private fun swipeDirection(sx: String, sy: String, ex: String, ey: String): String = when {
        sx != ex && ((sx.contains("0.85") || sx.contains("0.8")) && (ex.contains("0.15") || ex.contains("0.2"))) -> "left"
        sx != ex && ((ex.contains("0.85") || ex.contains("0.8")) && (sx.contains("0.15") || sx.contains("0.2"))) -> "right"
        sy != ey && ((sy.contains("0.85") || sy.contains("0.8")) && (ey.contains("0.15") || ey.contains("0.2"))) -> "up"
        sy != ey && ((ey.contains("0.85") || ey.contains("0.8")) && (sy.contains("0.15") || sy.contains("0.2"))) -> "down"
        else -> "left"
    }

    private fun swipeJson(direction: String, duration: Long) = buildJsonObject {
        val start = when (direction) {
            "right" -> "screenWidth * 0.15" to "screenHeight / 2"
            "up" -> "screenWidth / 2" to "screenHeight * 0.85"
            "down" -> "screenWidth / 2" to "screenHeight * 0.15"
            else -> "screenWidth * 0.85" to "screenHeight / 2"
        }
        val end = when (direction) {
            "right" -> "screenWidth * 0.85" to "screenHeight / 2"
            "up" -> "screenWidth / 2" to "screenHeight * 0.15"
            "down" -> "screenWidth / 2" to "screenHeight * 0.85"
            else -> "screenWidth * 0.15" to "screenHeight / 2"
        }
        put("start", buildJsonObject { put("x", start.first); put("y", start.second) })
        put("end", buildJsonObject { put("x", end.first); put("y", end.second) })
        put("duration", duration)
    }

    class CustomRuleConflict : IllegalArgumentException("规则已变化，已刷新列表，请核对后重新操作")

    internal fun currentCustom(models: List<Rule>, original: Rule): Rule {
        require(original.source == RuleSource.USER || original.source == RuleSource.LEARNED)
        val current = models.firstOrNull { it.pkg == original.pkg && it.id == original.id && it.source == original.source }
        fun sameJson(a: String?, b: String?) = a != null && b != null && (a == b || parse(a) == parse(b))
        if (current == null || !sameJson(current.nativeRuleJson, original.nativeRuleJson) ||
            !sameJson(current.nativeGroupJson, original.nativeGroupJson)) throw CustomRuleConflict()
        return current
    }

    fun changeCustom(root: JsonObject, original: Rule, edit: CustomEdit?): JsonObject {
        val current = currentCustom(load(root).models, original)
        fun same(r: Rule) = r.pkg == original.pkg && r.id == original.id && r.source == original.source
        if (edit == null) return replace(root, emptyList(), ::same)
        val before = customEdit(current)
        if (current.learnedRegion) {
            require(edit.targets == before.targets && (edit.activityIds ?: before.activityIds) == before.activityIds &&
                current.contextSelectors.isNotEmpty()) {
                "快照的页面、标识和目标不能分开修改，请重新选点"
            }
        }
        val raw = parse(requireNotNull(current.nativeRuleJson)).toMutableMap()
        if (edit.contextMatches != null && edit.contextMatches != before.contextMatches) {
            require(current.groupName.startsWith("多步录制-") && !current.learnedRegion) { "页面标识请在快照中重新选点" }
            val matches = list(raw["matches"])
            require(matches.isNotEmpty()) { "多目标规则的共同条件请保留原生格式" }
            val contexts = edit.contextMatches.lines().map { it.trim() }.filter { it.isNotEmpty() }
            raw["matches"] = JsonArray(contexts.map(::JsonPrimitive) + matches.takeLast(1))
        }
        if (edit.targets != before.targets) {
            val targets = edit.targets.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { JsonPrimitive(it) }
            require(targets.isNotEmpty()) { "匹配目标不能为空" }
            val matches = list(raw["matches"])
            if (matches.isNotEmpty()) {
                require(targets.size == 1) { "当前规则只能有一个最终目标" }
                raw["matches"] = JsonArray(matches.dropLast(1) + targets)
            } else raw["anyMatches"] = JsonArray(targets)
        }
        fun strings(key: String, value: String?, old: String) {
            if (value == null || value == old) return
            val values = value.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (values.isEmpty()) raw.remove(key) else raw[key] = JsonArray(values.map(::JsonPrimitive))
        }
        strings("excludeMatches", edit.excludeMatches, before.excludeMatches.orEmpty())
        strings("excludeAllMatches", edit.excludeAllMatches, before.excludeAllMatches.orEmpty())
        strings("activityIds", edit.activityIds, before.activityIds.orEmpty())
        fun number(key: String, value: String?, old: String, maximum: Long) {
            if (value == null || value == old) return
            if (value.isBlank()) raw.remove(key) else {
                val parsed = value.trim().toLongOrNull()
                require(parsed != null && parsed in 0..maximum) { "$key 应为非负整数" }
                raw[key] = JsonPrimitive(parsed)
            }
        }
        number("actionDelay", edit.delay, before.delay.orEmpty(), Int.MAX_VALUE.toLong())
        number("matchTime", edit.matchTime, before.matchTime.orEmpty(), Int.MAX_VALUE.toLong())
        number("matchDelay", edit.matchDelay, before.matchDelay.orEmpty(), Int.MAX_VALUE.toLong())
        number("actionMaximum", edit.actionMaximum, before.actionMaximum.orEmpty(), Int.MAX_VALUE.toLong())
        number("actionCd", edit.actionCd, before.actionCd.orEmpty(), Int.MAX_VALUE.toLong())
        val action = edit.action ?: before.action.orEmpty()
        require(action in setOf("click", "clickNode", "clickCenter", "longClick", "longClickNode",
            "longClickCenter", "back", "swipe")) { "不支持的动作类型" }
        if (edit.action != null && action != before.action) raw["action"] = JsonPrimitive(action)
        if (action == "swipe") {
            val direction = edit.swipeDirection ?: before.swipeDirection ?: "left"
            val durationText = edit.swipeDuration ?: before.swipeDuration ?: "300"
            if (action != before.action || direction != before.swipeDirection || durationText != before.swipeDuration) {
                val duration = durationText.trim().toLongOrNull()
                require(duration != null && duration in 50..2000) { "滑动时长应为 50 至 2000 毫秒" }
                raw["swipeArg"] = swipeJson(direction, duration)
            }
        } else if (before.action == "swipe") raw.remove("swipeArg")
        edit.resetMatch?.let { reset ->
            if (reset != before.resetMatch.orEmpty()) {
                require(reset in setOf("activity", "app", "match")) { "重置时机无效" }
                raw["resetMatch"] = JsonPrimitive(reset)
            }
        }
        val type = edit.skipType ?: current.skipType
        val category = when (SkipType.normalize(type)) {
            SkipType.SPLASH.key -> RuleCategory.SPLASH
            SkipType.LOCAL_AD.key, SkipType.SEGMENT_AD.key,
            SkipType.FEATURE.key, SkipType.OTHER.key -> RuleCategory.INAPP
            else -> RuleCategory.POPUP
        }
        val tap = if (current.source == RuleSource.LEARNED) (edit.learnedTap ?: current.learnedTap)?.checked() else null
        require(!(current.learnedRegion || current.learnedTap != null && current.position != null) ||
            action in setOf("clickCenter", "back")) {
            "快照指点只能使用坐标点击或返回"
        }
        val updated = current.copy(learnedTap = tap, nativeRuleJson = withMetadata(JsonObject(raw), current.copy(
            note = edit.note, skipType = type, category = category, learnedTap = tap)).toString(),
            note = edit.note, skipType = type, category = category,
            actionKind = when (action) {
                "clickNode" -> ActionKind.CLICK_NODE
                "clickCenter" -> ActionKind.CLICK_CENTER
                "longClick" -> ActionKind.LONG_CLICK
                "longClickNode" -> ActionKind.LONG_CLICK_NODE
                "longClickCenter" -> ActionKind.LONG_CLICK_CENTER
                "back" -> ActionKind.BACK
                "swipe" -> ActionKind.SWIPE_ARG
                else -> ActionKind.CLICK
            })
        return replace(root, listOf(updated), ::same)
    }

    enum class SnapshotSaveMode { CHECK, REPLACE, KEEP_BOTH }
    class SnapshotDuplicates(val rules: List<Rule>) : IllegalArgumentException("检测到重复规则，是否覆盖？")
    data class SnapshotSave(val document: JsonObject, val rule: Rule)

    /** Exact semantic scope, not a guessed ID substring. Delays, notes and timestamps are editable. */
    internal fun snapshotKey(rule: Rule): String? {
        if (rule.source != RuleSource.LEARNED || ":snapshot:" !in rule.id ||
            rule.groupName.startsWith("多步录制-")) return null
        val raw = if (rule.nativeRuleJson != null) parse(rule.nativeRuleJson)
            else parse(load(fromModels(listOf(rule))).models.single().nativeRuleJson!!)
        val group = rule.nativeGroupJson?.let(::parse).orEmpty()
        fun canonical(value: JsonElement): JsonElement = when (value) {
            is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonical(it.value) })
            is JsonArray -> JsonArray(value.map(::canonical))
            else -> value
        }
        val fields = listOf("matches", "anyMatches", "excludeMatches", "excludeAllMatches", "activityIds",
            "excludeActivityIds", "action", "position", "swipeArg", "matchRoot", "versionCode", "versionName")
        return canonical(buildJsonObject {
            put("pkg", rule.pkg)
            for (field in fields) (raw[field] ?: group[field])?.let { put(field, it) }
        }).toString()
    }

    internal fun snapshotOrigin(rule: Rule): String = rule.id.substringBefore(":target:")
    internal fun snapshotRank(rule: Rule): Long = rule.creationTime
        ?: snapshotOrigin(rule).substringAfter(":snapshot:", "").substringBefore(':').toLongOrNull() ?: 0L

    internal fun snapshotTargetId(rule: Rule): String {
        val key = checkNotNull(snapshotKey(rule))
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        return "${snapshotOrigin(rule)}:target:$digest"
    }

    internal fun automaticNote(note: String, type: SkipType): Boolean = note.isBlank() ||
        note == "${type.label} · 已确认" || note == "演示学习 · ${type.label} · 用户确认" ||
        Regex("^${Regex.escape(type.label)}\\s*·\\s*自建(?:[2-9][0-9]*|1[0-9]+)?$").matches(note)

    /** Re-read under Store's write lock. A stale overwrite confirmation must never delete new work. */
    fun saveSnapshot(root: JsonObject, incoming: Rule, mode: SnapshotSaveMode = SnapshotSaveMode.CHECK,
        expected: List<Rule>? = null, now: Long = System.currentTimeMillis()): SnapshotSave {
        val key = checkNotNull(snapshotKey(incoming)) { "不是快照规则" }
        val all = load(root).models.distinctBy { it.pkg to it.id }
        val duplicates = all.filter { snapshotKey(it) == key }.asReversed().sortedByDescending(::snapshotRank)
        if (expected != null) {
            if (duplicates.map { it.id }.toSet() != expected.map { it.id }.toSet()) throw SnapshotDuplicates(duplicates)
            expected.forEach { currentCustom(all, it) }
        }
        val sameFrame = duplicates.firstOrNull { old ->
            snapshotOrigin(old) == snapshotOrigin(incoming) || old.nativeRuleJson?.let(::parse)
                ?.get(META)?.jsonObject?.get("snapshotOrigins")?.jsonArray.orEmpty()
                .any { it.jsonPrimitive.content == snapshotOrigin(incoming) }
        }
        if (sameFrame == null && duplicates.isNotEmpty() && mode == SnapshotSaveMode.CHECK)
            throw SnapshotDuplicates(duplicates)
        val previous = sameFrame ?: duplicates.firstOrNull().takeIf { mode == SnapshotSaveMode.REPLACE }
        val type = SkipType.of(incoming.skipType) ?: SkipType.OTHER
        val note = if (automaticNote(incoming.note, type)) {
            if (previous != null) if (automaticNote(previous.note, type))
                previous.note.replace(" · 已确认", "·自建").replace("演示学习 · ${type.label} · 用户确认", "${type.label}·自建")
                else previous.note
            else {
                val used = all.filter { it.pkg == incoming.pkg }.map {
                    val oldType = SkipType.of(it.skipType)
                    if (oldType != null && automaticNote(it.note, oldType) &&
                        (it.note.isBlank() || "已确认" in it.note || "用户确认" in it.note)) "${oldType.label}·自建"
                    else it.note.replace(" ", "")
                }.toSet()
                var index = 1
                while ("${type.label}·自建${if (index == 1) "" else index}" in used) index++
                "${type.label}·自建${if (index == 1) "" else index}"
            }
        } else incoming.note
        val targetId = snapshotTargetId(incoming)
        // An older rule may have been edited to a different target without changing its ID.
        // Never silently overwrite it merely because its historical ID matches this new target.
        val id = previous?.id ?: if (all.none { it.pkg == incoming.pkg && it.id == targetId }) targetId
            else "$targetId:${java.util.UUID.randomUUID()}"
        val raw = parse(incoming.nativeRuleJson ?: load(fromModels(listOf(incoming))).models.single().nativeRuleJson!!)
        val origins = (previous?.nativeRuleJson?.let(::parse)?.get(META)?.jsonObject
            ?.get("snapshotOrigins")?.jsonArray.orEmpty().map { it.jsonPrimitive.content } +
            listOfNotNull(previous?.let(::snapshotOrigin), snapshotOrigin(incoming))).distinct()
        val meta = JsonObject((raw[META] as? JsonObject).orEmpty() +
            ("snapshotOrigins" to JsonArray(origins.map(::JsonPrimitive))))
        val group = previous?.nativeGroupJson ?: incoming.nativeGroupJson
        val groupKey = group?.let(::parse)?.get("key")
        val usedKeys = all.filter { it.pkg == incoming.pkg && it.nativeGroupJson?.let(::parse)?.get("key") == groupKey }
            .mapNotNull { it.key }.toSet()
        var keyValue = previous?.key ?: id.hashCode()
        if (previous == null) while (keyValue in usedKeys) keyValue++
        val base = incoming.copy(id = id, note = note, createdAt = now,
            nativeGroupJson = group,
            nativeRuleJson = JsonObject(raw + mapOf(META to meta,
                "key" to JsonPrimitive(keyValue))).toString())
        val next = replace(root, listOf(base)) { it.pkg == base.pkg && it.id == base.id }
        return SnapshotSave(next, load(next).models.first { it.pkg == base.pkg && it.id == base.id })
    }

    fun upsertLocal(root: JsonObject, rule: Rule, now: Long = System.currentTimeMillis()): JsonObject {
        require(rule.source == RuleSource.USER || rule.source == RuleSource.LEARNED)
        fun same(old: Rule) = old.pkg == rule.pkg && old.id == rule.id && old.source == rule.source
        val old = load(root).models.firstOrNull(::same)
        val created = if (old == null) now else old.creationTime
        return replace(root, listOf(rule.copy(createdAt = created)), ::same)
    }

    /** Only addressed entries change; untouched JSON, order and unknown fields survive. */
    fun replace(root: JsonObject, incoming: List<Rule>, remove: (Rule) -> Boolean): JsonObject {
        val loaded = load(root)
        val ids = loaded.models.filter(remove).mapTo(hashSetOf()) { it.pkg to it.id }
        if (ids.isEmpty() && incoming.isEmpty()) return root
        val additions = fromModels(incoming)
        fun updateGroups(pkg: String, oldGroups: List<JsonElement>, newGroups: List<JsonElement>): JsonArray {
            val pending = newGroups.associate { g -> g.jsonObject.getValue("key") to g.jsonObject }.toMutableMap()
            val result = oldGroups.mapNotNull { g ->
                val group = g.jsonObject
                val key = group.getValue("key")
                val added = pending.remove(key)
                require(added == null || JsonObject(group - "rules") == JsonObject(added - "rules")) { "导入分组 key 冲突：$pkg/$key" }
                val remaining = list(added?.get("rules")).toMutableList()
                var changed = false
                val rules = list(group["rules"]).mapIndexedNotNull { index, entry ->
                    val model = loaded.models.firstOrNull { it.pkg == pkg && it.groupKey == key.jsonPrimitive.int && it.nativeRuleIndex == index }
                    if (model == null || pkg to model.id !in ids) entry else {
                        changed = true
                        val replacement = remaining.indexOfFirst { ruleObject(it)[META]?.jsonObject?.get("id")?.jsonPrimitive?.content == model.id }
                        if (replacement < 0) null else remaining.removeAt(replacement)
                    }
                } + remaining
                if (!changed && added == null) group
                else if (rules.isEmpty()) null else JsonObject(group + ("rules" to JsonArray(rules)))
            } + pending.values
            return JsonArray(result)
        }
        val pendingApps = list(additions["apps"]).associate { a -> a.jsonObject.getValue("id") to a.jsonObject }.toMutableMap()
        val apps = list(root["apps"]).map { a ->
            val app = a.jsonObject
            val pkg = app.getValue("id")
            val added = pendingApps.remove(pkg)
            JsonObject(app + ("groups" to updateGroups(pkg.jsonPrimitive.content, list(app["groups"]), list(added?.get("groups")))))
        } + pendingApps.values
        val result = root.toMutableMap()
        if (root["apps"] != null || apps.isNotEmpty()) result["apps"] = JsonArray(apps)
        if (root["globalGroups"] != null || list(additions["globalGroups"]).isNotEmpty())
            result["globalGroups"] = updateGroups("", list(root["globalGroups"]), list(additions["globalGroups"]))
        val next = JsonObject(result)
        val validated = load(next)
        // Removing a bound prerequisite must not turn its successor into an unconditional action.
        val beforeApps = loaded.subscription.apps.associate { it.id to it.groups }
        for ((pkg, groups) in validated.subscription.apps.map { it.id to it.groups } + listOf("" to validated.subscription.globalGroups)) {
            val before = if (pkg.isEmpty()) loaded.subscription.globalGroups else beforeApps[pkg].orEmpty()
            for (group in groups) {
                val oldGroup = before.firstOrNull { it.key == group.key } ?: continue
                fun keys(all: List<RawSubscription.RawGroupProps>, own: RawSubscription.RawGroupProps): Set<Int> =
                    all.filter { it.key == own.key || it.key in own.scopeKeys.orEmpty() }
                        .flatMap { it.rules }.mapNotNull { it.key }.toSet()
                val previousKeys = keys(before, oldGroup)
                val currentKeys = keys(groups, group)
                val references = group.rules.flatMap { rule -> rule.preKeys.orEmpty() +
                    listOfNotNull(rule.actionMaximumKey ?: group.actionMaximumKey, rule.actionCdKey ?: group.actionCdKey) }
                require(references.none { it in previousKeys && it !in currentKeys }) {
                    "不能删除仍被前置或共享状态引用的规则：$pkg/${group.key}，请同时处理后继规则"
                }
            }
        }
        return next
    }
}
