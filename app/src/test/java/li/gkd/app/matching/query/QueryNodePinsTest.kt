package li.gkd.app.matching.query

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class NativeNodeCacheTest {
    private val source = File("src/main/java/li/gkd/app/matching/query/A11yQueryContext.kt").readText()

    @Test fun defaultPlatformReadKeepsCancellationMeasurementAndFailurePropagation() {
        val child = source.substringAfter("private fun getA11Child(").substringBefore("private fun getA11Parent(")
        assertTrue(child.contains("guardInterrupt()"))
        assertTrue(child.contains("measure(NodeReadOperation.Child"))
        assertTrue(child.contains("else node.getChild(index)"))
        assertTrue(child.contains("?.setGeneratedTime()"))
        assertFalse(child.contains("catch"))
        assertTrue(child.contains("if (siblings && android.os.Build.VERSION.SDK_INT >= 33)"))
        assertTrue(child.contains("FLAG_PREFETCH_SIBLINGS or"))
        assertTrue(child.contains("FLAG_PREFETCH_DESCENDANTS_HYBRID"))
        assertFalse(child.contains("FLAG_PREFETCH_UNINTERRUPTIBLE"))
        assertTrue(child.indexOf("val siblings =") in 0 until child.indexOf("measure(NodeReadOperation.Child"))
    }

    @Test fun windowVetoHintsOnlyOncePerParentWithRemainingSiblings() {
        val reads = WindowVetoReads<Int>()
        assertFalse(reads.requestSiblings(1, 0, 1))
        assertFalse(reads.requestSiblings(2, 1, 2))
        assertFalse(reads.requestSiblings(3, 0, 51))
        assertTrue(reads.requestSiblings(4, 0, 44))
        repeat(43) { assertFalse(reads.requestSiblings(4, it + 1, 44)) }
        assertTrue(reads.requestSiblings(5, 8, 37))
        assertFalse(reads.requestSiblings(5, 9, 37))
        assertTrue(reads.requestSiblings(6, 0, 2))
        assertEquals(50, reads.reads)
        assertEquals(3, reads.hints)
        assertTrue(WindowVetoReads<Int>().requestSiblings(4, 0, 44))
    }

    @Test fun everyCachedNodeUsesNativeExpiryEvenDuringLongQueries() {
        for (key in listOf("rootCache.value", "parentCache[node]", "childCache[node to index]"))
            assertTrue(key, source.contains("val cached = $key.notExpiredNode"))
        assertFalse(source.contains("queryNodePins"))
        assertFalse(source.contains("checkNewerWork"))
    }

    @Test fun nativeDfsHonorsLimitsAndYieldsBeforeOpeningChildren() {
        val dfs = source.substringAfter("override fun getDescendants(").substringBefore(".withQueryLimit(MAX_DESCENDANTS_SIZE")
        // The shared traversal's order, cycle handling and read counts are tested with live iterators.
        assertTrue(dfs.contains("super.getDescendants(node)"))
        assertTrue(source.substringAfter("override fun getChildren(").substringBefore("override fun getParent(")
            .contains("getCacheChildren(node)"))
        assertFalse(dfs.contains("toMutableList()"))
        assertTrue(source.contains(".withQueryLimit(MAX_DESCENDANTS_SIZE, MatchQueryIncompleteReason.DescendantLimit)"))
        assertTrue(source.contains("MatchQueryIncompleteReason.ChildLimit"))
        assertFalse(source.contains("ArticleViewport"))
    }
}
