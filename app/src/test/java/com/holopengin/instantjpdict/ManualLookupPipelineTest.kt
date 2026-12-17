package com.holopengin.instantjpdict

import com.holopengin.instantjpdict.data.CoreDatabase
import com.holopengin.instantjpdict.util.Deinflector
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #89: the manual lookup runs the SAME shared core chain as a tap.
 *
 * These tests exercise the Kotlin facade against the real Rust `DictionaryHandle`
 * on an in-memory database, so the chain under test is the one shared with the
 * desktop client.
 */
class ManualLookupPipelineTest {

    private fun testDeinflector() = Deinflector(
        """
        {
          "past": [{"kanaIn": "た", "kanaOut": "る", "rulesIn": [], "rulesOut": ["v1"]}]
        }
        """.trimIndent().reader()
    )

    private fun term(
        kanji: String,
        reading: String,
        definitions: String = """["to eat"]""",
        rules: String = "v1",
    ) = CoreTestSupport.TermRow(kanji, reading, definitions, rules = rules)

    private fun controllerWith(core: CoreDatabase): OcrOverlayStateController =
        OcrOverlayStateController().apply {
            deinflector = testDeinflector()
            this.core = core
        }

    @Test
    fun lookupTextResolvesAWordThroughTheSharedChain() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(core, "JMdict", terms = listOf(term("食べる", "たべる")))
        val c = controllerWith(core)

        val out = c.lookupText("食べる")

        assertEquals(listOf("食べる"), out.map { it.term })
        assertEquals("JMdict", out[0].dictionaryName)
    }

    @Test
    fun lookupText_deinflectsExactlyLikeTheTapPathWould() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(core, "JMdict", terms = listOf(term("食べる", "たべる")))
        val c = controllerWith(core)

        val out = c.lookupText("食べた")

        val hit = out.first { it.term == "食べる" }
        assertEquals("past", hit.deinflection?.steps?.single())
        assertEquals("食べた", hit.deinflection?.surface)
        assertTrue(out.none { it.term == "食べた" })
    }

    @Test
    fun lookupText_searchesTheLongestMatchStartingAtTheFirstCharacter() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(core, "JMdict", terms = listOf(term("食べる", "たべる")))
        val c = controllerWith(core)

        val out = c.lookupText("食べる。")

        assertEquals(listOf("食べる"), out.map { it.term })
    }

    @Test
    fun lookupText_appendsThePerKanjiSecondPass() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(
            core, "JMdict",
            terms = listOf(term("食", "たべる", """["eat"]""")),
        )
        CoreTestSupport.importDictionary(
            core, "KANJIDIC",
            kanji = listOf(
                CoreTestSupport.KanjiRow("食", onyomi = "ショク", kunyomi = "たべる", definitions = """["food"]""")
            ),
        )
        val c = controllerWith(core)

        val out = c.lookupText("食")

        assertTrue("the KANJIDIC kanji row is appended", out.any { it.dictionaryName == "KANJIDIC" })
    }

    @Test
    fun lookupDefinitionTextSearchesGlossesAndReturnsTheStandardCard() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(
            core, "JMdict",
            terms = listOf(term("食べる", "たべる", """["to eat"]""")),
        )
        val c = controllerWith(core)

        val out = c.lookupDefinitionText("eat")

        assertEquals(listOf("食べる"), out.map { it.term })
        assertEquals("JMdict", out[0].dictionaryName)
    }

    @Test
    fun definitionResultsRenderInRankedOrder() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(
            core, "JMdict",
            terms = listOf(
                term("立てる", "たてる", """["to stand","to set up","to erect","to plant"]"""),
                term("植物", "しょくぶつ", """["plant","vegetation"]"""),
            ),
        )
        val c = controllerWith(core)

        val out = c.lookupDefinitionText("plant")

        assertEquals(listOf("植物", "立てる"), out.map { it.term })
    }

    @Test
    fun structuredJitendexGlossIsSearchableThroughItsPlainText() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(
            core, "Jitendex",
            terms = listOf(
                term(
                    "食べる", "たべる",
                    """[{"type":"structured-content","content":[{"tag":"span","content":"to eat"}]}]""",
                )
            ),
        )
        val c = controllerWith(core)

        val out = c.lookupDefinitionText("eat")

        assertEquals(listOf("食べる"), out.map { it.term })
    }

    @Test
    fun definitionLookupIgnoresJsonMarkupKeyMatches() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(
            core, "JMdict",
            terms = listOf(
                term("日本語", "にほんご", """[{"tag":"span","content":"日本語"}]"""),
                term("スパン", "スパン", """["span"]"""),
            ),
        )
        val c = controllerWith(core)

        val out = c.lookupDefinitionText("span")

        assertEquals(listOf("スパン"), out.map { it.term })
    }

    @Test
    fun romajiUsesTheSameKanaChainRatherThanASecondSearch() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(core, "JMdict", terms = listOf(term("猫", "ねこ")))
        val c = controllerWith(core)

        val kana = c.lookupText("ねこ")
        val romaji = c.lookupJapaneseText("neko")

        assertTrue(kana.isNotEmpty())
        assertEquals(kana.map { it.term }, romaji.map { it.term })
        assertEquals(kana.map { it.readingGroups }, romaji.map { it.readingGroups })
    }

    @Test
    fun aKatakanaLoanwordResolvesFromRomajiThroughTheHiraganaFallback() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(
            core, "JMdict",
            terms = listOf(
                term("手", "て"),
                term("テスト", "テスト"),
            ),
        )
        val c = controllerWith(core)

        val out = c.lookupJapaneseText("tesuto")

        assertEquals("テスト", out.first().term)
    }

    @Test
    fun aLongVowelLoanwordResolvesThroughTheSecondKatakanaVariant() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(
            core, "JMdict",
            terms = listOf(
                term("美", "び"),
                term("ビール", "ビール"),
            ),
        )
        val c = controllerWith(core)

        val out = c.lookupJapaneseText("biiru")

        assertEquals("ビール", out.first().term)
    }

    @Test
    fun lookupText_blankOrUnpreparedIsEmptyNotAnEmptyEntryList() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(core, "JMdict", terms = listOf(term("食べる", "たべる")))
        val prepared = controllerWith(core)
        assertTrue(prepared.lookupText("   ").isEmpty())
        assertTrue(prepared.lookupText("").isEmpty())

        val bare = OcrOverlayStateController()
        assertTrue(bare.lookupText("食べる").isEmpty())
    }

    @Test
    fun theTapPathIsTheSameChainFromAWindow() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(core, "JMdict", terms = listOf(term("食べる", "たべる")))
        val c = controllerWith(core)
        c.installPage(
            listOf(LineBox(JpDictRect(100, 100, 196, 124))),
            listOf(
                LineResult(
                    text = "食べる",
                    charBoxes = (0 until 3).map { JpDictRect(100 + it * 32, 100, 124 + it * 32, 124) },
                    alternatives = "食べる".map { mutableListOf(it to 1f) },
                )
            ),
        )

        val tap = c.lookup(0, 0) ?: error("the tap found nothing")
        val manual = c.lookupText("食べる")

        assertEquals(tap.matches.map { it.term }, manual.map { it.term })
        assertEquals(tap.maxLen, 3)
    }

    @Test
    fun theInputScopeMirrorsTheTapsTwentyCharacterWindow() {
        assertEquals("食べる", OcrOverlayStateController.inputScope("食べる"))
        assertEquals("食べる", OcrOverlayStateController.inputScope("  食べる"))
        assertEquals("", OcrOverlayStateController.inputScope("   "))

        val twentyOne = "あ".repeat(21)
        val scope = OcrOverlayStateController.inputScope(twentyOne)
        assertEquals(OcrOverlayStateController.LOOKUP_WINDOW, scope.length)
        assertEquals("あ".repeat(20), scope)
    }
}
