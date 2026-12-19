package com.sheepskip.app.data

import android.content.SharedPreferences
import com.sheepskip.app.engine.ForegroundUpdateChecks
import com.sheepskip.app.engine.Rule
import com.sheepskip.app.engine.RuleCategory
import com.sheepskip.app.engine.RuleSource
import com.sheepskip.app.engine.SkipType
import org.junit.Assert.*
import org.junit.Test

/**
 * 阶段 5：辅助组开关隔离 + 辅助非开屏默认关 + 手动批量更新状态机。
 * AC-016~021 / AC-054 / AC-055 / AC-056。
 */
class AuxUpdateFlowTest {
    private val app = "com.example.aux"

    private fun settings(prefs: SharedPreferences = preferences()) =
        Settings(prefs, SELF, hasDedicatedSplash = { false }, subscribedTypeDefault = { null })
            .also { it.setAppEnabled(app, true) }

    private fun rule(
        group: String = "行为类-自动点击",
        type: String = SkipType.FEATURE.key,
        defaultEnabled: Boolean? = true,
        sourceKey: String? = "aux:seed-666",
    ) = Rule(
        id = "${if (sourceKey == null) "gkd" else "gkdaux"}:$app:1:0",
        source = RuleSource.GKD,
        category = RuleCategory.INAPP,
        pkg = app,
        matchSelector = "[text=\"x\"]",
        groupName = group,
        skipType = type,
        defaultEnabled = defaultEnabled,
        nativeSourceKey = sourceKey,
    )

    @Test fun auxNonSplashRuleIsDefaultOffEvenWhenSubscriptionMarksDefaultEnabled() {
        val s = settings()
        val aux = rule()
        // 辅助源 + 非开屏 + defaultEnabled=true：不得因 defaultEnabled 被开闸
        assertFalse(s.isRuleGroupEnabled(app, aux))
        // 主订阅同名组、同类型、同 defaultEnabled 不受影响：仍按主分支默认开
        val main = rule(sourceKey = null)
        assertTrue(s.isRuleGroupEnabled(app, main))
    }

    @Test fun auxNonSplashRuleRequiresItsOwnGroupAndIgnoresMainTypeSwitch() {
        val s = settings()
        val aux = rule()
        assertFalse(s.isRuleGroupEnabled(app, aux))
        s.setAuxGroupEnabled(app, "aux:seed-666", "行为类-自动点击", true)
        assertTrue(s.isRuleGroupEnabled(app, aux))
        // 撤回组开关后关闭
        s.setAuxGroupEnabled(app, "aux:seed-666", "行为类-自动点击", false)
        assertFalse(s.isRuleGroupEnabled(app, aux))
        // 主源类别开启不能授权未选择的辅助组，包含订阅默认开与默认关两种情况。
        val fresh = settings()
        fresh.setTypeEnabled(app, SkipType.FEATURE.key, true)
        assertFalse(fresh.isRuleGroupEnabled(app, aux))
        assertFalse(fresh.isRuleGroupEnabled(app, aux.copy(defaultEnabled = false)))
        fresh.setTypeGlobal(SkipType.FEATURE.key, true)
        assertFalse(fresh.isRuleGroupEnabled(app, aux))
        fresh.setAuxGroupEnabled(app, "aux:seed-666", aux.groupName, true)
        assertTrue(fresh.isRuleGroupEnabled(app, aux.copy(defaultEnabled = false)))
        fresh.setTypeEnabled(app, SkipType.FEATURE.key, false)
        assertFalse(fresh.isRuleGroupEnabled(app, aux))
    }

    @Test fun auxGroupSwitchNeverLeaksIntoMainSameNameGroup() {
        val s = settings()
        val aux = rule(group = "开屏辅助组", type = SkipType.FEATURE.key, sourceKey = "aux:seed-666")
        val main = rule(group = "开屏辅助组", type = SkipType.FEATURE.key, sourceKey = null)
        // 关掉辅助源同名组
        s.setAuxGroupEnabled(app, "aux:seed-666", "开屏辅助组", false)
        assertFalse(s.isRuleGroupEnabled(app, aux))
        assertTrue(s.isRuleGroupEnabled(app, main))
        // 关掉主订阅同名组，不影响辅助源（辅助源此时已被自身开关关，先打开它）
        s.setAuxGroupEnabled(app, "aux:seed-666", "开屏辅助组", true)
        s.setGroupEnabled(app, "开屏辅助组", false)
        assertFalse(s.isRuleGroupEnabled(app, main))
        assertTrue(s.isRuleGroupEnabled(app, aux))
    }

    @Test fun auxSplashRuleStillFollowsDefaultOn() {
        val s = settings()
        val auxSplash = rule(type = SkipType.SPLASH.key)
        assertTrue(s.isRuleGroupEnabled(app, auxSplash))
    }

    @Test fun sourceUpdateStateCarriesAllUiFields() {
        val state = ForegroundUpdateChecks.SourceUpdateState("seed-666", "mirrored", "ok", 406, true)
        assertEquals("seed-666", state.key)
        assertEquals("mirrored", state.status)
        assertEquals("ok", state.message)
        assertEquals(406, state.version)
        assertTrue(state.usedMirror)
        val minimal = ForegroundUpdateChecks.SourceUpdateState("main", "up_to_date", "", 661)
        assertFalse(minimal.usedMirror)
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
        editor.putInt("types_default_v", Settings.TYPE_DEFAULT_VERSION).commit()
    }

    private class MemoryPreferences : SharedPreferences {
        private val values = mutableMapOf<String?, Any>()
        private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()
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
            override fun putStringSet(key: String?, v: MutableSet<String>?): SharedPreferences.Editor = apply { updates[key] = v?.toSet() }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { updates[key] = value }
            override fun remove(key: String?): SharedPreferences.Editor = apply { updates[key] = null }
            override fun clear(): SharedPreferences.Editor = apply { cleared = true }
            override fun commit(): Boolean {
                val changed = updates.keys.filter { values[it] != updates[it] }
                if (cleared) values.clear()
                updates.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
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
