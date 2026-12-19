package com.sheepskip.app.engine

import li.gkd.app.subscription.RawSubscriptionParser
import org.junit.Assert.*
import org.junit.Test

class AuxRuleFilterTest {
    private fun sub(groups: String, pkg: String = "com.x") = RawSubscriptionParser.parse(
        "{id:900,name:'aux',version:1,apps:[{id:'$pkg',groups:[$groups]}]}")
    private val main = sub("{key:1,name:'主组',rules:[{matches:['A','B'],action:'click'}]}")
    private val index = AuxCoverage().apply { add(main) }

    @Test fun mainWinsByNameOrTargetEvenWithDifferentTimingAndAction() {
        val raw = sub("{key:9,name:'主组',rules:['C']},{key:1,name:'不同组',rules:[{matches:'B',action:'back',actionDelay:500},'A']}")
        val result = index.differences(raw)
        val group = result.apps.single().groups.single()
        assertEquals("不同组", group.name)
        assertEquals(listOf("A"), group.rules.single().matches)
        assertEquals(2, raw.apps.single().groups.size)
    }

    @Test fun titleFormattingDoesNotDuplicateActionsAndSeparatePagesSurvive() {
        val base = sub("{key:10,name:'功能类-自动[勾选]原图',activityIds:['.Album'],rules:['A']}")
        val extra = sub("""{key:10,name:'功能类-自动勾选原图',rules:[
            {activityIds:['com.x.Album'],matches:'B'}, {activityIds:['.Other'],matches:'A'}]}""")
        val result = AuxCoverage().apply { add(base) }.differences(extra)
        assertEquals(listOf(".Other"), result.apps.single().groups.single().rules.single().activityIds)
    }

    @Test fun packageIsolationAndAuxPriority() {
        val other = sub("{key:1,name:'主组',rules:['B']}", "com.y")
        assertEquals(1, index.differences(other).apps.size)
        index.add(other)
        assertTrue(index.differences(other).apps.isEmpty())
        assertEquals(1, AuxCoverage().apply { add(main) }.differences(other).apps.size)
    }

    @Test fun alternativesDoNotTurnContextIntoTargets() {
        val raw = sub("{key:2,name:'差异',rules:[{anyMatches:['B','C']},{matches:['B','D'],anyMatches:['B']}]}")
        val diff = index.differences(raw)
        val rules = diff.apps.single().groups.single().rules
        assertEquals(listOf("C"), rules.first().anyMatches)
        assertEquals(listOf("B", "D"), rules.last().matches)
        assertEquals(2, GkdNativeLoader.adapt(diff, "aux:test").ruleCount)
    }

    @Test fun danglingDependenciesAreWithdrawnTransitivelyNotPromoted() {
        val raw = sub("""{key:2,name:'链',rules:[{key:10,matches:'B'},{key:11,matches:'C',preKeys:[10]},
            {key:12,matches:'D',actionCdKey:11},{key:13,matches:'E',actionMaximumKey:12},'F']}""")
        assertEquals(listOf("F"), index.differences(raw).apps.single().groups.single().rules.single().matches)
    }

    @Test fun scopeMustSurviveAndUnrelatedKeysDoNotRescueBrokenChains() {
        fun linked(target: String) = sub("""{key:2,name:'前置',rules:[{key:10,matches:'$target'}]},
            {key:3,name:'后继',scopeKeys:[2],rules:[{matches:'Y',preKeys:[10]}]},
            {key:4,name:'其他',rules:[{key:10,matches:'Z'}]}""")
        assertEquals(3, index.differences(linked("X")).apps.single().groups.size)
        assertEquals(4, index.differences(linked("B")).apps.single().groups.single().key)
    }

    @Test fun noAuxGlobalRules() {
        val raw = RawSubscriptionParser.parse("{id:1,name:'x',version:1,globalGroups:[{key:0,name:'全局',rules:[{matches:'A'}]}]} ")
        assertTrue(index.differences(raw).globalGroups.isEmpty())
    }

    @Test fun truncatedJson5IsRejectedBeforeAnyWrite() {
        assertTrue(runCatching { GkdNativeLoader.load("{id:1,name:'x',version:1,apps:[{") }.isFailure)
        val source = java.io.File("src/main/java/com/sheepskip/app/engine/SubscriptionClient.kt").readText()
        val body = source.substringAfter("fun refreshAux(").substringBefore("internal fun mergeAuxIncremental")
        assertTrue(body.indexOf("GkdNativeLoader.load(text)") in 0 until body.indexOf("writeAtomically("))
        assertTrue(body.contains("解析失败") && body.contains("identity_mismatch"))
    }
}
