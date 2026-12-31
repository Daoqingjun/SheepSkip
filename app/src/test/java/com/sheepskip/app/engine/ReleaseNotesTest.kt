package com.sheepskip.app.engine

import com.sheepskip.app.ui.pages.ReleaseNotes
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class ReleaseNotesTest {
    @Test fun approvedBundledNotesPreserveBothSectionsAndEveryUserItem() {
        val text = ReleaseNotes.currentBody
        assertEquals("2df75f8d448fa976c50aab546c815ffcd66edc20af9a7cace3817925cd7ab2d4",
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) })
        assertEquals(listOf("一、功能优化", "二、问题修复"),
            text.lines().filter { it.startsWith("一、") || it.startsWith("二、") || it.startsWith("三、") })
        val sections = text.split(Regex("(?m)^[一二三]、[^\\n]+\\n")).drop(1)
        assertEquals(listOf(5, 6), sections.map { section -> Regex("(?m)^\\d+(?:、|\\.\\s)").findAll(section).count() })
        assertTrue(sections[0].contains("4、优化无线adb、shizuku、root断开后的逻辑，自动恢复原有状态，避免重复操作。"))
        assertTrue(sections[0].contains("5、清理辅助源中失效的规则"))
        assertTrue(sections[1].contains("1、修复特权服务下被断开导致服务异常关闭的问题。"))
        assertTrue(sections[1].contains("5、修复规则页有概率异常闪退的问题。"))
        assertTrue(sections[1].endsWith("6、修复常驻状态栏通知划走后运行异常的问题。"))
        assertFalse(text.contains("视觉优化"))
    }

    @Test fun publishedEntriesPreserveTheArchivedBodyExactly() {
        val publishedBodyDigests = linkedMapOf(
            "2.3.261210.90" to "ca2343b5d74657b1161e850bb55e62a94dc37c164e46bb2d8ba7e3decc3d6adf",
            "2.2.261205.73" to "3aa035bb32b9e4f61be5abbb53d16e9dbd0ee5181a3dfcecbb4c060ab491fe23",
            "2.1.261204.51" to "304fa52b9999d4f415bb441ed8cf9ae96c3c7106d6c95fcdc3d1acbbfeafc8c8",
            "2.1.261201.10" to "9852f6742b0dcad9a95cb80042826d7b43465e9a9197da457ce22d5d541accf7",
            "2.1.261201.6" to "fca171485de8c37122967469a819c42406b13fb8ca2e80fbd2116b5e8c4ffe71",
            "2.1.261130.250" to "d813849eef74634e3ed81903de31a4e1b04362ae85f221113f6a11c96f94bc12",
            "2.0.261122.178" to "45f5d96ea88e65a54d02c94c044e036b782be79ddc9ff157b4719fec430b3b26"
        )
        assertEquals(publishedBodyDigests.keys.toList(),
            ReleaseNotes.history.map { it.version }.filter { it in publishedBodyDigests })
        for (note in ReleaseNotes.history.filter { it.version in publishedBodyDigests }) {
            val actual = MessageDigest.getInstance("SHA-256").digest(note.body.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            assertEquals(note.version, publishedBodyDigests.getValue(note.version), actual)
        }
    }

    @Test fun publishedVersionAndCurrentCopyAreReadFromTheUpdateManifest() {
        val manifest = kotlinx.serialization.json.Json.parseToJsonElement(
            java.io.File("../update/sheepskip_update.json").readText()) as kotlinx.serialization.json.JsonObject
        assertEquals(kotlinx.serialization.json.JsonPrimitive(com.sheepskip.app.BuildConfig.PUBLISHED_VERSION_NAME),
            manifest.getValue("versionName"))
        assertEquals(kotlinx.serialization.json.JsonPrimitive(com.sheepskip.app.BuildConfig.PUBLISHED_VERSION_CODE),
            manifest.getValue("versionCode"))
        assertEquals(kotlinx.serialization.json.JsonPrimitive(com.sheepskip.app.BuildConfig.PUBLISHED_RELEASE_NOTES), manifest.getValue("notes"))
        assertEquals(java.io.File("../update/sheepskip-next-notes.txt").readText().trim(), ReleaseNotes.currentBody)
        assertEquals(ReleaseNotes.currentBody, com.sheepskip.app.BuildConfig.BUNDLED_RELEASE_NOTES)
        // 构建版本可以领先更新通道，但不能把旧候选误当成新发布版本。
        assertTrue(com.sheepskip.app.BuildConfig.PUBLISHED_VERSION_CODE > 0)
        assertTrue(com.sheepskip.app.BuildConfig.VERSION_CODE.toLong() >= com.sheepskip.app.BuildConfig.PUBLISHED_VERSION_CODE)
        val changelog = java.io.File("../update/sheepskip-changelog.txt").readText()
        val headers = Regex("(?m)^羊跳跳 (\\S+) 更新说明\\r?$").findAll(changelog).toList()
        assertTrue("详细日志必须包含发布版本", headers.isNotEmpty())
        assertEquals(com.sheepskip.app.BuildConfig.PUBLISHED_VERSION_NAME, headers.first().groupValues[1])
        val latestBody = changelog.substring(headers.first().range.last + 1,
            headers.getOrNull(1)?.range?.first ?: changelog.length)
        // 清单为简版、日志为详版，比较条目编号，不改写用户原文来凑逐字相同。
        fun itemNumbers(text: String) = Regex("(?m)^(\\d+)(?:、|\\.\\s)").findAll(text).map { it.groupValues[1] }.toList()
        assertTrue(ReleaseNotes.currentBody.isNotBlank())
        assertEquals(itemNumbers(com.sheepskip.app.BuildConfig.PUBLISHED_RELEASE_NOTES), itemNumbers(latestBody))
        for (header in headers) {
            val version = header.groupValues[1]
            // 当前版本正文由 BUNDLED 当前日志展示，其余版本须保留在历史列表。
            assertTrue("详细日志历史不能丢失：$version",
                version == com.sheepskip.app.BuildConfig.VERSION_NAME ||
                    ReleaseNotes.history.any { it.version == version })
        }
        assertEquals(ReleaseNotes.history.size, ReleaseNotes.history.map { it.version }.distinct().size)
    }

    @Test fun currentPublishedCopyIsNotDuplicatedInArchivedHistory() {
        assertFalse(ReleaseNotes.history.any { it.version == com.sheepskip.app.BuildConfig.VERSION_NAME })
        if (com.sheepskip.app.BuildConfig.PUBLISHED_VERSION_NAME != com.sheepskip.app.BuildConfig.VERSION_NAME) {
            assertTrue(ReleaseNotes.history.any { it.version == com.sheepskip.app.BuildConfig.PUBLISHED_VERSION_NAME })
        }
        // 候选版可沿用已确认的上一发布正文，但不能因此丢掉正式版历史。
        val bundledBody = java.io.File("../update/sheepskip-next-notes.txt").readText().trim()
        assertEquals(bundledBody, ReleaseNotes.currentBody)
        if (com.sheepskip.app.BuildConfig.PUBLISHED_VERSION_NAME == com.sheepskip.app.BuildConfig.VERSION_NAME) {
            assertFalse(ReleaseNotes.history.any { it.body == ReleaseNotes.currentBody })
        }
    }
}
