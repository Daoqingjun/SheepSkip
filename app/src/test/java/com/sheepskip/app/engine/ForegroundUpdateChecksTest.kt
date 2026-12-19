package com.sheepskip.app.engine

import org.junit.Assert.*
import org.junit.Test

class ForegroundUpdateChecksTest {
    @Test fun mergeCountsNewIdsNotNetGrowthOrGlobalScopeAsAnApp() {
        val before = mapOf("a" to setOf("old", "same"), "" to setOf("g"))
        val after = mapOf("a" to setOf("new", "same"), "b" to setOf("same"), "" to setOf("g", "g2"))
        assertEquals("已合并，新增 3 条规则、1 个应用", subscriptionMergeSummary(before, after))
        assertEquals("已合并，新增 0 条规则、0 个应用", subscriptionMergeSummary(before, before))
    }

    @Test fun subscriptionRefreshPublishesCountsBeforeOptionalServiceCallback() {
        val repo = java.io.File("src/main/java/com/sheepskip/app/engine/RuleRepository.kt").readText()
        for (method in listOf("loadDynamicLayers", "reloadAuxLayer", "reloadLocal")) {
            val body = repo.substringAfter("fun $method()").substringBefore("\n    }")
            assertTrue(method, body.contains("publishInventory()"))
        }
        assertTrue(source.contains("AutomationRuntime.reloadCurrentRules()"))
        assertFalse(source.contains("AppState.ruleInventory.value ="))
    }

    @Test fun resumeWaitsForLifecycleDispatchEvenWhenSettingsAlreadyLoaded() {
        val main = java.io.File("src/main/java/com/sheepskip/app/MainActivity.kt").readText()
        val job = main.substringAfter("foregroundUpdateJob = lifecycleScope.launch {")
            .substringBefore("ForegroundUpdateChecks.onForeground(")
        assertTrue(job.contains("lifecycle.currentStateFlow.first { it == androidx.lifecycle.Lifecycle.State.RESUMED }"))
        assertFalse(job.contains("if (lifecycle.currentState.isAtLeast("))
    }

    @Test fun successfulCheckIsDailyAndFailuresRetryHourly() {
        assertFalse(ForegroundUpdateChecks.due(1000 + ForegroundUpdateChecks.DAY_MS - 1, 1000, 1000))
        assertTrue(ForegroundUpdateChecks.due(1000 + ForegroundUpdateChecks.DAY_MS, 1000, 1000))
        assertFalse(ForegroundUpdateChecks.due(1000 + ForegroundUpdateChecks.RETRY_MS - 1, 0, 1000))
        assertTrue(ForegroundUpdateChecks.due(1000 + ForegroundUpdateChecks.RETRY_MS, 0, 1000))
        assertTrue(ForegroundUpdateChecks.due(500, 1000, 1000))
    }

    @Test fun metadataEndpointsResolveRelativePathsAndRejectTheFullRuleUrl() {
        val source = "https://example.com/sub/gkd.json5"
        assertEquals("https://example.com/sub/gkd.version.json5", SubscriptionClient.versionEndpoint(source, "./gkd.version.json5"))
        assertNull(SubscriptionClient.versionEndpoint(source, null))
        assertNull(SubscriptionClient.versionEndpoint(source, source))
        assertNull(SubscriptionClient.versionEndpoint(source, "file:///private/metadata"))
        assertThrows(IllegalArgumentException::class.java) {
            SubscriptionClient.readVersionDocument(ByteArray(16 * 1024 + 1).inputStream())
        }
    }

    @Test fun noticesUseIdentityAndVersionAndClearAfterManualUpdate() {
        val current = SubscriptionClient.Identity(667, 659)
        val newer = SubscriptionClient.versionCheck("{id:667,version:660}", current, "source")
        assertTrue(newer.hasUpdate)
        assertFalse(SubscriptionClient.versionCheck("{id:667,version:658}", current, "source").hasUpdate)
        assertTrue(SubscriptionClient.versionCheck("{id:668,version:1}", current, "source").hasUpdate)
        val notice = ForegroundUpdateChecks.SubscriptionNotice("source", 667, 660, true, newer.message)
        val cleared = ForegroundUpdateChecks.reconcile(notice, SubscriptionClient.Identity(667, 660))
        assertFalse(cleared.hasUpdate)
        assertTrue(cleared.message.contains("已是最新版本"))
        assertThrows(IllegalArgumentException::class.java) {
            SubscriptionClient.versionCheck("{id:667,version:660,apps:[]}", current, "source")
        }
    }

    private val source = java.io.File("src/main/java/com/sheepskip/app/engine/ForegroundUpdateChecks.kt").readText()
    private val manual = source.substringAfter("suspend fun updateSource(")

    @Test fun sevenBundledExtrasKeepOfflineRulesButOnlyFourExposeUpdates() {
        val sources = AuxSourceModels.runtimeSources(AuxSourceModels.BUILTIN_SOURCES)
        assertEquals(7, sources.size)
        val (online, offline) = sources.partition { AuxSourceModels.canSync(it.config) }
        assertEquals(setOf(557L, 777L, 1L, 233L), online.map { it.config.expectedId }.toSet())
        assertEquals(setOf(5506L, 666L, 825L), offline.map { it.config.expectedId }.toSet())
        assertTrue(AuxSourceModels.canSync(offline.first().config.copy(builtin = false)))
        val page = java.io.File("src/main/java/com/sheepskip/app/ui/pages/RulesPage.kt").readText()
        assertTrue(page.contains("Text(\"辅助订阅源\""))
        assertTrue(page.contains("停止同步"))
        assertTrue(page.contains("已合并的规则和开关设置会保留"))
        assertFalse(page.contains("该来源规则将退出运行"))
        val card = page.substringAfter("Text(\"辅助订阅源\"")
        val explanation = card.substringBefore("if (auxSources.isEmpty())")
        val original = "随包内置 7 个订阅源的规则，其中 4 个可按需增量更新。mrlc、AIsouler 和 Adpro 不提供一键更新。"
        val removal = "删除订阅源只会移除更新入口，不会撤下已合并的规则。随包内置规则照常保留。"
        assertTrue(explanation.contains(original))
        assertTrue(explanation.contains(removal))
        assertTrue(explanation.indexOf(original) < explanation.indexOf(removal))
        assertFalse(card.contains("var expanded") || card.contains("if (expanded"))
        assertFalse(card.contains("\"收起\"") || card.contains("\"选择订阅源\""))
        assertFalse(page.contains("Text(\"增量更新\""))
        assertTrue(page.contains("AuxSourceModels.canSync(it.config)"))
        assertTrue(manual.indexOf("check(AuxSourceModels.canSync(source.config))") in 0 until manual.indexOf("SubscriptionClient.refreshAux"))
    }

    @Test fun onlyExplicitSingleSourceCommandsAreWired() {
        val page = java.io.File("src/main/java/com/sheepskip/app/ui/pages/RulesPage.kt").readText()
        assertFalse(page.contains("SubscriptionClient.refresh"))
        assertFalse(page.contains("updateAllSources("))
        assertTrue(page.contains("updateSource(context, \"main\")"))
        assertTrue(page.contains("sync(source.config.key)"))
        assertTrue(page.contains("sync(deleting.config.key, remove = true)"))
        val main = java.io.File("src/main/java/com/sheepskip/app/MainActivity.kt").readText()
        assertTrue(main.substringAfter("override fun onPause()").substringBefore("override fun onNewIntent")
            .contains("foregroundUpdateJob?.cancel()"))
        assertTrue(main.contains("settingsReady.await()"))
    }

    @Test fun manualRequestsAreSerializedAndReleasedOnCancellation() {
        assertTrue(manual.contains("_updating.compareAndSet(null, key)"))
        assertTrue(manual.contains("subLock.withLock"))
        assertTrue(manual.contains("withContext(Dispatchers.IO)"))
        assertTrue(manual.contains("catch (e: CancellationException) { throw e }"))
        assertTrue(manual.contains("finally { _updating.value = null }"))
    }

    @Test fun mainReturnsBeforeAnyAuxAccessAndNoChangeSkipsReload() {
        val main = manual.substringBefore("settings.auxSource(key)")
        assertTrue(main.contains("SubscriptionClient.refresh(context, settings.subUrl, settings.subUrlBackup)"))
        assertTrue(main.contains("return@withLock SourceUpdateState"))
        assertFalse(main.contains("refreshAux("))
        assertTrue(main.substringAfter("if (result.updated) {").substringBefore("} else").contains("repo.reloadSubscriptionSummary()"))
        assertTrue(main.contains("if (result.ok) subscriptionUpdated("))
    }

    @Test fun androidRefreshPinsSuccessfulCustomIdBeforeReturningTheOriginalResult() {
        val wrapper = java.io.File("src/main/java/com/sheepskip/app/engine/SubscriptionClient.kt").readText()
            .substringAfter("fun refreshAux(context: Context").substringBefore("internal fun refreshAux(")
        assertTrue(wrapper.contains("if (result.ok && !config.builtin && config.expectedId == 0L && result.id > 0L)"))
        assertTrue(wrapper.substringBefore("return result").contains("Settings(context).pinAuxSourceId(config.key, result.id)"))
        assertTrue(wrapper.contains("return result"))
        assertTrue(manual.contains("settings.updateAuxSourceState(key, source.state.copy("))
        assertTrue(manual.contains("version = if (r.ok) r.version else source.state.version"))
    }

    @Test fun singleAuxFailureIsIsolatedAndIdentityMismatchIsRecorded() {
        val client = java.io.File("src/main/java/com/sheepskip/app/engine/SubscriptionClient.kt").readText()
        val auxBody = client.substringAfter("fun refreshAux(").substringBefore("internal fun mergeAuxIncremental")
        // 身份不符拒绝且不写盘（保持旧缓存）
        assertTrue(auxBody.contains("identity_mismatch"))
        assertTrue(auxBody.contains("未写盘"))
        val aux = manual.substringAfter("settings.auxSource(key)")
        assertFalse(manual.contains("settings.auxSources()"))
        assertFalse(aux.contains("subscriptionUpdated("))
        assertTrue(aux.contains("SubscriptionClient.refreshAux(context, source.config)"))
        assertTrue(aux.contains("else source.state.version"))
        assertTrue(aux.contains("else source.state.lastSuccessAt"))
        assertTrue(aux.contains("status = r.status"))
    }

    @Test fun removalKeepsRulesWithoutDownloadingOrReloading() {
        val removal = manual.substringAfter("if (remove) {").substringBefore("check(source.config.enabled)")
        assertTrue(removal.contains("settings.removeAuxSource(key)"))
        assertFalse(removal.contains("repo.reloadAuxLayer()"))
        assertFalse(removal.contains("AutomationRuntime.reloadCurrentRules()"))
        assertFalse(removal.contains("refreshAux"))
        val repo = java.io.File("src/main/java/com/sheepskip/app/engine/RuleRepository.kt").readText()
        assertTrue(repo.contains("Settings(context).runtimeAuxSources()"))
        assertTrue(manual.substringAfter("if (r.updated) {").substringBefore("}").contains("repo.reloadAuxLayer()"))
    }

    @Test fun foregroundCheckSourceNeverFallsBackToFullSubscriptionDownload() {
        val source = java.io.File("src/main/java/com/sheepskip/app/engine/ForegroundUpdateChecks.kt").readText()
        assertTrue(source.contains("checkUpdateUrl"))
        assertTrue(source.contains("Never probe the full gkd.json5"))
        assertFalse(source.contains("nativeSubscriptions?.firstOrNull"))
        assertFalse(source.contains("delay("))
        assertFalse(source.contains("AlarmManager"))
        val autoCheck = source.substringAfter("suspend fun checkSubscription(")
            .substringBefore("internal fun reconcile(")
        assertFalse(autoCheck.contains("SubscriptionClient.refresh("))
        assertFalse(autoCheck.contains("refreshAux("))
        assertFalse(autoCheck.contains("updateSource("))
    }
}
