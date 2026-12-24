package com.sheepskip.app.engine

import com.sheepskip.app.data.*
import com.sheepskip.app.ui.pages.appListStamp
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class CacheIsolationTest {
    private val first = FileGeneration(8, 512, 42, 12)
    private val replaced = first.copy(inode = 9)
    private val aux = AuxSourceModels.FIXED_5506.config
    private fun source(id: Long = aux.expectedId, version: Int = 1, text: String = "skip") =
        """{id:$id,name:'sub',version:$version,apps:[{id:'app.a',groups:[{key:5,name:'group-$id',rules:[{matches:'[text="$text"]'}]}]}]}"""
    private fun parsed(text: String = source()) = SubscriptionClient.AuxBase(text, GkdNativeLoader.load(text).subscription)
    private fun model() = Rule("id", RuleSource.USER, RuleCategory.SPLASH, "app.a", "[text=\"skip\"]",
        skipType = "splash", gestureBounds = intArrayOf(1, 2, 3, 4))

    @Test fun previousHostVersionIconIndexRemainsByteForByteReadable() {
        val file = File.createTempFile("icons-v4-", ".bin")
        try {
            java.io.DataOutputStream(file.outputStream()).use { out ->
                out.writeInt(0x534B4150); out.writeInt(4); out.writeInt(2026121701)
                out.writeInt(77); out.writeInt(1)
                out.writeUTF("app.bank"); out.writeUTF("Bank"); out.writeLong(123L)
                out.writeInt(0); out.writeInt(12)
                out.writeInt(1); out.writeInt(1); out.writeInt(0xff00ff00.toInt())
            }
            val before = file.readBytes()
            val (index,start) = checkNotNull(AppIconCache.readIndex(file))
            assertEquals(77,index.fp)
            assertEquals(123L,index.byPkg.getValue("app.bank").mtime)
            assertEquals(file.length()-12,start)
            assertArrayEquals(before,file.readBytes())
            java.io.RandomAccessFile(file,"rw").use { it.seek(8); it.writeInt(2026121802) }
            assertEquals(index.entries.single().pkg,AppIconCache.readIndex(file)!!.first.entries.single().pkg)
        } finally { file.delete() }
    }

    @Test fun iconEncodingUsesZeroOffsetBufferAndPreservesRawPixels() {
        val raw = byteArrayOf(0x33, 0x22, 0x11, 0xff.toByte(), 0x33, 0x2b, 0x22, 0x80.toByte())
        var copies = 0
        val encoded = AppIconCache.encodeIconBuffer(2, 1, raw.size) { pixels ->
            assertEquals(0, pixels.position())
            assertEquals(0, pixels.arrayOffset())
            assertEquals(raw.size, pixels.remaining())
            pixels.put(raw)
            copies++
        }
        assertEquals(1, copies)
        val data = java.nio.ByteBuffer.wrap(encoded)
        assertEquals(2, data.int)
        assertEquals(1, data.int)
        val payload = ByteArray(raw.size)
        data.get(payload)
        assertArrayEquals(raw, payload)
        assertFalse(data.hasRemaining())
    }

    @Test fun bitmapEncodingUsesTheTestedRawCopyPathNotArgbIntegerConversion() {
        val source = File("src/main/java/com/sheepskip/app/data/AppIconCache.kt").readText()
            .substringAfter("fun encodeIcon(bmp:").substringBefore("internal fun encodeIconBuffer(")
        assertTrue(source.contains("encodeIconBuffer(bmp.width, bmp.height, bmp.byteCount)"))
        assertTrue(source.contains("bmp.copyPixelsToBuffer(it)"))
        assertFalse(source.contains("getPixels("))
    }

    @Test fun apkInstallAndAssetChangesInvalidateIndependently() {
        val key = RuleCache.baselineKey(141, 100L, "asset-a")
        assertEquals(key, RuleCache.baselineKey(141, 100L, "asset-a"))
        assertNotEquals(key, RuleCache.baselineKey(142, 100L, "asset-a"))
        assertNotEquals(key, RuleCache.baselineKey(141, 101L, "asset-a"))
        assertNotEquals(key, RuleCache.baselineKey(141, 100L, "asset-b"))
    }

    @Test fun onlyCommittedSnapshotsMatchAndDeletionDoesNotReviveOldData() {
        val cache = CommittedSnapshot<String>()
        assertNull(cache.current(null))
        cache.publish(first, "data")
        assertEquals("data", cache.current(first.copy()))
        assertNull(cache.current(replaced))
        assertNull(cache.current(null))
        assertEquals("data", cache.last)
        cache.publish(null, "empty")
        assertNull(cache.current(first))
        assertEquals("empty", cache.current(null))
    }

    @Test fun mainReloadReusesOnlyUnchangedFilesAndDropsDeletedCopies() {
        val cache = ParsedSources()
        val initial = cache.read("main", null, { first }) { parsed(source(1)) }
        assertEquals(1L, initial?.id)
        assertSame(initial, cache.read("main", null, { first }) { error("unexpected parse") })
        val changed = cache.read("main", null, { replaced }) { parsed(source(2)) }
        assertEquals(2L, changed?.id)
        assertNull(cache.read("main", null, { null }) { error("deleted file") })
        assertNull(cache.read("main", null, { replaced }) { null })
    }

    @Test fun metadataChangesReuseRawRulesAndHistorySlotsExpireIndependently() {
        val cache = ParsedSources()
        val slot = "aux:${aux.key}"
        val initial = cache.read(slot, aux, { first }) { parsed() }
        val history = cache.read("main-history:2", null, { replaced }) { parsed(source(2)) }
        val moved = aux.copy(name = "renamed", primaryUrl = "https://example.org/new", mirrorUrls = emptyList(), addressChanged = true)
        for (c in listOf(moved, moved.copy(primaryUrl = "", detachedUrlHash = "detached"))) {
            assertSame(initial, cache.read(slot, c, { first }) { error("metadata reparse") })
        }
        cache.retainAux(setOf(slot))
        assertSame(history, cache.read("main-history:2", null, { replaced }) { error("history reparse") })
        cache.retainHistory(emptySet())
        assertNull(cache.read("main-history:2", null, { replaced }) { null })
        assertSame(initial, cache.read(slot, aux, { first }) { error("aux evicted") })
    }

    @Test fun changedDuringReadNeverPublishes() {
        val cache = ParsedSources()
        var key = first
        val result = runCatching { cache.read("main", null, { key }) { key = replaced; parsed() } }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertNull(cache.read("main", null, { first }) { null })
        assertNull(cache.read("main", null, { replaced }) { null })
    }

    @Test fun auxIdentityRemovalAndReenableInvalidateOnlyThatSlot() {
        val cache = ParsedSources()
        val main = cache.read("main", null, { first }) { parsed(source(1)) }
        val slot = "aux:${aux.key}"
        val initial = cache.read(slot, aux, { null }) { parsed() }
        assertNotNull(initial)
        assertSame(initial, cache.read(slot, aux.copy(), { null }) { error("unexpected parse") })
        assertNull(cache.read(slot, aux.copy(expectedId = 99), { null }) { null })
        assertNotNull(cache.read(slot, aux, { null }) { parsed() })
        cache.retainAux(emptySet())
        assertNull(cache.read(slot, aux, { null }) { null })
        assertSame(main, cache.read("main", null, { first }) { error("main evicted") })
    }

    @Test fun retryDamagedAuxEvenIfFileGenerationDidNotChange() {
        val file = File.createTempFile("aux", ".json5")
        try {
            val cache = ParsedSources()
            fun read() = cache.read("aux:${aux.key}", aux, { first }) {
                SubscriptionClient.selectAuxBase(aux, file) { source() }
            }
            file.writeText("{")
            assertEquals(1, read()?.version)
            file.writeText(source(version = 2))
            val restored = read()
            assertEquals(2, restored?.version)
            assertSame(restored, read())
        } finally { file.delete() }
    }

    @Test fun precedingSourceCanExitAndReturnWithoutReparsingLaterSource() {
        val cache = ParsedSources()
        var parses = 0
        fun raw() = checkNotNull(cache.read("aux:${aux.key}", aux, { first }) { parses++; parsed() })
        fun count(covered: Boolean): Int {
            val coverage = AuxCoverage()
            if (covered) coverage.add(parsed(source(7)).subscription)
            return coverage.differences(raw()).apps.sumOf { it.groups.size }
        }
        assertEquals(0, count(true))
        assertEquals(1, count(false))
        assertEquals(0, count(true))
        assertEquals(1, raw().apps.single().groups.size)
        assertEquals(1, parses)
    }

    @Test fun cachedModelDoesNotShareActionsOrCoordinates() {
        val original = model().apply { isGlobal = true; isGlobalSplash = true; actionCount = 4; failCount = 5 }
        val copy = original.freshModel()
        assertTrue(copy.isGlobal && copy.isGlobalSplash)
        assertEquals(0, copy.actionCount)
        assertEquals(0, copy.failCount)
        copy.actionCount++
        copy.gestureBounds!![0] = 11
        assertEquals(4, original.actionCount)
        assertEquals(1, original.gestureBounds!![0])
    }

    @Test fun draftChangesRemainIsolatedAndStaleTargetsDoNotCompareEqual() {
        val conditions = mutableListOf("a", "b")
        val original = LearnCandidate("app.a", "A", null, "skip", null, null, null, null,
            intArrayOf(0, 1, 5, 8), null, 0, 100L, step = 1, batch = 100L, conditions = conditions)
        val copy = original.draftCopy()
        assertEquals(original, copy)
        copy.bounds[0]++
        assertNotEquals(original, copy)
        assertEquals(0, original.bounds[0])
        conditions.clear()
        assertEquals(2, copy.conditions.size)
        copy.strategy = LearnStrategy.TEXT
        assertEquals(LearnStrategy.AUTO, original.strategy)
        assertNotEquals(original, original.copy(parentViewId = "changed"))
        assertNotEquals(original, original.copy(index = 1))
    }

    @Test fun sessionMergePreservesNonAdHistoryAndProtectsMutableInput() {
        val types = mutableSetOf("splash", "full_ad")
        val ad = SkipRecord("app.a", "A", 1L, "splash", "skip", "id", splashSession = "s", hitTypes = types)
        val nonAd = ad.copy(category = "feature", hitTypes = emptySet())
        val original = RecordHistory(emptyList(), listOf(nonAd))
        val next = checkNotNull(original.updated(ad, false))
        types.clear()
        assertTrue(original.ads.isEmpty())
        assertEquals(2, next.ads.single().hitTypes.size)
        assertNull(next.updated(ad.copy(pkg = "app.b"), true))
        assertNull(next.updated(ad.copy(splashSession = "other"), true))
        val merged = checkNotNull(next.updated(ad.copy(time = 2L), true))
        assertEquals(2L, merged.ads.single().time)
        assertEquals(1L, next.ads.single().time)
        assertEquals(listOf(nonAd), merged.other)
    }

    @Test fun badgeStampChangesForSameIdEditsButIgnoresRuntimeCounters() {
        fun stamp(r: Rule, revision: Long = 1) = appListStamp(revision, emptyList(), listOf(r))
        val r = model()
        val key = stamp(r)
        r.actionCount++
        assertEquals(key, stamp(r))
        assertNotEquals(key, stamp(r, 2))
        assertNotEquals(key, stamp(r.copy(pkg = "app.b")))
        assertNotEquals(key, stamp(r.copy(category = RuleCategory.INAPP)))
        assertNotEquals(key, stamp(r.copy(skipType = "full_ad")))
    }
}
