package li.gkd.app.matching.query

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class QueryNodePinsTest {
    @Test fun pinsAreIdentityScopedAndNestedScopesRestoreOnFailure() {
        val pins = QueryNodePins()
        data class Node(val id: Int)
        val root = Node(1)
        val sameShapeDifferentObject = Node(1)
        val child = Node(2)
        val outside = Node(3)
        assertFalse(pins.contains(root))

        pins.enter(root)
        try {
            assertTrue(pins.contains(root))
            assertFalse(pins.contains(sameShapeDifferentObject))
            assertFalse(pins.contains(child))
            pins.pin(child)
            pins.pin(null)
            assertTrue(pins.contains(child))
            var expiryChecks = 0
            assertSame(child, pins.fresh(child) { expiryChecks++; sameShapeDifferentObject })
            assertEquals(0, expiryChecks)
            assertNull(pins.fresh(outside) { expiryChecks++; null })
            assertEquals(1, expiryChecks)

            pins.enter(null)
            try {
                assertFalse(pins.contains(root))
                assertFalse(pins.contains(child))
                pins.pin(sameShapeDifferentObject)
                assertTrue(pins.contains(sameShapeDifferentObject))
                assertThrows(IllegalStateException::class.java) {
                    throw IllegalStateException("inner query aborted")
                }
            } finally {
                pins.exit()
            }

            assertTrue(pins.contains(root))
            assertTrue(pins.contains(child))
            assertFalse(pins.contains(sameShapeDifferentObject))
        } finally {
            pins.exit()
        }
        assertFalse(pins.contains(root))
        assertFalse(pins.contains(child))
        assertFalse(pins.contains(sameShapeDifferentObject))
        var checks = 0
        assertNull(pins.fresh(root) { checks++; null })
        assertNull(pins.fresh(child) { checks++; null })
        assertEquals(2, checks)
    }

    @Test fun warmCacheHitsStayReusableAcrossPositiveAndExclusionPassesUntilQueryEnds() {
        for (ttl in listOf(1000L, 2000L)) {
            data class CachedNode(val expiresAt: Long)
            val pins = QueryNodePins()
            val original = List(201) { CachedNode(ttl) }
            val cache = original.toMutableList()
            var now = ttl - 1
            var expiryChecks = 0
            var physicalReads = 0
            fun read(index: Int): CachedNode {
                val cached = cache[index]
                return pins.fresh(cached) {
                    expiryChecks++
                    cached.takeIf { now < it.expiresAt }
                } ?: CachedNode(now + ttl).also {
                    physicalReads++
                    cache[index] = it
                    pins.pin(it)
                }
            }
            pins.enter(null)
            try {
                original.indices.forEach { assertSame(original[it], read(it)) }
                now = ttl + 1
                val exclusions = original.indices.map(::read)
                assertEquals("accepted warm hits must not be reread during this query", 0, physicalReads)
                assertEquals(201, expiryChecks)
                exclusions.forEachIndexed { index, node -> assertSame(original[index], node) }
            } finally {
                pins.exit()
            }
            original.indices.forEach { read(it) }
            assertEquals("next query still expires every old cache entry", 201, physicalReads)
            assertEquals(402, expiryChecks)
        }
    }

    @Test fun expiredCacheHitsAreNeverPromotedToQueryPins() {
        val pins = QueryNodePins()
        val expired = Any()
        var checks = 0
        pins.enter(null)
        try {
            repeat(2) {
                assertNull(pins.fresh(expired) { checks++; null })
                assertFalse(pins.contains(expired))
            }
            assertEquals(2, checks)
        } finally {
            pins.exit()
        }
    }

    @Test fun acceptingCacheHitsNeverResurrectsClearedOrReplacedEntries() {
        data class Node(val id: Int)
        val original = Node(1)
        val replacement = Node(1)
        val cache = mutableMapOf(0 to original)
        val pins = QueryNodePins()
        pins.enter(null)
        try {
            assertSame(original, pins.fresh(cache[0]) { cache[0] })
            assertTrue(pins.contains(original))
            cache.clear()
            assertNull(pins.fresh(cache[0]) { cache[0] })
            cache[0] = replacement
            assertNull(pins.fresh(cache[0]) { null })
            assertFalse(pins.contains(replacement))
        } finally {
            pins.exit()
        }
    }

    @Test fun acceptedHitsAreIdentityScopedAndDoNotLeakToNestedOrInactiveQueries() {
        data class Node(val id: Int)
        val outer = Node(1)
        val equalCopy = Node(1)
        val inner = Node(2)
        val pins = QueryNodePins()
        assertSame(outer, pins.fresh(outer) { outer })
        assertFalse(pins.contains(outer))
        pins.enter(null)
        try {
            assertSame(outer, pins.fresh(outer) { outer })
            assertTrue(pins.contains(outer))
            assertFalse(pins.contains(equalCopy))
            pins.enter(null)
            try {
                assertNull(pins.fresh(outer) { null })
                assertSame(inner, pins.fresh(inner) { inner })
                assertTrue(pins.contains(inner))
            } finally {
                pins.exit()
            }
            assertTrue(pins.contains(outer))
            assertFalse(pins.contains(inner))
        } finally {
            pins.exit()
        }
        assertNull(pins.fresh(outer) { null })
        assertNull(pins.fresh(inner) { null })
    }

    @Test fun failedFreshnessChecksPropagateWithoutPinningTheirArgument() {
        val pins = QueryNodePins()
        val node = Any()
        val errors = listOf(IllegalStateException("incomplete"),
            java.util.concurrent.CancellationException("cancelled"), InterruptedException("interrupted"))
        pins.enter(null)
        try {
            for (error in errors) {
                val thrown = assertThrows(error.javaClass) { pins.fresh(node) { throw error } }
                assertSame(error, thrown)
                assertFalse(pins.contains(node))
            }
        } finally {
            pins.exit()
        }
    }

    @Test fun siblingPrefetchIsOnlyAnArticleApi33HintForMultiChildParents() {
        for (sdk in listOf(24, 26, 32, 33, 37)) {
            for (article in listOf(false, true)) {
                for (count in listOf(0, 1, 2, 512)) {
                    assertEquals("sdk=$sdk article=$article children=$count",
                        sdk >= 33 && article && count > 1,
                        ArticleChildPrefetch.enabled(sdk, article, count))
                }
            }
        }
    }

    @Test fun childPrefetchKeepsLegacyReadsAndFailurePropagationWithoutRetry() {
        val source = File("src/main/java/li/gkd/app/matching/query/A11yQueryContext.kt").readText()
        val child = source.substringAfter("private fun getA11Child(").substringBefore("private fun getA11Parent(")
        assertTrue(child.contains("ArticleChildPrefetch.enabled(Build.VERSION.SDK_INT, prefetchArticleChildren, node.childCount)"))
        assertTrue(child.contains("val prefetchSiblings = prefetchArticleChildren && Build.VERSION.SDK_INT >= 33 &&"))
        assertTrue(child.indexOf("val prefetchSiblings =") < child.indexOf("measure(NodeReadOperation.Child"))
        assertTrue(child.contains("if (prefetchSiblings && Build.VERSION.SDK_INT >= 33)"))
        val query = source.substringAfter("fun queryRule(")
        assertTrue(query.contains("prefetchArticleChildren: Boolean = false"))
        assertTrue(query.contains("val previousPrefetch = this.prefetchArticleChildren"))
        assertTrue(query.contains("this.prefetchArticleChildren = prefetchArticleChildren"))
        assertTrue(query.substringAfter("} finally {").contains("this.prefetchArticleChildren = previousPrefetch"))
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertTrue(host.contains("prefetchArticleChildren = article"))
        assertTrue(child.contains("node.getChild(index,"))
        assertTrue(child.contains("AccessibilityNodeInfo.FLAG_PREFETCH_SIBLINGS"))
        assertTrue(child.contains("AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID"))
        assertTrue(child.contains("else node.getChild(index)"))
        assertFalse(child.contains("FLAG_PREFETCH_UNINTERRUPTIBLE"))
        assertFalse(child.contains("catch"))
        assertTrue(child.contains("measure(NodeReadOperation.Child"))
        assertTrue(child.contains("?.setGeneratedTime()"))
    }

    @Test fun everyCachedNodePathBypassesOnlyTtlAndQueryRuleAlwaysClosesTheScope() {
        val source = File("src/main/java/li/gkd/app/matching/query/A11yQueryContext.kt").readText()
        val pins = source.substringAfter("internal class QueryNodePins").substringBefore("/** Relationship-table entries")
        assertTrue(pins.contains("Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())"))
        assertTrue(pins.contains("check(previous.isNotEmpty())"))
        val fresh = source.substringAfter("private fun freshCached(").substringBefore("private fun getCacheRoot(")
        assertTrue(fresh.contains("queryNodePins.fresh(node) { node.notExpiredNode }"))
        val root = source.substringAfter("private fun getCacheRoot(").substringBefore("private fun getCacheParent(")
        assertTrue(root.contains("val raw = rootCache.value"))
        assertTrue(root.contains("val cached = freshCached(raw)"))
        assertTrue(root.contains("rootCache.value = fresh"))
        assertTrue(root.contains("queryNodePins.pin(fresh)"))
        val parent = source.substringAfter("private fun getCacheParent(").substringBefore("private fun requireQueryRoot(")
        assertTrue(parent.contains("val raw = parentCache[node]"))
        assertTrue(parent.contains("val cached = freshCached(raw)"))
        assertTrue(parent.contains("queryNodePins.pin(this)"))
        assertTrue(parent.contains("queryNodePins.pin(node)"))
        val child = source.substringAfter("private fun getCacheChild(").substringBefore("private fun getPureIndex(")
        assertTrue(child.contains("val raw = childCache[node to index]"))
        assertTrue(child.contains("val cached = freshCached(raw)"))
        assertTrue(child.contains("queryNodePins.pin(child)"))
        val query = source.substringAfter("fun queryRule(")
        assertTrue(query.contains("if (pinQueryNodes) queryNodePins.enter(rootCache.value)"))
        assertTrue(query.contains("if (pinQueryNodes) queryNodePins.exit()"))
        assertTrue(query.indexOf("queryNodePins.enter") < query.indexOf("recordRuleQuery("))
        assertTrue(query.indexOf("queryNodePins.exit") < query.lastIndexOf("currentRule = null"))
        val clear = source.substringAfter("fun clearNodeCache(").substringBefore("private var lastAppChangeTime")
        assertFalse(clear.contains("queryNodePins"))
    }

    @Test fun onlyArticleRulesOptIntoQueryPinsAndOtherFlowsKeepNativeLifetimes() {
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        val call = host.substringAfter("val model = start.catalog?.identities?.get(rule)").substringBefore("} catch (error: MatchNodeReadUnavailable)")
        assertTrue(call.contains("InAppAdActionSafety.flow(it) == InAppAdActionSafety.Flow.ARTICLE"))
        assertTrue(call.contains("pinQueryNodes = article"))
        assertTrue(call.contains("InAppAdActionSafety.flow(it, rule.parameters.preKeys)"))
        assertTrue(call.contains("batchTextExclusions = article"))
    }
}
