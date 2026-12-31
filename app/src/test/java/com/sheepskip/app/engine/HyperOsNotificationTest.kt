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
    @Test fun xiaomiXaDoesNotRequirePlatformConfigurationForLocalNotification() {
        assertFalse(FluidCloudPolicy.usesBanner(true, false, "Xiaomi", "Redmi", false))
        for (brand in listOf("Xiaomi", "Redmi", "POCO")) {
            assertFalse(FluidCloudPolicy.usesBanner(false, false, brand, "", false))
            assertFalse(FluidCloudPolicy.usesBanner(false, false, "", brand, false))
        }
        val source = File("src/main/java/com/sheepskip/app/data/FluidCloudNotification.kt").readText()
        assertFalse(source.contains("BuildConfig.XIAOMI_FOCUS_APP_ID"))
        val detection = source.substringAfter("private val xiaomiRom by lazy {").substringBefore("private fun systemProperty")
        assertTrue(detection.contains("Build.MANUFACTURER, Build.BRAND"))
        assertTrue(detection.contains("setOf(\"xiaomi\", \"redmi\", \"poco\")"))
    }

    @Test fun xiaomiXaCapabilityProbesAreDiagnosticRatherThanTemplateGates() {
        for (protocol in listOf(null, 1, 2, 3, 4)) {
            for (island in listOf(null, false, true)) {
                for (focus in listOf(null, false, true)) {
                    val system = HyperOsNotificationSupport(true, protocol, island, focus)
                    assertTrue(system.useFocusTemplate)
                    assertTrue(system.includeIsland)
                }
            }
        }
        val show = File("src/main/java/com/sheepskip/app/data/FluidCloudNotification.kt").readText()
            .substringAfter("fun show(").substringBefore("fun cancel(")
        val gate = show.substringAfter("val unavailable = when {").substringBefore("if (unavailable != null)")
        assertFalse(gate.contains("system.isXiaomiSystem"))
        assertTrue(show.contains("if (requestGeneration != generation) return@launch"))
        assertTrue(show.indexOf("getBoolean(\"fluid_cloud_enabled\", false)") < show.indexOf("manager.notify(ID, notification)"))
        assertTrue(show.indexOf("NotificationManager.IMPORTANCE_NONE") < show.indexOf("manager.notify(ID, notification)"))
    }

    @Test fun xiaomiXaLiveAndBaselineBothCarryFocusAndPromotionRequests() {
        val source = File("src/main/java/com/sheepskip/app/data/FluidCloudNotification.kt").readText()
        val build = source.substringAfter("internal fun buildNotification(").substringBefore("private fun attachHyperOsExtras")
        assertTrue(build.contains("if (!usesBanner() && !vivoRom && Build.VERSION.SDK_INT >= 36 && supportsLiveUpdate)"))
        assertTrue(build.contains("Notification.Builder(context, channel(system))"))
        assertEquals(2, Regex(Regex.escape("attachHyperOsExtras(context, this, text, system.includeIsland)")).findAll(build).count())
        assertEquals(2, Regex(Regex.escape("extras.putBoolean(\"android.requestPromotedOngoing\", true)")).findAll(build).count())
        assertTrue(build.contains("if (!system.isXiaomiSystem) throw it"))
        assertTrue(build.contains("builder.setStyle(Notification.BigTextStyle().bigText(body))"))
        val attach = source.substringAfter("private fun attachHyperOsExtras")
        assertTrue(attach.contains("runCatching {") && attach.contains(".onFailure { RunLog.w("))
        val settings = source.substringAfter("fun openSettings(").substringBefore("fun show(")
        assertFalse(settings.contains("xiaomiRom ||"))
    }

    @Test fun xiaomiXaTemplateAllowsSystemFallbackAndUsesUpstreamFloatFlags() {
        val template = parameters()
        assertTrue(template["islandFirstFloat"]!!.jsonPrimitive.boolean)
        assertTrue(template["enableFloat"]!!.jsonPrimitive.boolean)
        assertFalse(template.containsKey("filterWhenNoPermission"))
        assertFalse(template.containsKey("reopen"))
    }

    @Test fun xiaomiXaUsesSeparateDefaultChannelWithoutResettingUserSettings() {
        val source = File("src/main/java/com/sheepskip/app/data/FluidCloudNotification.kt").readText()
        assertTrue(source.contains("system.isXiaomiSystem -> XIAOMI_CHANNEL"))
        assertTrue(source.contains("system.isXiaomiSystem -> NotificationManager.IMPORTANCE_DEFAULT"))
        assertFalse(source.contains("deleteNotificationChannel"))
        assertTrue(source.contains("val xiaomiLegacyBlocked = system.isXiaomiSystem"))
        assertTrue(source.contains("listOf(BANNER_CHANNEL, ISLAND_CHANNEL).any {"))
        assertTrue(source.contains("xiaomiLegacyBlocked -> NotificationManager.IMPORTANCE_NONE"))
        assertTrue(source.contains("internal const val XIAOMI_CHANNEL = \"sheepskip_xiaomi_action_tip\""))
    }

    @Test fun vivoKeepsBannerFallbackUnlessConfiguredAndOtherSystemsStayUnchanged() {
        assertTrue(FluidCloudPolicy.usesBanner(false, true, "", "", false))
        assertFalse(FluidCloudPolicy.usesBanner(false, true, "", "", true))
        for (brand in listOf("vivo", "iQOO")) {
            assertTrue(FluidCloudPolicy.usesBanner(false, false, brand, "", false))
            assertTrue(FluidCloudPolicy.usesBanner(false, false, "", brand, false))
        }
        for (brand in listOf("OPPO", "OnePlus", "realme", "Google", "HONOR")) {
            assertFalse(FluidCloudPolicy.usesBanner(false, false, brand, brand, false))
        }
        assertEquals("应用未入驻该生态开发者，系统会降级为通知横幅", FluidCloudPolicy.BANNER_HINT)
        assertEquals(5_000L, FluidCloudPolicy.BANNER_HINT_MS)
        assertEquals("今日已跳12次", FluidCloudPolicy.countText(12))
        assertEquals("今日已跳0次", FluidCloudPolicy.countText(-1))
    }

    @Test fun expandedCardOnlyOpensAppThroughExplicitViewActionAndUsesCommittedCount() {
        val root = File("src/main/java/com/sheepskip/app")
        val notification = root.resolve("data/FluidCloudNotification.kt").readText()
        val show = notification.substringAfter("fun show(").substringBefore("fun cancel(")
        val build = notification.substringAfter("internal fun buildNotification(").substringBefore("private fun attachHyperOsExtras")
        assertFalse(build.contains(".setContentIntent("))
        assertEquals(2, Regex("\\.setContentTitle\\(text\\)").findAll(build).count())
        assertTrue(build.contains("\"查看\", intent"))
        assertTrue(build.contains("FluidCloudPolicy.countText(today)"))
        assertTrue(build.contains("skipPeriodKeys(System.currentTimeMillis()).day"))
        assertTrue(show.contains("val bannerFallback = usesBanner()"))
        assertTrue(show.contains("bannerFallback -> null"))
        val settings = root.resolve("data/Settings.kt").readText().substringAfter("var fluidCloudEnabled:").substringBefore("var toastText:")
        assertFalse(settings.contains("FluidCloudNotification.unsupportedSystemHint"))
        val about = root.resolve("ui/pages/AboutPage.kt").readText()
        assertTrue(about.contains("delay(FluidCloudPolicy.BANNER_HINT_MS)"))
        assertTrue(about.contains("align(Alignment.BottomCenter)"))
        assertTrue(about.contains("Text(FluidCloudPolicy.BANNER_HINT"))
        val enable = about.substringAfter("fun setFluidCloudEnabled(").substringBefore("if (showFluidCloudPermission)")
        assertTrue(enable.contains("settings.fluidCloudEnabled = enabled"))
        assertFalse(enable.contains("unsupportedSystemHint"))
        for ((file, start) in listOf("SkipService.kt" to "private fun handleSkip(", "engine/RuleActionRecorder.kt" to "fun skip(")) {
            val action = root.resolve(file).readText().substringAfter(start)
            assertTrue(action.indexOf("settings.recordAdSkip(now)") < action.indexOf("FluidCloudNotification.show("))
            assertTrue(action.indexOf("if (!merged.isNew)") < action.indexOf("settings.recordAdSkip(now)"))
        }
    }

    @Test fun enablingFallbackUsesOnlyBottomBubbleAndKeepsNotificationPermissionFlow() {
        val about = File("src/main/java/com/sheepskip/app/ui/pages/AboutPage.kt").readText()
        val enable = about.substringAfter("fun setFluidCloudEnabled(").substringBefore("if (showFluidCloudPermission)")
        assertFalse(enable.contains("FluidCloudNotification.show("))
        assertTrue(enable.contains("notificationPermission.launch"))
        assertTrue(about.contains("align(Alignment.BottomCenter).zIndex(1f)"))
        val preview = about.substringAfter("if (FluidCloudNotification.usesBanner()) {").substringBefore("} else {")
        assertFalse(preview.contains("FluidCloudNotification.show("))
        val notify = File("src/main/java/com/sheepskip/app/data/FluidCloudNotification.kt").readText()
        assertTrue(notify.contains("usesBanner() -> BANNER_CHANNEL"))
        assertTrue(notify.contains("usesBanner() -> NotificationManager.IMPORTANCE_HIGH"))
        assertTrue(notify.contains("setPriority(NotificationCompat.PRIORITY_HIGH)"))
        assertTrue(notify.contains("internal const val DURATION_MS = 8_000L"))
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

    @Test fun unregisteredVivoStillDoesNotAttachIslandMetadataOrLiveUpdate() {
        val source = File("src/main/java/com/sheepskip/app/data/FluidCloudNotification.kt").readText()
        val show = source.substringAfter("fun show(").substringBefore("fun cancel(")
        assertTrue(show.indexOf("if (unavailable != null)") < show.indexOf("manager.notify(ID, notification)"))
        assertTrue(show.contains("val bannerFallback = usesBanner()"))
        assertTrue(show.contains("vivoRom -> VivoAtomicNotification.hint(BuildConfig.VIVO_ATOMIC_SCENE)"))
        assertTrue(source.contains("if (!usesBanner() && !vivoRom && Build.VERSION.SDK_INT >= 36 && supportsLiveUpdate)"))
        assertTrue(source.contains("fun usesBanner()"))
        assertTrue(show.contains("bannerFallback -> null"))
        assertTrue(source.contains(".setOngoing(!usesBanner())"))
        assertTrue(source.contains("if (usesBanner()) return@apply"))
        assertTrue(source.contains("vivoRom -> NotificationManager.IMPORTANCE_LOW"))
        assertTrue(source.contains("manager.cancel(VivoAtomicNotification.CANCEL_TAG, ID)"))
        assertTrue(source.contains("vivoPosted = false"))
        assertTrue(source.contains("CHANNEL = \"sheepskip_fluid_cloud\""))
        assertTrue(source.contains("ISLAND_CHANNEL = \"sheepskip_native_island_v2\""))
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("com.xiaomi.xms.APP_ID") && manifest.contains("@string/xiaomi_focus_app_id"))
    }

    @Test fun previewReportsDeviceAndPermissionWithoutRequiringPlatformRegistration() {
        val ready = HyperOsNotificationSupport(true, 3, true, true)
        assertNull(ready.hint())
        assertTrue(ready.copy(canShowFocus = false).hint()!!.contains("未允许"))
        assertTrue(ready.copy(canShowFocus = null).hint()!!.contains("未能确认"))
        assertTrue(ready.copy(supportsIsland = false).hint()!!.contains("不支持"))
        assertTrue(ready.copy(focusProtocol = 2).hint()!!.contains("焦点通知"))
        assertTrue(ready.copy(focusProtocol = 1).hint()!!.contains("仍将提交"))
        assertNull(ready.copy(isXiaomiSystem = false).hint())
    }

    @Test fun systemDetectionUsesRomCapabilitiesRatherThanPhoneBrandOrAndroidVersion() {
        assertTrue(HyperOsNotification.isXiaomiSystem("OS3.0", null, null, null))
        assertTrue(HyperOsNotification.isXiaomiSystem(null, "V14", null, null))
        assertTrue(HyperOsNotification.isXiaomiSystem(null, null, 3, null))
        assertTrue(HyperOsNotification.isXiaomiSystem(null, null, null, false))
        assertFalse(HyperOsNotification.isXiaomiSystem(null, null, 0, null))
    }

    @Test fun allXiaomiProtocolVersionsSubmitTheSameTemplateAsXa() {
        for (version in listOf(null, 1, 2, 3, 4)) {
            val support = HyperOsNotificationSupport(true, version, true, true)
            assertTrue(support.useFocusTemplate)
            assertTrue(support.includeIsland)
        }
        assertFalse(HyperOsNotificationSupport(false, 3, true).useFocusTemplate)
        assertFalse(HyperOsNotificationSupport(false, 3, true).includeIsland)
    }

    @Test fun unsupportedAndUnknownProbeResultsRemainVisibleButDoNotBlockRequests() {
        assertTrue(HyperOsNotificationSupport(true, 3, false).includeIsland)
        assertTrue(HyperOsNotificationSupport(true, 3, null).includeIsland)
        assertTrue(HyperOsNotificationSupport(true).includeIsland)
        assertTrue(HyperOsNotificationSupport(true, 3, true, false).useFocusTemplate)
        assertNotEquals(HyperOsNotificationSupport(true, 3, false).hint(),
            HyperOsNotificationSupport(true, 3, null).hint())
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

    @Test fun focusOnlyTemplateRemainsWellFormedWhenExplicitlyRequested() {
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
