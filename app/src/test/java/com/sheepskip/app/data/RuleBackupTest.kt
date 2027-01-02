package com.sheepskip.app.data

import com.sheepskip.app.engine.GkdRuleDocument
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*
import kotlinx.serialization.json.*

class RuleBackupTest {
    private val source = """{
        id: -2, name: 'local', version: 1, apps: [
          {id: 'app.one', groups: [{key: 1, name: '弹窗', rules: [
            {key: 0, matches: '[text="关闭"]'},
            {key: 1, matches: '[text='},
            {key: 2, preKeys: [1], matches: '[text="确认"]'},
            {key: 3, matches: '[text="稍后"]'}
          ]}, {key: 2, name: '独立', rules: [{matches: '[text="跳过"]'}]}]},
          {id: false},
          {id: 'app.two', groups: [{key: 1, name: '正常', rules: [{matches: '[text="退出"]'}]}]}
        ]
    }"""

    @Test fun skipsInvalidNativeRulesAndTheirDependentSteps() {
        val parsed = RuleBackup.parseBackup(RuleBackup.Input(source), emptySet())
        assertEquals(4, parsed.models.size)
        assertEquals(setOf(0, 3), parsed.models.filter { it.pkg == "app.one" && it.groupKey == 1 }.map { it.key }.toSet())
        assertEquals(setOf("app.one" to 1), parsed.damagedGroups)
        assertTrue(parsed.issues.any { "第 2 条" in it })
        assertTrue(parsed.issues.any { "第 3 条" in it && "依赖" in it })
        assertTrue(parsed.issues.any { "第 2 个应用" in it })
    }

    @Test fun anExistingGroupConflictDoesNotBlockIndependentGroups() {
        val existing = GkdRuleDocument.parse("""{id:-2, name:'local', version:1, apps:[{id:'app.one',groups:[
            {key:1, name:'弹窗',rules:[{key:0,matches:'[text="原配置"]'},{key:1,matches:'[text="保留"]'}]},
            {key:2, name:'原分组',rules:[{matches:'[text="原按钮"]'}]}
        ]}]}""")
        val parsed = RuleBackup.parseBackup(RuleBackup.Input(source), emptySet())
        val issues = mutableListOf<String>()
        val (merged, count) = GkdRuleDocument.mergeImport(existing,
            GkdRuleDocument.parse(checkNotNull(parsed.nativeRulesText)), parsed.damagedGroups, issues)
        assertEquals(3, count)
        assertEquals(1, issues.size)
        val models = GkdRuleDocument.load(merged).models
        assertTrue(models.any { it.pkg == "app.two" })
        assertTrue(models.any { it.matchSelector.contains("保留") })
        assertTrue(models.any { it.matchSelector.contains("稍后") })
        assertFalse(models.any { it.matchSelector.contains("原配置") })
    }

    @Test fun exportIncludesBothSwitchDirectionsAndExcludesCacheAndDeviceSecrets() {
        val values = mapOf(
            "app_app.one" to false, "app_app.two" to true,
            "disabled_groups_app.one" to setOf("弹窗"), "enabled_groups_app.one" to setOf("开屏"),
            "disabled_rules" to setOf("app.one|local:app.one:1:0", "app.two|other"),
            "enabled_types" to setOf("app.one|permission"), "theme_mode" to "dark", "vibrate" to true,
            "auto_start_confirmed" to true, "sub_updated_at" to 123L, "automation_mode" to true,
        )
        val local = RuleBackupPreferences.export(values, full = false, packages = setOf("app.one"),
            localRuleKeys = setOf("app.one|local:app.one:1:0"))
        assertFalse(local.getValue("app_app.one").jsonPrimitive.boolean)
        assertFalse("app_app.two" in local)
        assertEquals(listOf("弹窗"), local.getValue("disabled_groups_app.one").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("开屏"), local.getValue("enabled_groups_app.one").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(1, local.getValue("disabled_rules").jsonArray.size)
        val problems = mutableListOf<String>()
        val decoded = RuleBackupPreferences.parse(local, full = false, problems)
        assertEquals(setOf("app.one|permission"), decoded["enabled_types"])
        assertTrue(problems.isEmpty())
        val all = RuleBackupPreferences.export(values, full = false, packages = null)
        assertTrue(all.getValue("app_app.two").jsonPrimitive.boolean)
        assertEquals(2, all.getValue("disabled_rules").jsonArray.size)
        val settings = RuleBackupPreferences.export(values, full = true, packages = null)
        assertEquals(setOf("theme_mode", "vibrate"), settings.keys)
    }

    @Test fun zipRecoversSettingsWhenTheRuleDocumentHasBrokenJson() {
        val bytes = archive("rules.json" to "{rules:[", "settings.json" to """{
            "app":"sheepskip", "formatVersion":3, "preferences":{
              "theme_mode":"dark", "toast_enabled":"false", "vibrate":true,
              "service_scope_apps":["app.one", 9]
            }
        }""")
        val parsed = RuleBackup.parseBackup(RuleBackup.readInput(bytes.inputStream()), emptySet())
        assertTrue(parsed.hasData)
        assertEquals("dark", parsed.appSettings["theme_mode"])
        assertEquals(true, parsed.appSettings["vibrate"])
        assertEquals(RuleBackupPreferences.PartialSet(setOf("app.one")), parsed.appSettings["service_scope_apps"])
        assertFalse("toast_enabled" in parsed.appSettings)
        assertTrue(parsed.issues.any { "rules.json" in it })
        assertTrue(parsed.issues.any { "toast_enabled" in it })
        assertTrue(parsed.issues.any { "service_scope_apps" in it })
    }

    @Test fun legacySwitchesAndGoodSourceDocumentsSurviveNeighboringErrors() {
        val legacy = RuleBackup.parseBackup(RuleBackup.Input("""{app:'sheepskip',formatVersion:2,
            disabledTypes:['app.one|splash',8], enabledTypes:['app.two|permission'],
            settings:{lttEnabled:false, themeMode:'light', vibrateEnabled:3}}"""), emptySet())
        assertEquals(setOf("app.one|splash"), legacy.disabledTypes)
        assertEquals(setOf("app.two|permission"), legacy.enabledTypes)
        assertEquals(false, legacy.switches["cat_ltt"])
        assertEquals("light", legacy.appSettings["theme_mode"])
        assertEquals(2, legacy.issues.size)
        val issues = mutableListOf<String>()
        val sources = BackupRuleSources.parse(buildJsonObject {
            put("history:-2", "bad syntax")
            put("aux:user-1010", """{id:7,name:'aux',version:2,apps:[{id:'app.one',groups:[
                {key:1,name:'弹窗',rules:[{matches:'[text="关闭"]'}]}]}]}""")
        }, issues)
        assertEquals(listOf("aux:user-1010"), sources.map { it.slot })
        assertTrue(issues.single().contains("history:-2"))
    }

    @Test fun damagedZipEntryDoesNotPreventReadingTheOtherEntry() {
        val bad = "unmodified-bytes-marker"
        val archive = archive("rules.json" to bad, "settings.json" to """{"app":"sheepskip","formatVersion":3,
          "preferences":{"theme_mode":"dark"}}""")
        val at = archive.toString(Charsets.ISO_8859_1).indexOf(bad)
        assertTrue(at >= 0)
        archive[at] = 'X'.code.toByte()
        val imported = RuleBackup.parseBackup(RuleBackup.readInput(archive.inputStream()), emptySet())
        assertEquals("dark", imported.appSettings["theme_mode"])
        assertTrue(imported.issues.single().contains("rules.json"))
    }

    private fun archive(vararg entries: Pair<String, String>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for ((name, text) in entries) {
                val entry = text.toByteArray()
                zip.putNextEntry(ZipEntry(name).apply {
                    method = ZipEntry.STORED
                    size = entry.size.toLong()
                    crc = CRC32().apply { update(entry) }.value
                })
                zip.write(entry)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }
}
