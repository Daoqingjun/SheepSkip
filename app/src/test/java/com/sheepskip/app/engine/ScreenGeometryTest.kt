package com.sheepskip.app.engine

import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import com.sheepskip.app.data.StructuredRunLog
import li.gkd.app.model.ScreenSize
import li.gkd.app.util.ScreenUtils
import org.junit.Assert.*
import org.junit.Test

class ScreenGeometryTest {
    @Test fun modernMetricsAreVersionGatedAndLegacyRemainsAvailable() {
        val source = File("src/main/java/li/gkd/app/util/ScreenUtils.kt").readText()
        assertTrue("API 30+ must use window metrics", source.contains("currentWindowMetrics.bounds"))
        assertTrue(source.contains("Build.VERSION.SDK_INT >= Build.VERSION_CODES.R"))
        assertTrue(source.contains("getRealSize"))
        assertTrue(source.contains("AutomationRuntime.contextForScreen()"))
    }

    @Test fun oldApisIgnoreModernDimensionsAndKeepTheirLegacySource() {
        for (api in 24..29) {
            var reads = 0
            val selection = ScreenUtils.selectSize(api, ScreenSize(1272, 2800), {
                reads++
                ScreenSize(1080, 2378)
            }, { error("valid legacy dimensions need no resources fallback") })
            assertEquals(ScreenSize(1080, 2378), selection.size)
            assertEquals("legacy_display", selection.source)
            assertEquals(1, reads)
        }
    }

    @Test fun modernApisUseWindowMetricsWithoutReadingLegacyOrTakingTheLargest() {
        for (api in 30..37) {
            val selection = ScreenUtils.selectSize(api, ScreenSize(1272, 2800),
                { error("modern selection must not read legacy dimensions") },
                { error("modern selection must not read resources") })
            assertEquals(ScreenSize(1272, 2800), selection.size)
            assertEquals("window_metrics", selection.source)
        }
        assertEquals(ScreenSize(720, 1280), ScreenUtils.selectSize(37, ScreenSize(720, 1280),
            { ScreenSize(1440, 3200) }, { ScreenSize(1080, 2400) }).size)
    }

    @Test fun unavailableOrInvalidModernMetricsFallBackWithoutInventingDimensions() {
        for (current in listOf(null, ScreenSize(0, 2800), ScreenSize(1272, -1))) {
            val selection = ScreenUtils.selectSize(37, current, { ScreenSize(1080, 2378) },
                { error("valid legacy dimensions need no resources fallback") })
            assertEquals(ScreenSize(1080, 2378), selection.size)
            assertEquals("legacy_fallback", selection.source)
        }
        for (api in listOf(24, 30, 37)) {
            val selection = ScreenUtils.selectSize(api, null, { null }, { ScreenSize(720, 1600) })
            assertEquals(ScreenSize(720, 1600), selection.size)
            assertEquals("resources_fallback", selection.source)
        }
        assertEquals("resources_fallback", ScreenUtils.selectSize(37, null,
            { ScreenSize(0, 0) }, { ScreenSize(0, 0) }).source)
        assertFalse(ScreenUtils.contains(0f, 0f, ScreenSize(0, 0)))
    }

    @Test fun separateActionsRefreshDimensionsButEachSnapshotIsStable() {
        var current = ScreenSize(1080, 2378)
        fun capture() = ScreenUtils.selectSize(37, current, { null }, { error("not needed") })
        val first = capture()
        current = ScreenSize(1272, 2800)
        val second = capture()
        assertEquals(ScreenSize(1080, 2378), first.size)
        assertEquals(ScreenSize(1272, 2800), second.size)
        assertFalse(ScreenUtils.contains(1159.5f, 958.5f, first.size))
        assertTrue(ScreenUtils.contains(1159.5f, 958.5f, second.size))
    }

    @Test fun boundariesRemainStrictForEdgesNegativeAndNonFiniteCoordinates() {
        val size = ScreenSize(1272, 2800)
        assertTrue(ScreenUtils.contains(0f, 0f, size))
        assertTrue(ScreenUtils.contains(1271.5f, 2799.5f, size))
        for (point in listOf(-1f to 1f, 1f to -1f, 1272f to 1f, 1f to 2800f,
            Float.NaN to 1f, 1f to Float.NaN, Float.POSITIVE_INFINITY to 1f, 1f to Float.NEGATIVE_INFINITY))
            assertFalse(point.toString(), ScreenUtils.contains(point.first, point.second, size))
    }

    @Test fun actionSnapshotsAreCoroutineLocalAcrossSuspensionAndNestedFallback() = runBlocking {
        val snapshots = listOf(
            ScreenUtils.Snapshot(ScreenSize(1080, 2378), "legacy_display", 0, 0),
            ScreenUtils.Snapshot(ScreenSize(1272, 2800), "window_metrics", 0, 1),
        )
        snapshots.map { snapshot -> async {
            withContext(snapshot) {
                yield()
                assertSame(snapshot, currentCoroutineContext()[ScreenUtils.Snapshot])
                withContext(kotlin.coroutines.EmptyCoroutineContext) {
                    assertSame(snapshot, currentCoroutineContext()[ScreenUtils.Snapshot])
                }
            }
            assertNull(currentCoroutineContext()[ScreenUtils.Snapshot])
        } }.awaitAll()
        assertNull(currentCoroutineContext()[ScreenUtils.Snapshot])
    }

    @Test fun hostAndCoordinateActionsReuseOneScreenWithoutChangingRuleActions() {
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
            .substringAfter("override suspend fun perform(rule:").substringBefore("val catalog = checkNotNull")
        assertEquals(1, host.split("ScreenUtils.snapshot(").size - 1)
        assertFalse(host.contains("ScreenUtils.getSize()"))
        assertTrue(host.contains("EmptyCoroutineContext) + screen)"))
        assertTrue(host.contains("ActionPerformer.getAction(action).perform(node, rule.parameters)"))
        val actions = File("src/main/java/li/gkd/app/matching/action/ActionPerformer.kt").readText()
        assertEquals(3, actions.split("currentCoroutineContext()[ScreenUtils.Snapshot]?.size").size - 1)
        assertTrue(actions.contains("captureInputs = captureInputs, screenSize = screenSize"))
        assertTrue(actions.contains("contains(position.first, position.second, screenSize)"))
        assertTrue(actions.contains("node.performAction(AccessibilityNodeInfo.ACTION_CLICK)"))
    }

    @Test fun screenEvidenceExportsSourceDimensionsRotationAndTargetButNotPageText() {
        val log = StructuredRunLog()
        log.event("action.screen", arrayOf("pkg" to "test.app", "ruleId" to "rule",
            "engineRunId" to 42L, "windowId" to 206, "displayId" to 0, "rotation" to 1,
            "source" to "window_metrics", "reason" to "selected", "width" to 1272, "height" to 2800,
            "left" to 1107, "top" to 906, "right" to 1212, "bottom" to 1011, "text" to "private"))
        val fields = Json.parseToJsonElement(log.snapshot().events.records.single())
            .jsonObject.getValue("fields").jsonObject
        assertEquals("window_metrics", fields.getValue("source").jsonPrimitive.content)
        assertEquals(42L, fields.getValue("engineRunId").jsonPrimitive.long)
        for ((name, expected) in listOf("width" to 1272L, "height" to 2800L, "rotation" to 1L,
            "displayId" to 0L, "windowId" to 206L, "left" to 1107L, "bottom" to 1011L))
            assertEquals(expected, fields.getValue(name).jsonPrimitive.long)
        assertFalse(fields.containsKey("text"))
    }
}
