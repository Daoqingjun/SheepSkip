package com.sheepskip.app

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class AccessibilityShortcutTest {
    private val pkg = "com.sheepskip.app"
    private val target = "$pkg/com.google.android.accessibility.selecttospeak.SelectToSpeakService"
    private val legacy = "$pkg/com.sheepskip.app.SkipService"
    private val talkBack = "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService"

    @Test fun removesOnlyOwnTargetsAndPreservesOtherToolsInOrder() {
        assertEquals(listOf(talkBack, "other/.Service"), AccessibilityShortcut.remainingTargets(
            "$talkBack:$legacy:$target:other/.Service:$pkg/.SkipService", pkg))
    }

    @Test fun removesEveryOwnVariantWithoutMatchingSimilarPackageNames() {
        assertEquals(listOf("$pkg.other/.Service"), AccessibilityShortcut.remainingTargets(
            "$target:$target:$pkg/com.google.android.accessibility.selecttospeak.SelectToSpeakServicePrivileged:" +
                "$pkg/com.google.android.accessibility.selecttospeak.SelectToSpeakServiceCompanion:$pkg.other/.Service", pkg))
    }

    @Test fun emptyOrUnrelatedListsNeverAddAShortcut() {
        assertEquals(emptyList<String>(), AccessibilityShortcut.remainingTargets(null, pkg))
        assertEquals(emptyList<String>(), AccessibilityShortcut.remainingTargets("null:: ", pkg))
        assertEquals(listOf(talkBack), AccessibilityShortcut.remainingTargets(talkBack, pkg))
        assertEquals(emptyList<String>(), AccessibilityShortcut.remainingTargets("$target:$legacy", pkg))
    }

    @Test fun cleanupRequiresPermissionRechecksTargetsAndNeverChangesTheGlobalSwitchOrServiceList() {
        val source = File("src/main/java/com/sheepskip/app/AccessibilityShortcut.kt").readText()
        assertTrue(source.contains("!current() || !SkipService.canWriteSecure(context)"))
        assertTrue(source.contains("if (next == splitTargets(existing)) return true"))
        assertTrue(source.contains("Settings.Secure.getString(cr, KEY_TARGET) != existing"))
        assertTrue(source.contains("Settings.Secure.putString(cr, KEY_TARGET, next.joinToString(\":\"))"))
        assertTrue(source.contains("splitTargets(Settings.Secure.getString(cr, KEY_TARGET)) == next"))
        assertFalse(source.contains("Settings.Secure.putInt"))
        assertFalse(source.contains("accessibility_shortcut_enabled"))
        assertFalse(source.contains("enabled_accessibility_services"))
        assertFalse(source.contains("preparePreferredService("))
    }
}
