package com.holopengin.instantjpdict

import com.holopengin.instantjpdict.util.Deinflector
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * #67: what the popup's bookmark toggle actually saves. The shared Rust
 * formatter stamps the candidate; this exercises the Kotlin facade decode.
 */
class BookmarkCandidateTest {

    private val deinflector = Deinflector("{}".reader())

    @Test
    fun saves_the_first_rendered_headword_and_its_dictionary() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(
            core, "JMdict",
            terms = listOf(
                CoreTestSupport.TermRow("食べる", "たべる", """["to eat"]""")
            ),
        )
        val out = core.lookupText(deinflector, "食べる")!!.entries
        val candidate = out.single().bookmark
        assertNotNull(candidate)
        assertEquals("食べる", candidate!!.kanji)
        assertEquals("たべる", candidate.reading)
        assertEquals("JMdict", candidate.dictionaryName)
        assertEquals("to eat", candidate.definitionsText)
    }

    @Test
    fun the_same_headword_in_two_dictionaries_yields_distinct_keys() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(
            core, "JMdict",
            terms = listOf(CoreTestSupport.TermRow("君", "きみ", """["you"]""")),
        )
        CoreTestSupport.importDictionary(
            core, "KANJIDIC",
            terms = listOf(CoreTestSupport.TermRow("君", "きみ", """["lord"]""")),
        )
        val out = core.lookupText(deinflector, "君")!!.entries
        val jm = out.first { it.dictionaryName == "JMdict" }.bookmark!!
        val kd = out.first { it.dictionaryName == "KANJIDIC" }.bookmark!!
        assertEquals("君", jm.kanji)
        assertEquals("君", kd.kanji)
        assertNotEquals(jm.key, kd.key)
    }
}
