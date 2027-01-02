package com.sheepskip.app.engine

import com.sheepskip.app.data.RuleBackup
import java.io.File
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LttNativeImportTest {
    @Test fun nestedExportResolvesUniquePackageHashAndProducesOnlyNativeGkd() {
        val pkg = "app.test"
        val definition = buildJsonObject { put("popup_rules", JsonArray(listOf(buildJsonObject {
            put("id", "青少年模式"); put("action", "=我知道了")
        }))) }
        val export = JsonArray(listOf(buildJsonObject { put(pkg.hashCode().toString(), definition.toString()) }))
        val result = LttNativeImport.parse(JsonPrimitive(export.toString()).toString(), setOf(pkg))
        assertEquals(1, result.accepted)
        assertTrue(result.issues.isEmpty())
        val loaded = GkdRuleDocument.load(result.document)
        val raw = loaded.subscription.apps.single().groups.single().rules.single()
        assertEquals(2, raw.matches!!.size)
        assertTrue(raw.matches!!.first().contains("text*="))
        assertTrue(raw.matches!!.last().contains("text="))
        assertFalse(raw.matches!!.last().contains("desc="))
        assertEquals("click", raw.action)
        assertEquals(RuleSource.USER, loaded.models.single().source)
        assertTrue(result.document["apps"] is JsonArray)
        assertFalse(result.document.toString().contains("popup_rules"))
    }

    @Test fun ambiguousAndMissingPackageHashesAreReportedWithoutGuessing() {
        assertEquals("app.Aa".hashCode(), "app.BB".hashCode())
        val definition = """{"keywords":["跳过"]}"""
        val input = buildJsonObject {
            put("app.Aa".hashCode().toString(), definition)
            put("123", definition)
        }
        val result = LttNativeImport.parse(input.toString(), setOf("app.Aa", "app.BB"))
        assertEquals(0, result.accepted)
        assertEquals(2, result.issues.size)
        assertTrue(result.issues.any { "冲突" in it })
        assertTrue(result.issues.any { "未解析" in it })
    }

    @Test fun explicitNamesInTheSameNestedDocumentResolveHashesRegardlessOfOrder() {
        val pkg = "app.notinstalled"
        val input = JsonArray(listOf(
            buildJsonObject { put(pkg.hashCode().toString(), """{"keywords":["跳过"]}""") },
            JsonPrimitive("""{"$pkg":{"popup_rules":[{"id":"广告","action":"关闭"}]}}""")
        ))
        val result = LttNativeImport.parse(input.toString(), emptySet())
        assertEquals(2, result.accepted)
        assertTrue(result.issues.isEmpty())
        assertEquals(pkg, GkdRuleDocument.load(result.document).subscription.apps.single().id)
    }

    @Test fun sameDocumentNamesDoNotOverrideKnownPackageHashCollisions() {
        val input = """{"${"app.Aa".hashCode()}":{"keywords":["跳过"]},"app.BB":{"keywords":["关闭"]}}"""
        val result = LttNativeImport.parse(input, setOf("app.Aa"))
        assertEquals(1, result.accepted)
        assertTrue(result.issues.single().contains("冲突"))
        assertEquals("app.BB", GkdRuleDocument.load(result.document).subscription.apps.single().id)
    }

    @Test fun allRepositoryLayersSupplyExplicitUninstalledPackageCandidates() {
        fun raw(pkg: String, id: Long) = li.gkd.app.subscription.RawSubscriptionParser.parse("""{id:$id,name:'known',version:1,
            apps:[{id:'$pkg',groups:[{key:0,name:'known',rules:['[text="skip"]']}]}],globalGroups:[{key:1,name:'scope',
            apps:[{id:'app.groupScope'}],rules:[{matches:'[text="skip"]',apps:[{id:'app.ruleScope'}]}]}]}""")
        fun local(pkg: String) = GkdRuleDocument.load(GkdRuleDocument.parse(
            """{id:-2,name:'local',version:1,apps:[{id:'$pkg',groups:[{key:0,name:'known',rules:['[text="skip"]']}]}]}"""))
        val snapshot = RuleRepository.NativeSnapshot(
            listOf(RuleRepository.SourceSubscription("main", raw("app.mainOnly", 1)),
                RuleRepository.SourceSubscription("aux:test", raw("app.auxOnly", 2))),
            emptyList(), local("app.userOnly"), local("app.brandOnly"))
        val known = RuleBackup.knownPackages(snapshot)
        val packages = setOf("app.mainOnly", "app.auxOnly", "app.userOnly", "app.brandOnly",
            "app.groupScope", "app.ruleScope")
        assertEquals(packages, known)
        val input = buildJsonObject {
            for (pkg in packages) put(pkg.hashCode().toString(), """{"keywords":["跳过"]}""")
        }
        val result = LttNativeImport.parse(input.toString(), known)
        assertEquals(packages.size, result.accepted)
        assertTrue(result.issues.isEmpty())
        assertEquals(packages, GkdRuleDocument.load(result.document).subscription.apps.map { it.id }.toSet())
    }

    @Test fun txtContentAcceptsUtf8BomAndBothBomMarkedUtf16ByteOrders() {
        val input = """{"app.test":{"keywords":["跳过"]}}"""
        val expected = LttNativeImport.parse(input, emptySet()).document
        val encodings = listOf(input.toByteArray(Charsets.UTF_8),
            ("\uFEFF" + input).toByteArray(Charsets.UTF_8),
            ("\uFEFF" + input).toByteArray(Charsets.UTF_16LE),
            ("\uFEFF" + input).toByteArray(Charsets.UTF_16BE))
        for (bytes in encodings) {
            val decoded = RuleBackup.decodeDocument(bytes)
            assertEquals(input, decoded)
            assertEquals(expected, LttNativeImport.parse(decoded, emptySet()).document)
        }
        assertEquals(expected, LttNativeImport.parse("\uFEFF" + input, emptySet()).document)
        val native = GkdRuleDocument.empty().toString()
        assertEquals(GkdRuleDocument.empty(), GkdRuleDocument.parse(
            RuleBackup.decodeDocument(("\uFEFF" + native).toByteArray(Charsets.UTF_16LE))))
    }

    @Test fun emptyAndInvalidEncodedTextCannotBecomeSuccessfulImports() {
        for (bytes in listOf(byteArrayOf(), "\uFEFF \n".toByteArray(Charsets.UTF_8),
            byteArrayOf(0xC3.toByte(), 0x28), byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x7B))) {
            assertTrue(runCatching { RuleBackup.decodeDocument(bytes) }.isFailure)
        }
        assertTrue(runCatching { LttNativeImport.parse("这不是规则文本", emptySet()) }.isFailure)
    }

    @Test fun unknownServiceParameterIsStillReportedAndTheWholePackageIsRejected() {
        val result = LttNativeImport.parse("""{"com.google.android.documentsui":{
            "keywords":["跳过"],"ltt_service":true},"app.test":{"keywords":["关闭"]}}""", emptySet())
        assertEquals(1, result.accepted)
        assertTrue(result.issues.single().contains("ltt_service"))
        assertTrue(result.issues.single().contains("整包未转换"))
        assertEquals("app.test", GkdRuleDocument.load(result.document).subscription.apps.single().id)
    }

    @Test fun knownGlobalMetadataIsSkippedWithoutChangingNativeRulesOrSettings() {
        val healthy = """{"app.test":{"keywords":["跳过"]}}"""
        val settings = buildJsonObject {
            put("ltt_suggestions_a", "not JSON and not a rule")
            put("exclude_from_recents", true); put("hide_toast", true); put("toast_text", "custom")
            put("foreground_service", true); put("volume_mode", 2)
            put("is_main_switch_on", true); put("show_all_apps", true)
        }
        val result = LttNativeImport.parse(JsonArray(listOf(settings,
            JsonPrimitive(healthy))).toString(), emptySet())
        assertEquals(LttNativeImport.parse(healthy, emptySet()).document, result.document)
        assertEquals(1, result.accepted)
        assertTrue(result.issues.isEmpty())
        assertEquals(settings.size, result.notices.count { "全局设置已忽略" in it })
        for (key in settings.keys) {
            assertTrue(result.notices.any { key in it && "不迁移、不更改羊跳跳设置" in it })
            assertFalse(result.document.toString().contains(key))
        }
        val settingsOnly = LttNativeImport.parse(settings.toString(), emptySet())
        assertEquals(0, settingsOnly.accepted)
        assertTrue(settingsOnly.issues.isEmpty())
        assertTrue(GkdRuleDocument.load(settingsOnly.document).models.isEmpty())
    }

    @Test fun unknownGlobalMetadataStillRejectsTheExport() {
        for (key in listOf("ltt_suggestions_b", "future_setting", "is_main_switch_on_extra")) {
            assertTrue(runCatching { LttNativeImport.parse(
                """{"$key":true,"app.test":{"keywords":["跳过"]}}""", emptySet()) }.isFailure)
        }
    }

    @Test fun serviceOnlyEntriesAreCountedAsNoticesBeforePackageHashResolution() {
        val input = JsonArray(listOf(
            buildJsonObject { put("123", JsonPrimitive(JsonPrimitive("""{"ltt_service":true}""").toString()).toString()) },
            buildJsonObject { put("456", """{"ltt_service":false}""") },
            buildJsonObject { put("app.test", buildJsonObject { put("ltt_service", true) }) }
        ))
        val result = LttNativeImport.parse(input.toString(), emptySet())
        assertEquals(0, result.accepted)
        assertTrue(result.issues.isEmpty())
        assertTrue(GkdRuleDocument.load(result.document).models.isEmpty())
        assertTrue(result.notices.single().contains("已忽略 3 条仅含 ltt_service"))
        assertTrue(result.notices.single().contains("不更改羊跳跳服务或应用开关"))
    }

    @Test fun mixedServiceAndPopupRulesStillRejectTheWholePackageButKeepHealthyRules() {
        val result = LttNativeImport.parse("""{"app.mixed":{"ltt_service":false,
            "popup_rules":[{"id":"广告","action":"关闭"}]},
            "app.service":{"ltt_service":true},"app.test":{"keywords":["跳过"]}}""", emptySet())
        assertEquals(1, result.accepted)
        assertTrue(result.issues.single().contains("ltt_service"))
        assertTrue(result.issues.single().contains("整包未转换"))
        assertTrue(result.notices.any { "已忽略 1 条仅含 ltt_service" in it })
        assertEquals("app.test", GkdRuleDocument.load(result.document).subscription.apps.single().id)
    }

    @Test fun malformedMultipleRootExportsAreNotAutomaticallyRepaired() {
        for (input in listOf("""[{"app.test":{"keywords":["跳过"]}}]}"},[{"app.other":{"keywords":["关闭"]}}]""",
            """[{"app.test":{"keywords":["跳过"]}}][{"app.other":{"keywords":["关闭"]}}]""")) {
            assertTrue(runCatching { LttNativeImport.parse(input, emptySet()) }.isFailure)
        }
    }

    @Test fun optionalLocalRealLttExportReplaysThroughTheProductionParser() {
        val path = System.getenv("SHEEPSKIP_LTT_REPLAY_TXT")
        org.junit.Assume.assumeTrue("Optional local LTT export replay", !path.isNullOrBlank())
        val assets = File("src/main/assets")
        val sources = listOf(assets.resolve("gkd.json5"), assets.resolve("rules_brand.json")) +
            assets.resolve("auxiliary").listFiles()!!.filter { it.extension == "json5" }.sortedBy { it.name }
        val known = linkedSetOf<String>()
        for (source in sources) {
            val root = li.songe.json5.Json5.parseToJsonElement(source.readText()).jsonObject
            root["apps"]?.jsonArray.orEmpty().mapNotNullTo(known) {
                it.jsonObject["id"]?.jsonPrimitive?.contentOrNull
            }
        }
        System.getenv("SHEEPSKIP_LTT_KNOWN_PACKAGES_FILE")?.takeIf { it.isNotBlank() }?.let { packagesPath ->
            File(packagesPath).readLines().map { it.trim().removePrefix("package:").trim() }
                .filterTo(known) { it.isNotEmpty() }
        }
        val result = LttNativeImport.parse(RuleBackup.decodeDocument(File(path!!).readBytes()), known)
        val categories = result.issues.groupingBy { issue ->
            when {
                "包名哈希未解析" in issue -> "unresolved_package_hash"
                "包名哈希冲突" in issue -> "ambiguous_package_hash"
                "规则说明未定义参数" in issue -> "unsupported_package_parameters"
                "没有支持的规则字段" in issue -> "no_supported_rule_fields"
                "空覆盖列表" in issue -> "empty_keyword_override"
                "只有参数没有显式弹窗规则" in issue -> "parameters_without_popup_rules"
                "unite_popup_rules" in issue || "search_times_popup" in issue -> "unsupported_popup_execution"
                "/popup_rules/" in issue || "/keywords/" in issue || "/keywords_append/" in issue -> "invalid_rule"
                else -> "invalid_definition"
            }
        }.eachCount()
        println(buildJsonObject {
            put("replayFile", path); put("knownPackages", known.size); put("accepted", result.accepted)
            put("issueCount", result.issues.size); put("noticeCount", result.notices.size)
            put("issues", JsonArray(result.issues.map(::JsonPrimitive)))
            put("notices", JsonArray(result.notices.map(::JsonPrimitive)))
            put("issueCategories", buildJsonObject { categories.toSortedMap().forEach { (name, count) -> put(name, count) } })
        })
        assertTrue("Real export should retain supported rules", result.accepted > 0)
        assertFalse(result.issues.any { "不是带包名或包名哈希的李跳跳导出" in it || "没有识别到李跳跳应用条目" in it })
        assertEquals(result.accepted, GkdRuleDocument.load(result.document).models.size)
    }

    @Test fun safTxtImportUsesSharedContentReaderAndFreshPackageCandidates() {
        val ui = File("src/main/java/com/sheepskip/app/ui/pages/RulesPage.kt").readText()
        val launch = ui.substringAfter("    fun launchImport()").substringBefore("    LaunchedEffect(")
        assertTrue(launch.contains("Intent.ACTION_OPEN_DOCUMENT"))
        assertTrue(launch.contains("type = \"*/*\""))
        assertFalse(launch.contains("Intent.EXTRA_MIME_TYPES"))
        assertTrue(ui.contains("JSON / JSON5 / TXT"))
        assertTrue(ui.contains("RuleBackup.readDocument(context, uri)"))
        val parse = ui.substringAfter("        LaunchedEffect(importText)").substringBefore("        val p = parsed")
        assertTrue(parse.contains("withContext(Dispatchers.IO)"))
        assertTrue(parse.contains("getInstalledApplications(0)"))
        assertTrue(parse.contains("RuleBackup.knownPackages(repo.nativeSnapshot())"))
        assertFalse(parse.contains("installedApps"))
        val backup = File("src/main/java/com/sheepskip/app/data/RuleBackup.kt").readText()
        assertTrue(backup.contains("decodeDocument(readLimited(stream, MAX_DOCUMENT_BYTES))"))
        assertTrue(backup.contains("val content = text.removePrefix(\"\\uFEFF\")"))
    }

    @Test fun backAndKeywordPrefixesMapToNativeMatchesAndActions() {
        val result = LttNativeImport.parse("""{"app.test":{"popup_rules":[
            {"id":"弹窗","action":"GLOBAL_ACTION_BACK"}],"keywords":["+跳过","-关闭"]}}""", emptySet())
        val rules = GkdRuleDocument.load(result.document).subscription.apps.single().groups.flatMap { it.rules }
        assertEquals(3, rules.size)
        assertEquals("back", rules.first().action)
        assertEquals(1, rules.first().matches!!.size)
        assertTrue(rules[1].matches!!.single().contains("text^="))
        assertTrue(rules[2].matches!!.single().contains("text$="))
    }

    @Test fun documentedCompoundBoundsAndForceAreAcceptedButEmptyActionIsStillRejected() {
        val result = LttNativeImport.parse("""{"app.test":{"popup_rules":[
            {"id":"广告&推广","action":"关闭"}, {"id":"广告","action":"1,2,3,4"},
            {"id":"广告","action":""}, {"id":"安全例子","action":"取消"}]},
            "app.other":{"popup_rules":[{"id":"广告","action":"关闭"}],"click_way_popup":1}}""", emptySet())
        assertEquals(4, result.accepted)
        assertEquals(1, result.issues.size)
        assertTrue(result.issues.single().contains("空动作"))
        val other = GkdRuleDocument.load(result.document).subscription.apps.single { it.id == "app.other" }
        assertEquals("clickCenter", other.groups.single().rules.single().action)
    }

    @Test fun jsonFieldOrderDoesNotChangeImportedExecutionIdentity() {
        val first = LttNativeImport.parse("""{"app.test":{"popup_rules":[{"id":"广告","action":"关闭"}]}}""", emptySet())
        val second = LttNativeImport.parse("""{"app.test":{"popup_rules":[{"action":"关闭","id":"广告"}]}}""", emptySet())
        assertEquals(first.document, second.document)
    }

    @Test fun malformedStringsAndSelectorErrorsAreReportedPerEntry() {
        val result = LttNativeImport.parse("""{"app.test":{"keywords":[null,42,"跳过"]}}""", emptySet())
        assertEquals(1, result.accepted)
        assertEquals(2, result.issues.size)
    }

    @Test fun repeatImportHasStableKeysAndEscapesSelectorLiterals() {
        val input = buildJsonObject { put("app.test", buildJsonObject {
            put("keywords", JsonArray(listOf(JsonPrimitive("跳过\"\\test"))))
        }) }.toString()
        val first = LttNativeImport.parse(input, emptySet())
        assertEquals(1, first.accepted)
        assertEquals(first.document, LttNativeImport.parse(input, emptySet()).document)
        val merged = GkdRuleDocument.merge(first.document, first.document)
        assertEquals(1, GkdRuleDocument.load(merged).models.size)
    }
}
