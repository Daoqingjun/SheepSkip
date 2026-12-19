package com.sheepskip.app.engine

import com.sheepskip.app.data.HyperOsNotification
import com.sheepskip.app.data.HyperOsNotificationSupport
import com.sheepskip.app.data.FluidCloudPolicy
import com.sheepskip.app.data.VivoAtomicNotification
import java.io.File
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class HyperOsNotificationTest {
    @Test fun unsupportedSystemsAreBlockedWithoutConfusingColorOsAndHyperOs() {
        for (brand in listOf("Xiaomi", "Redmi", "POCO", "vivo", "iQOO")) {
            assertTrue(FluidCloudPolicy.blocked(false, false, brand, ""))
            assertTrue(FluidCloudPolicy.blocked(false, false, "", brand))
        }
        assertTrue(FluidCloudPolicy.blocked(true, false, "", ""))
        assertTrue(FluidCloudPolicy.blocked(false, true, "", ""))
        for (brand in listOf("OPPO", "OnePlus", "realme"))
            assertFalse(FluidCloudPolicy.blocked(false, false, brand, brand))
        assertEquals("该系统不支持，无法开启", FluidCloudPolicy.UNSUPPORTED)
        assertEquals("今日已跳12次", FluidCloudPolicy.countText(12))
        assertEquals("今日已跳0次", FluidCloudPolicy.countText(-1))
    }

    @Test fun expandedCardOnlyOpensAppThroughExplicitViewActionAndUsesCommittedCount() {
        val root = File("src/main/java/com/sheepskip/app")
        val notification = root.resolve("data/FluidCloudNotification.kt").readText()
        val build = notification.substringAfter("internal fun buildNotification(").substringBefore("private fun attachHyperOsExtras")
        assertFalse(build.contains(".setContentIntent("))
        assertEquals(2, Regex("\\.setContentTitle\\(text\\)").findAll(build).count())
        assertTrue(build.contains("\"查看\", intent"))
        assertTrue(build.contains("FluidCloudPolicy.countText(today)"))
        assertTrue(build.contains("skipPeriodKeys(System.currentTimeMillis()).day"))
        assertTrue(notification.indexOf("unsupportedSystemHint()?.let", notification.indexOf("fun show(")) <
            notification.indexOf("val requestGeneration", notification.indexOf("fun show(")))
        val settings = root.resolve("data/Settings.kt").readText().substringAfter("var fluidCloudEnabled:").substringBefore("var toastText:")
        assertTrue(settings.contains("unsupportedSystemHint() == null"))
        val about = root.resolve("ui/pages/AboutPage.kt").readText()
            .substringAfter("fun setFluidCloudEnabled(").substringBefore("if (showFluidCloudPermission)")
        assertTrue(about.indexOf("unsupportedSystemHint()") < about.indexOf("notificationPermission.launch"))
        for ((file, start) in listOf("SkipService.kt" to "private fun handleSkip(", "engine/RuleActionRecorder.kt" to "fun skip(")) {
            val action = root.resolve(file).readText().substringAfter(start)
            assertTrue(action.indexOf("settings.recordAdSkip(now)") < action.indexOf("FluidCloudNotification.show("))
            assertTrue(action.indexOf("if (!merged.isNew)") < action.indexOf("settings.recordAdSkip(now)"))
        }
    }

    @Test fun vivoDetectionAndAdmissionNeverBorrowAnUnrelatedBusinessScene() {
        assertTrue(VivoAtomicNotification.isVivoSystem("5.0", null))
        assertTrue(VivoAtomicNotification.isVivoSystem(null, "OriginOS 6"))
        assertFalse(VivoAtomicNotification.isVivoSystem(null, "ColorOS 16"))
        assertNotNull(VivoAtomicNotification.hint(""))
        assertNotNull(VivoAtomicNotification.hint("   "))
        assertNull(VivoAtomicNotification.hint("APPROVED_TOOL_SCENE"))
        val source = File("src/main/java/com/sheepskip/app/data/VivoAtomicNotification.kt").readText()
        assertFalse(source.contains("HEALTH_REGISTER") || source.contains("\"TAXI\""))
        assertTrue(source.contains("require(scene.isNotBlank())"))
        assertTrue(source.contains("putString(\"notification.superx.scene\", scene)"))
        assertTrue(source.contains("putBoolean(\"notification.superx.showNotify\", false)"))
        assertTrue(source.contains("putInt(\"notification.superx.operation\", if (updating) 1 else 0)"))
        assertTrue(source.contains("putInt(\"notification.superx.displays\", 0x100)"))
        assertTrue(source.contains("putBundle(\"notification.superx.island\""))
        assertTrue(source.contains("putBundle(\"notification.superx.capsule\""))
        assertFalse(source.contains("putInt(\"island.superx.template\""))
    }

    @Test fun vendorPostingNeverFallsThroughToLiveUpdatesOrOrdinaryBanners() {
        val source = File("src/main/java/com/sheepskip/app/data/FluidCloudNotification.kt").readText()
        val show = source.substringAfter("fun show(").substringBefore("fun cancel(")
        assertTrue(show.indexOf("if (unavailable != null)") < show.indexOf("manager.notify(ID, notification)"))
        assertTrue(show.contains("BuildConfig.XIAOMI_FOCUS_APP_ID.isBlank()"))
        assertTrue(show.contains("system.canShowFocus == false"))
        assertTrue(source.contains("if (!system.isXiaomiSystem && !vivoRom && Build.VERSION.SDK_INT >= 36"))
        assertTrue(source.contains("NotificationManager.IMPORTANCE_LOW"))
        assertTrue(source.contains("manager.cancel(VivoAtomicNotification.CANCEL_TAG, ID)"))
        assertTrue(source.contains("vivoPosted = false"))
        assertTrue(source.contains("CHANNEL = \"sheepskip_fluid_cloud\""))
        assertTrue(source.contains("ISLAND_CHANNEL = \"sheepskip_native_island_v2\""))
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("com.xiaomi.xms.APP_ID") && manifest.contains("@string/xiaomi_focus_app_id"))
    }

    @Test fun previewSeparatesPlatformConfigurationPermissionAndDeviceSupport() {
        val ready = HyperOsNotificationSupport(true, 3, true, true)
        assertNull(ready.hint(true))
        assertTrue(ready.hint(false)!!.contains("平台"))
        assertTrue(ready.copy(canShowFocus = false).hint(true)!!.contains("未允许"))
        assertTrue(ready.copy(canShowFocus = null).hint(true)!!.contains("未能确认"))
        assertTrue(ready.copy(supportsIsland = false).hint(true)!!.contains("不支持"))
        assertTrue(ready.copy(focusProtocol = 2).hint(true)!!.contains("焦点通知"))
        assertEquals("reopen", parameters()["reopen"]!!.jsonPrimitive.content)
        assertTrue(parameters()["filterWhenNoPermission"]!!.jsonPrimitive.boolean)
        assertFalse(parameters()["islandFirstFloat"]!!.jsonPrimitive.boolean)
        assertFalse(parameters()["enableFloat"]!!.jsonPrimitive.boolean)
        assertTrue(ready.hint(false)!!.contains("不发送普通横幅"))
    }

    @Test fun systemDetectionUsesRomCapabilitiesRatherThanPhoneBrandOrAndroidVersion() {
        assertTrue(HyperOsNotification.isXiaomiSystem("OS3.0", null, null, null))
        assertTrue(HyperOsNotification.isXiaomiSystem(null, "V14", null, null))
        assertTrue(HyperOsNotification.isXiaomiSystem(null, null, 3, null))
        assertTrue(HyperOsNotification.isXiaomiSystem(null, null, null, false))
        assertFalse(HyperOsNotification.isXiaomiSystem(null, null, 0, null))
    }

    @Test fun os3AndNewerUseIslandWhileOs2UsesFocusAndOs1FallsBack() {
        for (version in listOf(3, 4)) {
            val support = HyperOsNotificationSupport(true, version, true, true)
            assertTrue(support.useFocusTemplate)
            assertTrue(support.includeIsland)
        }
        val os2 = HyperOsNotificationSupport(true, 2, true, true)
        assertTrue(os2.useFocusTemplate)
        assertFalse(os2.includeIsland)
        assertFalse(HyperOsNotificationSupport(true, 1).useFocusTemplate)
        assertFalse(HyperOsNotificationSupport(false, 3, true).useFocusTemplate)
    }

    @Test fun unsupportedDeviceAndUnknownProbesRemainDifferent() {
        assertFalse(HyperOsNotificationSupport(true, 3, false).includeIsland)
        // Hidden API failure must not be mistaken for a negative feature value.
        assertTrue(HyperOsNotificationSupport(true, 3, null).includeIsland)
        assertTrue(HyperOsNotificationSupport(true).includeIsland)
        // 协议能力与权限分别记录；派发层遇到拒绝时停止，不退化普通通知。
        assertTrue(HyperOsNotificationSupport(true, 3, true, false).useFocusTemplate)
    }

    private fun parameters(text: String = "翻篇吧", island: Boolean = true) = Json.parseToJsonElement(
        HyperOsNotification.parameters("羊跳跳", text, 8, island)).jsonObject["param_v2"]!!.jsonObject

    @Test fun islandAndFocusTimeoutsUseTheirOwnUnitsAndTemplateProtocolIsNotOsVersion() {
        val p = parameters()
        assertEquals(1, p["protocol"]!!.jsonPrimitive.int)
        assertEquals(1, p["timeout"]!!.jsonPrimitive.int)
        assertEquals(8, p["param_island"]!!.jsonObject["islandTimeout"]!!.jsonPrimitive.int)
        assertEquals("sheepskip_action_tip", p["business"]!!.jsonPrimitive.content)
        assertTrue(p["param_island"]!!.jsonObject.containsKey("bigIslandArea"))
        assertTrue(p["param_island"]!!.jsonObject.containsKey("smallIslandArea"))
    }

    @Test fun os2RetainsTickerButDoesNotClaimAnIsland() {
        val p = parameters(island = false)
        assertFalse(p.containsKey("param_island"))
        assertEquals("翻篇吧", p["ticker"]!!.jsonPrimitive.content)
        assertEquals("miui.focus.pic_ticker", p["tickerPic"]!!.jsonPrimitive.content)
    }

    @Test fun userTextIsEscapedBoundedAndEveryImageReferenceMatchesItsBundleKey() {
        val text = "提示\"\n\\".repeat(400)
        val p = parameters(text)
        assertTrue(p["ticker"]!!.jsonPrimitive.content.length <= 16)
        assertTrue(p["baseInfo"]!!.jsonObject["content"]!!.jsonPrimitive.content.length <= 32)
        val encoded = HyperOsNotification.parameters("羊跳跳", text, 8, true)
        assertTrue(encoded.toByteArray(Charsets.UTF_8).size < 3072)
        val area = p["param_island"]!!.jsonObject
        val picture = area["smallIslandArea"]!!.jsonObject["picInfo"]!!.jsonObject
        assertEquals("miui.focus.pic_imageText", picture["pic"]!!.jsonPrimitive.content)
        assertEquals("miui.focus.pic_aod", p["aodPic"]!!.jsonPrimitive.content)
        assertEquals("羊跳跳", parameters("")["ticker"]!!.jsonPrimitive.content)
    }
}
