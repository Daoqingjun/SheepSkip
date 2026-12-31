package com.sheepskip.app.engine

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateCheckerTest {
    @get:Rule val temp = TemporaryFolder()
    private val pkg = "com.sheepskip.app"

    private val share = "https://tsing.lanzoup.com/b00oebuqna?pwd=3an2#3an2"

    @Test fun officialReleaseUsesLanzouBeforeGithubAndRetainsOriginalFallback() {
        val version = "2.5.261212.108"
        val original = "https://www.daoqing.fun:2053/upload/sheepskip-$version.apk"
        val github = "https://github.com/Daoqingjun/SheepSkip/releases/download/v$version/SheepSkip-$version.apk"
        val result = UpdateChecker.Result(true, true, "", version, 1, original)
        assertEquals(listOf(share, "https://gh-proxy.com/$github", "https://ghfast.top/$github", github, original),
            UpdateChecker.downloadSources(result).map { it.url })
        assertEquals(listOf("https://custom.example/app.apk"), UpdateChecker.downloadSources(
            result.copy(url = "https://custom.example/app.apk")).map { it.url })
    }

    @Test fun currentVersionAndManifestFallbackUseExistingMirrorsButLeaveCustomUrlsAlone() {
        val version = "2.6.192"
        val result = UpdateChecker.Result(true,true,"",version,1,
            "https://www.daoqing.fun:2053/upload/sheepskip-$version.apk")
        val github = "https://github.com/Daoqingjun/SheepSkip/releases/download/v$version/SheepSkip-$version.apk"
        val sources = UpdateChecker.downloadSources(result.copy(githubUrl = github))
        assertEquals(listOf(share,"https://gh-proxy.com/$github","https://ghfast.top/$github",github,result.url),
            sources.map { it.url })
        assertEquals("蓝奏云（免 App 下载）", sources.first().label)
        val routes = UpdateRouteMemory()
        routes.succeeded("apk", "wifi", github)
        assertEquals(listOf(share,github), routes.ordered("apk", "wifi", sources).take(2).map { it.url })
        routes.succeeded("apk", "wifi", result.url)
        assertEquals(sources, routes.ordered("apk", "wifi", sources))
        assertEquals(share, UpdateChecker.downloadSources(result.copy(url = github)).first().url)
        val manifest = UpdateChecker.manifestSources(UpdateChecker.DEFAULT_UPDATE_URL)
        assertEquals(4,manifest.size)
        assertEquals(manifest.size,manifest.map { it.url }.distinct().size)
        assertEquals(UpdateChecker.DEFAULT_UPDATE_URL,manifest.first().url)
        assertTrue(manifest.any { it.url.startsWith("https://gh-proxy.com/") })
        assertEquals(listOf("https://custom.example/version.json"),
            UpdateChecker.manifestSources("https://custom.example/version.json").map { it.url })
        val attempted = mutableListOf<String>()
        val fallback = UpdateChecker.firstSuccessful(manifest) { source ->
            attempted += source.url
            UpdateChecker.Result(attempted.size == 2,false,"test")
        }
        assertTrue(fallback.ok)
        assertEquals(manifest.take(2).map { it.url },attempted)
        assertFalse(UpdateChecker.firstSuccessful(manifest) { UpdateChecker.Result(false,false,"失败") }.ok)
    }

    @Test fun lanzouOnlySelectsTheRequestedReleaseAndHttpsCdn() {
        assertTrue(LanzouUpdate.script("2.6.204").contains("羊跳跳-2.6.204-正式版.apk"))
        assertThrows(IllegalArgumentException::class.java) { LanzouUpdate.script("2.6.204' + alert(1)") }
        assertTrue(LanzouUpdate.isApkLink("https://m512.lanosso.com:446/file.apk?x=1"))
        for (url in listOf(share, "http://m512.lanosso.com/file", "https://m512.lanosso.com.example/file",
            "https://example.org@x.lanosso.com/file", "https://x.lanosso.com:22/file", "file:///tmp/foo")) {
            assertFalse(url, LanzouUpdate.isApkLink(url))
        }
    }

    @Test fun successfulRouteIsOnlyRememberedBrieflyForTheSameNetworkAndPurpose() {
        val routes = UpdateRouteMemory()
        val sources = listOf(UpdateChecker.DownloadSource("one","https://one.example/a"),
            UpdateChecker.DownloadSource("two","https://two.example/b"))
        routes.succeeded("apk","wifi-1",sources[1].url,1000)
        assertEquals(sources.reversed(),routes.ordered("apk","wifi-1",sources,1001))
        assertEquals(sources,routes.ordered("apk","mobile-2",sources,1001))
        assertEquals(sources,routes.ordered("manifest","wifi-1",sources,1001))
        assertEquals(sources,routes.ordered("apk",null,sources,1001))
        assertEquals(sources,routes.ordered("apk","wifi-1",sources,601000))
        assertEquals(sources,routes.ordered("apk","wifi-1",sources,999))
        routes.failed("apk","wifi-1",sources[1].url)
        assertEquals(sources,routes.ordered("apk","wifi-1",sources,1001))
    }

    @Test fun invalidRouteHintsNeverDisplaceAValidSuccessOrChangeCustomSources() {
        val routes = UpdateRouteMemory()
        val sources = listOf(UpdateChecker.DownloadSource("one","https://one.example/a"),
            UpdateChecker.DownloadSource("two","https://two.example/b"))
        routes.succeeded("apk","net",sources[1].url,1000)
        for (url in listOf("invalid url","file:///tmp/file","https:///missing-host")) {
            routes.succeeded("apk","net",url,1001)
            routes.failed("apk","net",url)
        }
        assertEquals(sources.reversed(),routes.ordered("apk","net",sources,1002))
        val custom = listOf(UpdateChecker.DownloadSource("custom","https://custom.example/version"))
        assertEquals(custom,routes.ordered("apk","net",custom,1002))
    }

    @Test fun interruptedFallbackDoesNotAttemptAnotherRoute() {
        var attempts = 0
        try {
            assertThrows(InterruptedException::class.java) {
                UpdateChecker.firstSuccessful(UpdateChecker.manifestSources(UpdateChecker.DEFAULT_UPDATE_URL)) {
                    attempts++
                    Thread.currentThread().interrupt()
                    UpdateChecker.Result(false,false,"cancelled")
                }
            }
            assertEquals(1,attempts)
        } finally { Thread.interrupted() }
    }

    @Test fun downloadPercentUsesBytesAndUnknownTotalDoesNotFakeCompletion() {
        val bytes = ByteArray(150_000) { 7 }
        val output = java.io.ByteArrayOutputStream()
        val progress = mutableListOf<UpdateChecker.DownloadProgress>()
        UpdateChecker.copyDownload(bytes.inputStream(), output, bytes.size.toLong(), "test", progress::add)
        assertArrayEquals(bytes, output.toByteArray())
        assertEquals(0, progress.first().percent)
        assertEquals(99, progress.last().percent)
        assertEquals(100, progress.last().copy(complete = true).percent)
        assertNull(UpdateChecker.DownloadProgress(50, -1, "test").percent)
        assertTrue(UpdateChecker.DownloadProgress(50, 100, "test").text().contains("50%"))
        assertTrue(runCatching { UpdateChecker.copyDownload(bytes.inputStream(), java.io.ByteArrayOutputStream(),
            bytes.size + 1L, "test") {} }.isFailure)
    }

    @Test fun updateUiDisplaysProgressAndRecordPageUsesRequestedSubtitle() {
        val page = File("src/main/java/com/sheepskip/app/ui/pages/AboutPage.kt").readText()
        assertTrue(page.contains("downloadMsg = progress.text()"))
        assertTrue(page.contains("UpdateDownloadProgress(downloadProgress?.percent)"))
        val button = page.substringAfter("private fun UpdateDownloadProgress(")
            .substringBefore("internal enum class OpenSourceLicense")
        assertTrue(button.contains("val boundedPercent = percent?.coerceIn(0, 100)"))
        assertTrue(button.contains("val fraction = boundedPercent?.div(100f)"))
        assertTrue(button.contains("c.accentText.copy(alpha = 0.22f)"))
        assertTrue(button.contains("Size(size.width * fraction, size.height)"))
        assertTrue(button.contains("ProgressBarRangeInfo.Indeterminate"))
        assertTrue(button.contains("rememberInfiniteTransition"))
        assertTrue(button.contains("下载中 \$it%"))
        assertFalse(button.contains("onClick"))
        val dialog = page.substringAfter("if (showUpdateDialog && updateInfo != null)")
            .substringBefore("private fun UpdateDownloadProgress(")
        assertTrue(dialog.contains("if (updateState == UpdateUiState.DOWNLOADING) {"))
        assertTrue(dialog.contains("} else TextButton("))
        assertTrue(dialog.contains("if (updateState != UpdateUiState.DOWNLOADING)"))
        assertFalse(dialog.contains("LinearProgressIndicator"))
        assertTrue(page.contains("downloadHandler.post"))
        assertTrue(File("src/main/java/com/sheepskip/app/ui/pages/RecordsPage.kt").readText()
            .contains("如果存在误触，长按该条记录可停用规则"))
    }

    @Test fun versionRowDefaultsToLatestAndNeverRepeatsTheVersionNumber() {
        assertEquals("已是最新版本", UpdateChecker.versionStatus(null))
        val latest = UpdateChecker.Result(true, false, "", "2.5.261213.112", 1)
        assertEquals("已是最新版本", UpdateChecker.versionStatus(latest))
        assertEquals("检测到新版本", UpdateChecker.versionStatus(latest.copy(hasUpdate = true)))
        assertEquals("检查失败", UpdateChecker.versionStatus(latest.copy(ok = false)))
        val page = File("src/main/java/com/sheepskip/app/ui/pages/AboutPage.kt").readText()
        val row = page.substringAfter("title = \"版本\"").substringBefore("title = \"作者\"")
        assertTrue(row.contains("UpdateChecker.versionStatus(updateInfo)"))
        assertFalse(row.contains("Text(versionName"))
        assertTrue(row.contains("else -> \"检查更新\""))
        assertTrue(row.contains("updateMsg = if (r.ok) \"\" else r.message"))
    }

    @Test fun versionCheckHasOnlyTheExplicitClickCallSiteAndNoScheduledLoop() {
        val root = File("src/main/java")
        val callers = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().contains("UpdateChecker.check(") }.toList()
        assertEquals(listOf("ForegroundUpdateChecks.kt"), callers.map { it.name })
        val page = File("src/main/java/com/sheepskip/app/ui/pages/AboutPage.kt").readText()
        assertEquals(0, Regex(Regex.escape("UpdateChecker.check(")).findAll(page).count())
        assertTrue(page.contains("ForegroundUpdateChecks.appResult.collectAsState()"))
        val row = page.substringAfter("title = \"版本\"").substringBefore("title = \"作者\"")
        assertTrue(row.indexOf("onClick = {") < row.indexOf("ForegroundUpdateChecks.checkApp("))
        assertFalse(row.contains("LaunchedEffect"))
        assertFalse(row.contains("delay("))
    }

    @Test fun cleanupRemovesInstalledAndOlderButRetainsUninstalledAndUnknownFiles() {
        val dir = temp.newFolder("update")
        val versions = mapOf("old" to 79L, "current" to 80L, "next" to 81L,
            "foreign" to 79L, "invalid" to 0L)
        val files = (versions.keys + "broken" + "throws").associateWith {
            File(dir, "sheepskip-$it.apk").apply { writeText("fixture") }
        }
        val unrelated = File(dir, "other.apk").apply { writeText("keep") }
        val partial = File(dir, "sheepskip-next.apk.part").apply { writeText("keep") }
        val folder = File(dir, "sheepskip-folder.apk").apply { mkdir() }
        val outside = temp.newFile("sheepskip-outside.apk")
        val count = UpdateChecker.cleanupInstalledApks(dir, 80, pkg) { file ->
            val name = file.name.removePrefix("sheepskip-").removeSuffix(".apk")
            if (name == "throws") error("unreadable")
            versions[name]?.let { (if (name == "foreign") "another.app" else pkg) to it }
        }
        assertEquals(2, count)
        assertFalse(files.getValue("old").exists())
        assertFalse(files.getValue("current").exists())
        for (name in listOf("next", "foreign", "invalid", "broken", "throws")) {
            assertTrue(name, files.getValue(name).exists())
        }
        assertTrue(unrelated.exists()); assertTrue(partial.exists())
        assertTrue(folder.isDirectory); assertTrue(outside.exists())
    }

    @Test fun cancelledOrFailedInstallationKeepsDownloadedNewVersionUntilInstalled() {
        val dir = temp.newFolder("update")
        val apk = File(dir, "sheepskip-2.2.261208.81.apk").apply { writeText("fixture") }
        assertEquals(0, UpdateChecker.cleanupInstalledApks(dir, 80, pkg) { pkg to 81L })
        assertTrue(apk.exists())
        assertEquals(1, UpdateChecker.cleanupInstalledApks(dir, 81, pkg) { pkg to 81L })
        assertFalse(apk.exists())
        assertEquals(0, UpdateChecker.cleanupInstalledApks(dir, 81, pkg) { pkg to 81L })
    }

    @Test fun unavailableInstalledVersionDoesNotRemoveAnything() {
        val dir = temp.newFolder("update")
        val apk = File(dir, "sheepskip-old.apk").apply { writeText("fixture") }
        assertEquals(0, UpdateChecker.cleanupInstalledApks(dir, 0, pkg) { error("must not parse") })
        assertTrue(apk.exists())
        assertEquals(0, UpdateChecker.cleanupInstalledApks(File(dir, "missing"), 81, pkg) { pkg to 79L })
    }
}
