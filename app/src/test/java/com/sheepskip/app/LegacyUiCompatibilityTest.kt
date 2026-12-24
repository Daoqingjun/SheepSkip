package com.sheepskip.app

import com.sheepskip.app.ui.UiCompatibility
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class LegacyUiCompatibilityTest {
    @Test fun androidNineAndTenAlwaysUseTheCompatibilityRenderer() {
        for (sdk in listOf(24, 25, 26, 27, 28, 29, 30)) {
            assertFalse("API $sdk", UiCompatibility.blurEnabled(sdk, true))
            assertFalse("API $sdk", UiCompatibility.glassEnabled(sdk, true))
        }
    }

    @Test fun newerSystemsKeepSupportedEffectsAndRespectUserChoice() {
        for (sdk in 31..37) {
            assertTrue(UiCompatibility.blurEnabled(sdk, true))
            assertFalse(UiCompatibility.blurEnabled(sdk, false))
            assertEquals(sdk >= 33, UiCompatibility.glassEnabled(sdk, true))
            assertFalse(UiCompatibility.glassEnabled(sdk, false))
        }
    }

    @Test fun sourceCaptureAndEffectStylesAreNotCreatedOnTheCompatibilityBranch() {
        val root = File("src/main/java/com/sheepskip/app")
        val glass = root.resolve("ui/Glass.kt").readText()
        val capture = glass.substringAfter("internal fun Modifier.compatHazeSource(")
            .substringBefore("/**")
        assertTrue(capture.contains("UiCompatibility.blurEnabled(android.os.Build.VERSION.SDK_INT, true)"))
        assertTrue(capture.contains("else this"))
        val panel = glass.substringAfter("fun LSGlassPanel(").substringBefore("fun LSGlassPill(")
        assertTrue(panel.indexOf("if (!UiCompatibility.glassEnabled(") < panel.indexOf("GlassStyle.regular"))
        assertTrue(panel.contains("content = content") && panel.contains("return"))
        val main = root.resolve("MainActivity.kt").readText()
        assertTrue(main.contains("UiCompatibility.blurEnabled(android.os.Build.VERSION.SDK_INT, settings.glassBlur)"))
        for (name in listOf("MainActivity.kt", "ui/CollapsingHeader.kt", "ui/pages/AppsPage.kt")) {
            val source = root.resolve(name).readText()
            assertTrue(name, source.contains("compatHazeSource("))
            assertFalse(name, source.contains(".hazeSource("))
        }
        assertTrue(root.resolve("ui/CollapsingHeader.kt").readText().contains("val style = if (blur) remember("))
        assertTrue(root.resolve("ui/FloatingNav.kt").readText().contains("val blurStyle = if (blurEnabled) remember"))
        assertTrue(glass.contains("val style = if (blurEnabled) remember("))
    }

    @Test fun oldDisplaysAndAppearanceControlsUseVersionSpecificBranches() {
        val root = File("src/main/java/com/sheepskip/app/ui")
        val device = root.resolve("DeviceInfo.kt").readText()
        assertTrue(device.indexOf("Build.VERSION.SDK_INT >= 30") < device.indexOf("context.display"))
        assertTrue(device.contains("?.defaultDisplay"))
        assertTrue(device.contains("display?.refreshRate"))
        val appearance = root.resolve("pages/AboutPage.kt").readText()
        assertTrue(appearance.contains("当前系统使用兼容显示，不启用实时模糊"))
        assertTrue(appearance.contains("interactive = blurSupported"))
    }
}
