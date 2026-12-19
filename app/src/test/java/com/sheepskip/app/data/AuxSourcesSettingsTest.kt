package com.sheepskip.app.data

import android.content.SharedPreferences
import com.sheepskip.app.engine.AuxSourceConfig
import com.sheepskip.app.engine.AuxSourceState
import com.sheepskip.app.engine.SubscriptionClient
import org.junit.Assert.*
import org.junit.Test

/** 辅助源配置的持久化与隔离（阶段 1）：AC-001~006 / AC-008。 */
class AuxSourcesSettingsTest {
    private fun config(key: String, id: Long = 900L) = AuxSourceConfig(
        key = key,
        name = key,
        primaryUrl = "https://example.com/$key.json5",
        mirrorUrls = listOf("https://mirror.example.com/$key.json5"),
        expectedId = id,
        expectedVersion = 1,
        cacheFile = "gkd_aux_$key.json5",
        license = "",
        attribution = "tester",
        builtin = false,
        enabled = true,
    )

    @Test fun builtinSixSourcesAreSeededWithStableKeysIdsAndVersions() {
        val settings = Settings(preferences(), SELF)
        val sources = settings.auxSources()
        assertEquals(6, sources.size)
        assertEquals(
            listOf("seed-1", "seed-233", "seed-557", "seed-666", "seed-777", "seed-825"),
            sources.map { it.config.key },
        )
        val byKey = sources.associateBy { it.config.key }
        assertEquals(557L, byKey.getValue("seed-557").config.expectedId)
        assertEquals(79, byKey.getValue("seed-557").config.expectedVersion)
        assertEquals(777L, byKey.getValue("seed-777").config.expectedId)
        assertEquals(132, byKey.getValue("seed-777").config.expectedVersion)
        assertEquals(1L, byKey.getValue("seed-1").config.expectedId)
        assertEquals(79, byKey.getValue("seed-1").config.expectedVersion)
        assertEquals(233L, byKey.getValue("seed-233").config.expectedId)
        assertEquals(72, byKey.getValue("seed-233").config.expectedVersion)
        assertEquals(825L, byKey.getValue("seed-825").config.expectedId)
        assertEquals(90, byKey.getValue("seed-825").config.expectedVersion)
        assertEquals(666L, byKey.getValue("seed-666").config.expectedId)
        assertEquals(406, byKey.getValue("seed-666").config.expectedVersion)
        assertTrue(byKey.values.all { it.config.builtin && it.config.enabled })
        assertEquals("MIT", byKey.getValue("seed-1").config.license)
        assertEquals("MIT", byKey.getValue("seed-233").config.license)
        assertEquals("SATA-2.0", byKey.getValue("seed-825").config.license)
        assertEquals("", byKey.getValue("seed-557").config.license)
        assertFalse(byKey.values.any { "MRLC" in it.config.name || it.config.expectedId == 2L })
    }

    @Test fun upgradeUsesCurrentBuiltinMetadataWithoutResettingUserChoices() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val seed = settings.auxSource("seed-777")!!
        val old = seed.copy(
            config = seed.config.copy(primaryUrl = "https://example.com/custom", mirrorUrls = emptyList(),
                enabled = false, expectedVersion = 12, license = "", attribution = "old"),
            state = AuxSourceState("updated", 123L, 124L, 31, "saved"),
        )
        val custom = old.copy(config = config("user-1000", 777L))
        val wrongId = old.copy(config = old.config.copy(key = "seed-1"))
        val nonBuiltin = old.copy(config = old.config.copy(key = "seed-233", expectedId = 233L, builtin = false))
        settings.setAuxSources(listOf(old, custom, wrongId, nonBuiltin))
        val commits = prefs.commits
        val upgraded = Settings(prefs, SELF).auxSources()
        assertEquals(listOf(wrongId, nonBuiltin, old.copy(config = old.config.copy(
            expectedVersion = 132, license = "", attribution = "Lin-arm")), custom), upgraded)
        assertEquals(commits, prefs.commits)
    }

    @Test fun retiredBuiltinIsHiddenOnUpgradeButCustom5506Survives() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val custom = settings.addAuxSource(config("custom", 5506L))
        val retired = custom.copy(config = custom.config.copy(key = "seed-5506", builtin = true),
            state = AuxSourceState(status = "updated", version = 26))
        settings.setAuxSources(settings.auxSources() + retired)
        val raw = prefs.getString("aux_sources_v1", null)
        val upgraded = Settings(prefs, SELF)
        assertNull(upgraded.auxSource("seed-5506"))
        assertEquals(custom, upgraded.auxSource(custom.config.key))
        assertEquals(6, upgraded.auxSources().count { it.config.builtin })
        assertEquals(raw, prefs.getString("aux_sources_v1", null))
        upgraded.updateAuxSourceState(custom.config.key, custom.state)
        assertFalse(prefs.getString("aux_sources_v1", "")!!.contains("seed-5506"))
    }

    @Test fun seedingHappensOnceAndNeverAppendsOnRestart() {
        val prefs = preferences()
        val first = Settings(prefs, SELF)
        assertEquals(6, first.auxSources().size)
        assertTrue(first.auxSourcesSeeded())
        // 用户接管：删到只剩一条
        first.setAuxSources(listOf(first.auxSources().first()))
        val second = Settings(prefs, SELF)
        assertEquals(1, second.auxSources().size)
        assertTrue(second.auxSourcesSeeded())
    }

    @Test fun explicitEmptyTableSurvivesRestart() {
        val prefs = preferences()
        val first = Settings(prefs, SELF)
        assertEquals(6, first.auxSources().size)
        first.setAuxSources(emptyList())
        val raw = prefs.getString("aux_sources_v1", null)
        assertEquals("[]", raw)
        val second = Settings(prefs, SELF)
        assertTrue(second.auxSources().isEmpty())
        assertTrue(second.auxSourcesSeeded())
        // 表存在但标记缺失的非正常态同样不得重播
        prefs.edit().remove("aux_sources_seeded_v1").commit()
        val third = Settings(prefs, SELF)
        assertTrue(third.auxSources().isEmpty())
        assertEquals("[]", prefs.getString("aux_sources_v1", null))
    }

    @Test fun addAndRemoveAreScopedToOneSource() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        settings.auxSources()
        val before = settings.auxSources()
        val priorRuntimeOrder = settings.runtimeAuxSources().map { it.config.key }
        assertTrue(settings.removeAuxSource("seed-557"))
        val after = settings.auxSources()
        assertEquals(5, after.size)
        assertNull(settings.auxSource("seed-557"))
        assertEquals(before.filterNot { it.config.key == "seed-557" }.map { it.config },
            after.map { it.config })
        val restarted = Settings(prefs, SELF)
        assertEquals(priorRuntimeOrder, restarted.runtimeAuxSources().map { it.config.key })
        assertEquals(before.first { it.config.key == "seed-557" }.config.expectedId,
            restarted.runtimeAuxSources().single { it.config.key == "seed-557" }.config.expectedId)
        assertFalse(settings.removeAuxSource("seed-557"))
    }

    @Test fun removeAllSyncableSeedsKeepsOfflineOrderAndGroupOverridesAcrossRestart() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val before = settings.runtimeAuxSources().map { it.config.key }
        settings.setAuxGroupEnabled("com.x", "seed-557", "开屏广告", false)
        val seed = settings.auxSource("seed-557")!!.config
        settings.auxSources().filter { com.sheepskip.app.engine.AuxSourceModels.canSync(it.config) }
            .forEach { assertTrue(settings.removeAuxSource(it.config.key)) }
        val restarted = Settings(prefs, SELF)
        assertTrue(restarted.auxSources().none { com.sheepskip.app.engine.AuxSourceModels.canSync(it.config) })
        assertEquals(before, restarted.runtimeAuxSources().map { it.config.key })
        assertEquals(false, restarted.auxGroupEnabledOverride("com.x", "seed-557", "开屏广告"))
        val restored = restarted.addAuxSource(config("again", 0).copy(primaryUrl = seed.primaryUrl))
        assertEquals(seed.key, restored.config.key)
        assertEquals(seed.expectedId, restored.config.expectedId)
        assertEquals(seed.primaryUrl, restored.config.primaryUrl)
        assertEquals("", restored.config.detachedUrlHash)
        assertEquals("", settings.runtimeAuxSources().single { it.config.key == seed.key }.config.detachedUrlHash)
        assertEquals(before, Settings(prefs, SELF).runtimeAuxSources().map { it.config.key })
    }

    @Test fun customDeletionKeepsOriginalFileAndDedupWinnerThroughOtherWritesAndReAdd() {
        val prefs = preferences()
        val s = Settings(prefs, SELF)
        val a = s.addAuxSource(config("a", 0))
        val b = s.addAuxSource(config("b", 0))
        val key = a.config.key
        fun file(k: String) = temp.root.resolve("gkd_aux_$k.json5")
        fun payload(id: Long) = """{id:$id,name:'test',version:1,apps:[{id:'sample.pkg',groups:[{key:1,name:'开屏广告',rules:[{matches:'[text="skip"]'}]}]}]}"""
        file(key).writeText(payload(900))
        file(b.config.key).writeText(payload(901))
        s.pinAuxSourceId(key, 900)
        s.updateAuxSourceState(key, AuxSourceState(status = "updated", version = 1))
        fun ids(): List<String> {
            val coverage = com.sheepskip.app.engine.AuxCoverage()
            return Settings(prefs, SELF).runtimeAuxSources().filterNot { it.config.builtin }.flatMap { source ->
                val c = source.config
                val raw = SubscriptionClient.selectAuxBase(c, file(c.key)) { error(it) } ?: return@flatMap emptyList()
                val diff = coverage.differences(raw.subscription)
                coverage.add(diff)
                com.sheepskip.app.engine.GkdNativeLoader.adapt(diff, "aux:${c.key}").byApp.values.flatten().map { it.id }
            }
        }
        val before = ids()
        assertTrue(before.single().startsWith("gkdaux:$key:"))
        assertTrue(s.removeAuxSource(key))
        assertFalse(s.removeAuxSource(key))
        assertNull(Settings(prefs, SELF).auxSource(key))
        val detached = Settings(prefs, SELF).runtimeAuxSources().single { it.config.key == key }.config
        assertEquals("", detached.primaryUrl)
        assertTrue(detached.mirrorUrls.isEmpty())
        assertTrue(detached.detachedUrlHash.isNotEmpty())
        assertFalse(com.sheepskip.app.engine.AuxSourceModels.canSync(detached))
        assertFalse(SubscriptionClient.refreshAux(detached, file(key), { error(it) }, { _, _ -> error("probe") }, { error("download") }).ok)
        assertEquals(before, ids())
        s.pinAuxSourceId(b.config.key, 901)
        s.updateAuxSourceState(b.config.key, AuxSourceState(version = 1))
        val other = s.addAuxSource(config("other", 900))
        assertNotEquals(key, other.config.key)
        assertEquals(before, ids())
        val restored = Settings(prefs, SELF).addAuxSource(config("a", 0))
        assertEquals(key, restored.config.key)
        assertEquals(900L, restored.config.expectedId)
        assertEquals(1, restored.state.version)
        assertEquals(1, Settings(prefs, SELF).runtimeAuxSources().count { it.config.key == key })
        assertEquals(payload(900), file(key).readText())
        assertEquals(before, ids())
    }

    @Test fun auxWritesNeverTouchMainSubscriptionPreferences() {
        val settings = Settings(preferences(), SELF)
        settings.subId = 667L
        settings.subVersion = 659
        settings.subUpdatedAt = 1234L
        settings.subUrl = "https://main.example/gkd.json5"
        settings.subUrlBackup = "https://backup.example/gkd.json5"
        settings.subEnabled = false
        settings.auxSources()
        settings.addAuxSource(config("user-a", 42L))
        settings.updateAuxSourceState("seed-557", AuxSourceState(status = "updated", version = 79))
        settings.setAuxGroupEnabled("com.x", "seed-557", "开屏广告", false)
        assertEquals(667L, settings.subId)
        assertEquals(659, settings.subVersion)
        assertEquals(1234L, settings.subUpdatedAt)
        assertEquals("https://main.example/gkd.json5", settings.subUrl)
        assertEquals("https://backup.example/gkd.json5", settings.subUrlBackup)
        assertFalse(settings.subEnabled)
    }

    @Test fun stateUpdateCommitsButDoesNotBump() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        settings.auxSources() // 播种：只在这里 bump 一次
        val revision = settings.revision.intValue
        val commits = prefs.commits
        settings.updateAuxSourceState("seed-557", AuxSourceState(status = "updated", version = 79))
        assertEquals(revision, settings.revision.intValue)
        assertTrue(prefs.commits > commits)
        assertEquals("updated", settings.auxSource("seed-557")!!.state.status)
        assertEquals(79, settings.auxSource("seed-557")!!.state.version)
        // 配置变更则必须 bump
        val afterState = settings.revision.intValue
        settings.setAuxSources(settings.auxSources().drop(1))
        assertEquals(afterState + 1, settings.revision.intValue)
    }

    @Test fun pinCustomSourceIdPersistsOnlyOnceAndKeepsState() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val key = settings.addAuxSource(config("custom", 0L)).config.key
        settings.updateAuxSourceState(key, AuxSourceState(status = "updated", version = 2))
        val before = settings.auxSource(key)!!
        val revision = settings.revision.intValue
        val commits = prefs.commits
        settings.pinAuxSourceId(key, 1234L)
        settings.pinAuxSourceId(key, 1234L)
        settings.pinAuxSourceId(key, 5678L)
        assertEquals(revision + 1, settings.revision.intValue)
        assertEquals(commits + 1, prefs.commits)
        assertEquals(before.copy(config = before.config.copy(expectedId = 1234L)), Settings(prefs, SELF).auxSource(key))
    }

    @Test fun pinIgnoresBuiltinMissingAndInvalidIdsWithoutWriting() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val initial = prefs.commits
        settings.pinAuxSourceId("missing", 1234L)
        assertEquals(initial, prefs.commits)
        val builtin = settings.auxSources().first()
        settings.setAuxSources(listOf(builtin.copy(config = builtin.config.copy(expectedId = 0L))))
        val key = settings.addAuxSource(config("custom", 0L)).config.key
        val revision = settings.revision.intValue
        val commits = prefs.commits
        for (other in listOf("", "missing", builtin.config.key)) settings.pinAuxSourceId(other, 1234L)
        settings.pinAuxSourceId(key, 0L)
        settings.pinAuxSourceId(key, -1L)
        assertEquals(revision, settings.revision.intValue)
        assertEquals(commits, prefs.commits)
    }

    @get:org.junit.Rule val temp = org.junit.rules.TemporaryFolder()

    @Test fun migrationRetainsIdentityAndUsesOnlyConfirmedEndpointAfterRestart() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val old = settings.addAuxSource(config("original")).config
        val key = old.key
        val url = "https://new.example.org/path/rules.json5"
        fun current() = Settings(prefs, SELF).auxSource(key)!!.config
        val file = temp.root.resolve("gkd_aux_$key.json5")
        val text = """{id:900,name:'a',version:2,checkUpdateUrl:'https://old.example.org/check',apps:[{id:'a.b',groups:[{key:1,name:'a',rules:'[text="a"]'}]}]}"""
        file.writeText(text)
        assertTrue(settings.updateAuxSourceAddress(key, "", url))
        assertEquals(old.copy(primaryUrl = url, mirrorUrls = emptyList(), addressChanged = true), current())
        settings.acknowledgeAuxAddress(key, old.primaryUrl, "")
        assertTrue(current().addressChanged)
        val same = SubscriptionClient.refreshAux(current(), file, { error(it) }, { _, _ -> throw AssertionError("old probe") }) {
            assertEquals(url, it)
            text.replace("https://old.example.org/check", "version.json")
        }
        assertTrue(same.message, same.ok && !same.updated)
        settings.acknowledgeAuxAddress(key, same.usedUrl, same.checkEndpoint)
        assertFalse(current().addressChanged)
        assertTrue(settings.updateAuxSourceAddress(key, "new name", url))
        val probe = SubscriptionClient.refreshAux(current(), file, { error(it) }, { endpoint, identity ->
            assertEquals("https://new.example.org/path/version.json", endpoint)
            SubscriptionClient.VersionCheck(identity.id, identity.version, false, "", endpoint)
        }) { throw AssertionError("unnecessary download") }
        assertTrue(probe.ok && !probe.updated)
        settings.acknowledgeAuxAddress(key, url, "")
        assertEquals("", current().migratedEndpoint)
        val wrong = SubscriptionClient.refreshAux(current(), file, { error(it) }, { _, _ -> throw AssertionError("stale endpoint") }) {
            text.replace("id:900", "id:901")
        }
        assertEquals("identity_mismatch", wrong.status)
        assertEquals(text, file.readText())
        assertTrue(settings.removeAuxSource(key))
        assertFalse(settings.updateAuxSourceAddress(key, "", url))
        val restored = settings.addAuxSource(old.copy(primaryUrl = url)).config
        assertEquals(key, restored.key)
        assertTrue(restored.addressChanged)
        assertNull(restored.migratedEndpoint)
    }

    @Test fun onlySyncableSourcesAcceptDistinctWebAddresses() {
        val settings = Settings(preferences(), SELF)
        val url = "https://new.example.org/rules"
        assertFalse(settings.updateAuxSourceAddress("seed-666", "", url))
        assertTrue(settings.updateAuxSourceAddress("seed-777", "", url))
        assertFalse(settings.updateAuxSourceAddress("seed-557", "", url))
        for (bad in listOf("", "file:///test", "https:///empty", "ftp://example.org")) {
            assertFalse(settings.updateAuxSourceAddress("seed-777", "", bad))
        }
        assertEquals(url, settings.auxSource("seed-777")!!.config.primaryUrl)
    }

    @Test fun pinnedCustomSourceRejectsDifferentIdAfterCacheLoss() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val key = settings.addAuxSource(config("custom", 0L)).config.key
        val file = temp.root.resolve("gkd_aux_$key.json5")
        fun refresh(id: Long) = SubscriptionClient.refreshAux(Settings(prefs, SELF).auxSource(key)!!.config, file,
            { throw AssertionError(it) }, { url, _ -> throw AssertionError(url) }, {
                """{id:$id,name:'test',version:1,apps:[{id:'sample.pkg',groups:[{key:1,name:'开屏广告',rules:[{matches:'[text="skip"]'}]}]}]}"""
            })
        val first = refresh(1234L)
        assertTrue(first.message, first.ok && first.updated)
        // JVM 版无 Context，显式执行 Android refreshAux 包装层的持久化步骤。
        settings.pinAuxSourceId(key, first.id)
        settings.updateAuxSourceState(key, AuxSourceState(status = first.status, version = first.version))
        val saved = Settings(prefs, SELF).auxSource(key)!!
        assertEquals(1234L, saved.config.expectedId)
        assertEquals(1, saved.state.version)
        assertEquals("updated", saved.state.status)
        assertTrue(file.delete())
        val rejected = refresh(5678L)
        assertEquals("identity_mismatch", rejected.status)
        assertFalse(rejected.ok || rejected.updated || file.exists())
        file.writeText("{broken")
        val afterCorruption = refresh(5678L)
        assertEquals("identity_mismatch", afterCorruption.status)
        assertFalse(afterCorruption.ok || afterCorruption.updated)
        assertEquals("{broken", file.readText())
        assertTrue(refresh(1234L).updated)
        assertEquals(1234L, Settings(prefs, SELF).auxSource(key)!!.config.expectedId)
    }

    @Test fun legacyCustomSourceCanPinFromSameVersionCacheWithoutUsingBuiltinWithSameId() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val key = settings.addAuxSource(config("legacy", 0L)).config.key
        val builtin = settings.auxSource("seed-1")!!
        val file = temp.root.resolve("gkd_aux_$key.json5")
        val text = """{id:1,name:'legacy',version:3,apps:[{id:'sample.pkg',groups:[{key:1,name:'开屏广告',rules:[{matches:'[text="skip"]'}]}]}]}"""
        file.writeText(text)
        assertTrue(file.setLastModified(1_600_000_000_000L))
        val stamp = file.lastModified()
        val result = SubscriptionClient.refreshAux(settings.auxSource(key)!!.config, file,
            { throw AssertionError(it) }, { url, _ -> throw AssertionError(url) }, { text })
        assertTrue(result.message, result.ok && !result.updated)
        assertEquals(3, result.version)
        settings.pinAuxSourceId(key, result.id)
        val restarted = Settings(prefs, SELF)
        assertEquals(1L, restarted.auxSource(key)!!.config.expectedId)
        assertEquals(builtin, restarted.auxSource("seed-1"))
        assertEquals(stamp, file.lastModified())
        assertEquals(text, file.readText())
    }

    @Test fun addedSourcesGetMonotonicUserKeysThatAreNeverReused() {
        val settings = Settings(preferences(), SELF)
        settings.auxSources()
        assertEquals("user-1000", settings.addAuxSource(config("a")).config.key)
        assertEquals("user-1001", settings.addAuxSource(config("b")).config.key)
        assertTrue(settings.removeAuxSource("user-1000"))
        assertEquals("user-1002", settings.addAuxSource(config("c")).config.key)
    }

    @Test fun auxGroupSwitchesAreNamespacedApartFromMainAndOtherSources() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        settings.auxSources()
        settings.setAuxGroupEnabled("com.x", "seed-557", "开屏广告", false)
        assertEquals(false, settings.auxGroupEnabledOverride("com.x", "seed-557", "开屏广告"))
        assertNull(settings.auxGroupEnabledOverride("com.x", "seed-666", "开屏广告"))
        assertNull(settings.auxGroupEnabledOverride("com.y", "seed-557", "开屏广告"))
        // 主订阅的纯组名命名空间不受影响
        assertNull(settings.groupEnabledOverride("com.x", "开屏广告"))
        assertTrue(prefs.getStringSet("aux_disabled_groups_com.x", mutableSetOf<String>())!!
            .contains("seed-557|开屏广告"))
        settings.setAuxGroupEnabled("com.x", "seed-557", "开屏广告", true)
        assertEquals(true, settings.auxGroupEnabledOverride("com.x", "seed-557", "开屏广告"))
        assertNull(settings.auxGroupEnabledOverride("com.x", "seed-666", "开屏广告"))
    }

    private fun preferences(): MemoryPreferences = MemoryPreferences().apply {
        val editor = edit()
        listOf(
            "run_log_default_off_v1", "groups_scoped_v1", "brand_adapt_v5",
            "brand_adapt_on_v1", "brand_adapt_v2", "brand_adapt_v3",
            "big_category_off_v1", "groups_reset_v2", "brand_adapt_rev3",
            "brand_pos_enable_rev1", "fallback_on_rev1", "self_whitelisted_v1",
            "whitelist_no_wechat_v1", "whitelist_no_camera_v1",
        ).forEach { editor.putBoolean(it, true) }
        (5..13).forEach { editor.putBoolean("brand_pos_rev$it", true) }
        editor.putInt("types_default_v", Settings.TYPE_DEFAULT_VERSION).commit()
    }

    private class MemoryPreferences : SharedPreferences {
        private val values = mutableMapOf<String?, Any>()
        private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()
        var commits = 0
            private set

        override fun getAll(): MutableMap<String?, *> = HashMap(values)
        override fun getString(key: String?, defValue: String?): String? = values[key] as String? ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as Set<String>?)?.toMutableSet() ?: defValues?.toMutableSet()
        override fun getInt(key: String?, defValue: Int): Int = values[key] as Int? ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as Long? ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as Float? ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as Boolean? ?: defValue
        override fun contains(key: String?): Boolean = key in values
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.add(listener)
        }
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            listeners.remove(listener)
        }

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = mutableMapOf<String?, Any?>()
            private var cleared = false
            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { updates[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { updates[key] = value }
            override fun remove(key: String?): SharedPreferences.Editor = apply { updates[key] = null }
            override fun clear(): SharedPreferences.Editor = apply { cleared = true }
            override fun commit(): Boolean {
                val changed = updates.keys.filter { values[it] != updates[it] }
                if (cleared) values.clear()
                updates.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
                commits++
                changed.forEach { key -> listeners.toList().forEach { it.onSharedPreferenceChanged(this@MemoryPreferences, key) } }
                return true
            }
            override fun apply() { commit() }
        }
    }

    companion object {
        private const val SELF = "com.sheepskip.app"
    }
}
