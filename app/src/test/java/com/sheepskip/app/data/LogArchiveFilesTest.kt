package com.sheepskip.app.data

import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import org.junit.Assert.*
import org.junit.Test

class LogArchiveFilesTest {
    private val publish: (java.io.File, java.io.File) -> Unit = { from, to ->
        Files.move(from.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        Unit
    }
    @Test fun atomicSaveReplacesSameIdAndSurvivesWriterFailure() {
        val dir = Files.createTempDirectory("log-archive-test").toFile()
        try {
            fun save(text: String) = LogArchiveFiles.write(dir, "session", publish = publish) { z ->
                z.putNextEntry(ZipEntry("data")); z.write(text.toByteArray()); z.closeEntry()
            }
            save("first")
            assertTrue(runCatching { LogArchiveFiles.write(dir, "session", publish = publish) { error("disk_failure") } }.isFailure)
            fun text() = ZipFile(dir.resolve("session.zip")).use { it.getInputStream(it.getEntry("data")).reader().readText() }
            assertEquals("first", text())
            save("second")
            assertEquals("second", text())
            assertEquals(1, dir.listFiles()!!.size)
        } finally { dir.listFiles()?.forEach { it.delete() }; dir.delete() }
    }

    @Test fun oldArchiveRecoversAllStreamsWithoutModifyingIt() {
        val dir = Files.createTempDirectory("log-streams").toFile()
        try {
            LogArchiveFiles.write(dir, "old", publish = publish) { z ->
                fun stream(name: String, data: String) {
                    z.putNextEntry(ZipEntry("$name.jsonl")); z.write(data.toByteArray()); z.closeEntry()
                }
                stream("关键事件", """{"timeMs":1,"fields":{"pkg":"com.extra","foregroundPkg":"com.both"}}""")
                stream("匹配诊断", "broken\n" + """{"timeMs":2,"fields":{"packageName":"com.both","pkg":"bad id"}}""")
                stream("节点与操作", """{"timeMs":3,"pkg":"com.last"}""")
            }
            val file = dir.resolve("old.zip")
            val before = file.readBytes()
            val meta = LogArchive("old", "diagnostic", 2L, 3L, listOf("com.session"))
            ZipFile(file).use { zip ->
                val result = ArchiveAppIndex(meta).restore(zip)
                assertEquals(listOf("com.session", "com.both", "com.last"), result.apps)
                assertEquals(listOf("com.extra"), result.extraApps)
                val run = ArchiveAppIndex(meta.copy(kind = "run", apps = emptyList())).restore(zip)
                assertEquals(listOf("com.extra", "com.both", "com.last"), run.apps)
                assertTrue(run.extraApps!!.isEmpty())
            }
            assertArrayEquals(before, file.readBytes())
        } finally { dir.deleteRecursively() }
    }

    @Test fun sameSecondSharesKeepReadableNamesAndIndependentContents() {
        val dir = Files.createTempDirectory("log-share").toFile()
        try {
            val end = java.util.GregorianCalendar(2026, 11, 15, 10, 20, 30).timeInMillis
            val first = LogArchive("one", "run", end, end)
            val a = LogArchiveFiles.exportFile(dir, first) { it.writeText("first") }
            val b = LogArchiveFiles.exportFile(dir, first.copy(id = "two")) { it.writeText("second") }
            assertEquals("羊跳跳_运行日志_20261215_102030.zip", a.name)
            assertEquals("羊跳跳_诊断日志_20261215_102030.zip", first.copy(kind = "diagnostic").displayName())
            assertEquals(a.name, b.name)
            assertEquals("first", a.readText()); assertEquals("second", b.readText())
        } finally { dir.deleteRecursively() }
    }

    @Test fun pathTraversalAndQuotaCannotOverwriteSavedArchive() {
        val dir = Files.createTempDirectory("log-quota-test").toFile()
        try {
            assertTrue(runCatching { LogArchiveFiles.write(dir, "../outside", publish = publish) {} }.isFailure)
            LogArchiveFiles.write(dir, "old", publish = publish) { it.putNextEntry(ZipEntry("data")); it.write(byteArrayOf(1)); it.closeEntry() }
            val before = dir.resolve("old.zip").readBytes()
            assertTrue(runCatching { LogArchiveFiles.write(dir, "old", limit = 1, publish = publish) {} }.isFailure)
            assertArrayEquals(before, dir.resolve("old.zip").readBytes())
        } finally { dir.listFiles()?.forEach { it.delete() }; dir.delete() }
    }
}
