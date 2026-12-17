package com.holopengin.instantjpdict

import com.holopengin.instantjpdict.util.DeinflectionChain
import com.holopengin.instantjpdict.util.Deinflector
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #62: deinflection chains ride the lookup pass into the popup. */
class DeinflectionChainTest {

    private fun testDeinflector() = Deinflector(
        """
        {
          "past": [{"kanaIn": "た", "kanaOut": "る", "rulesIn": [], "rulesOut": ["v1"]}],
          "causative": [{"kanaIn": "させる", "kanaOut": "る", "rulesIn": [], "rulesOut": ["v1"]}]
        }
        """.trimIndent().reader()
    )

    // ── Deinflector: reasons are readable labels, not kana fragments ──

    @Test
    fun reasons_carryRuleNames() {
        val hit = testDeinflector().deinflect("たべた").first { it.term == "たべる" }
        assertEquals(listOf("past"), hit.reasons)
    }

    @Test
    fun reasons_accumulateOutermostFirst_multiStep() {
        val hit = testDeinflector().deinflect("たべさせた").first { it.term == "たべる" }
        assertEquals(listOf("past", "causative"), hit.reasons)
    }

    @Test
    fun identityResult_hasNoReasons() {
        val self = testDeinflector().deinflect("たべた").first { it.term == "たべた" }
        assertTrue(self.reasons.isEmpty())
    }

    // ── DeinflectionChain.label ──

    @Test
    fun label_singleStep() {
        assertEquals("たべた → たべる · past", DeinflectionChain("たべた", listOf("past")).label("たべる"))
    }

    @Test
    fun label_multiStep() {
        assertEquals(
            "たべさせた → たべる · past · causative",
            DeinflectionChain("たべさせた", listOf("past", "causative")).label("たべる")
        )
    }

    @Test
    fun lookup_attachesChainToDeinflectedTermOnly() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(
            core, "JMdict",
            terms = listOf(
                CoreTestSupport.TermRow("たべた", "たべた", """["x"]""", rules = "v1"),
                CoreTestSupport.TermRow("たべる", "たべる", """["to eat"]""", rules = "v1"),
            ),
        )
        val out = core.lookupText(testDeinflector(), "たべた")!!.entries
        val byTerm = out.associateBy { it.term }
        assertNull(byTerm.getValue("たべた").deinflection)
        assertEquals(DeinflectionChain("たべた", listOf("past")), byTerm.getValue("たべる").deinflection)
    }
}
