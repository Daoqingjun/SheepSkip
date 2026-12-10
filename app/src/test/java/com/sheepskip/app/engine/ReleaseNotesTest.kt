package com.sheepskip.app.engine

import com.sheepskip.app.ui.pages.ReleaseNotes
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class ReleaseNotesTest {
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
        assertEquals(publishedBodyDigests.keys.toList(), ReleaseNotes.history.map { it.version })
        for (note in ReleaseNotes.history) {
            val actual = MessageDigest.getInstance("SHA-256").digest(note.body.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            assertEquals(note.version, publishedBodyDigests.getValue(note.version), actual)
        }
    }

    @Test fun updateDialogManifestAndHistoryUseTheSameUserApprovedText() {
        val manifest = kotlinx.serialization.json.Json.parseToJsonElement(
            java.io.File("../update/sheepskip_update.json").readText()) as kotlinx.serialization.json.JsonObject
        assertEquals("\"2.3.261210.92\"", manifest.getValue("versionName").toString())
        assertEquals("2026121003", manifest.getValue("versionCode").toString())
        assertEquals(kotlinx.serialization.json.JsonPrimitive(ReleaseNotes.currentBody), manifest.getValue("notes"))
        val changelog = java.io.File("../update/sheepskip-changelog.txt").readText()
        val newest = changelog.substringBefore("羊跳跳 2.3.261210.90")
        assertEquals(ReleaseNotes.currentBody.lines(), newest.lines().filter { it.matches(Regex("[1-3]、.*")) })
        assertTrue(changelog.contains("羊跳跳 2.3.261210.90 更新说明"))
        assertTrue(changelog.contains("羊跳跳 2.2.261205.73 更新说明"))
    }

    @Test fun currentCopyIsVerbatimAndNotASeparatePublishedVersion() {
        assertEquals(listOf(
            "1、修复新装应用误进白名单。",
            "2、应用的筛选、排序选择后实时记忆状态，退出进程后保持不变。",
            "3、撤销天猫精灵、迅雷、彩云的额外动作限制，恢复原生规则动作。"
        ), ReleaseNotes.currentBody.lines())
        assertFalse(ReleaseNotes.history.any { it.body == ReleaseNotes.currentBody })
    }
}
