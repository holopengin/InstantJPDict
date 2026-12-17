package com.holopengin.instantjpdict

import com.holopengin.instantjpdict.util.BookmarkCandidate
import com.holopengin.instantjpdict.util.Deinflector
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Kotlin facade against the real shared Rust core (host `libnav_graph_core.so`
 * through JNA): dictionaries, import, lookup, gloss search, bookmarks and gloss
 * indexing all delegate to `jpdict_core`.
 */
class CoreDatabaseTest {

    private val deinflector = Deinflector(
        """
        {
          "past": [{"kanaIn": "た", "kanaOut": "る", "rulesIn": [], "rulesOut": ["v1"]}]
        }
        """.trimIndent().reader()
    )

    @Test
    fun importZipFileCreatesMetaAndEntriesWithCatalogProvenance() = runBlocking {
        val core = CoreTestSupport.inMemory()
        val count = CoreTestSupport.importDictionary(
            core, "JMdict [2026-09-15]",
            terms = listOf(
                CoreTestSupport.TermRow("食べる", "たべる", """["to eat"]"""),
                CoreTestSupport.TermRow("飲む", "のむ", """["to drink"]"""),
            ),
            catalogId = "jmdict-english",
        )
        assertEquals(2, count)
        assertEquals(2L, core.entryCount())
        val metas = core.dictionaries()
        assertEquals(1, metas.size)
        val meta = metas.single()
        assertEquals("JMdict [2026-09-15]", meta.name)
        assertEquals("jmdict-english", meta.catalogId)
        assertTrue(meta.enabled)
        assertFalse(meta.builtIn)
        assertTrue(meta.glossIndexed)
        assertEquals(mapOf(meta.id to meta.name), core.dictionaryNames())
        assertNotNull(core.findDictionaryByName(meta.name))
        assertNull(core.findDictionaryByName("missing"))
    }

    @Test
    fun managerOperationsRenameReorderDisableAndDelete() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(
            core, "JMdict",
            terms = listOf(CoreTestSupport.TermRow("食べる", "たべる", """["to eat"]""")),
        )
        CoreTestSupport.importDictionary(
            core, "KANJIDIC",
            terms = listOf(CoreTestSupport.TermRow("食", "しょく", """["food"]""")),
        )
        val jmdict = core.findDictionaryByName("JMdict")!!
        val kanji = core.findDictionaryByName("KANJIDIC")!!
        assertEquals(0, jmdict.priority)
        assertEquals(1, kanji.priority)
        assertEquals(1, core.maxPriority())

        core.updateDictionaryPriority(kanji.id, 0)
        assertEquals(0, core.dictionaries().first { it.id == kanji.id }.priority)
        core.updateDictionaryName(kanji.id, "Kanji renamed")
        assertEquals("Kanji renamed", core.dictionaries().first { it.id == kanji.id }.name)

        core.setDictionaryEnabled(jmdict.id, false)
        assertFalse(core.dictionaries().first { it.id == jmdict.id }.enabled)
        assertTrue(core.findByTexts(listOf("食べる")).isEmpty())
        assertTrue(core.findByTexts(listOf("食")).size == 1)

        core.setDictionaryEnabled(jmdict.id, true)
        assertEquals(1, core.findByTexts(listOf("食べる")).size)

        core.deleteDictionary(jmdict.id)
        assertEquals(1, core.dictionaries().size)
        core.deleteDictionaryByName("Kanji renamed")
        assertTrue(core.dictionaries().isEmpty())
        assertEquals(0L, core.entryCount())
    }

    @Test
    fun builtInImportIsMarkedAndLookupIncludesKanjiAndDeinflection() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(
            core, "JMdict",
            terms = listOf(
                CoreTestSupport.TermRow("食べる", "たべる", """["to eat"]""", rules = "v1"),
            ),
        )
        CoreTestSupport.importDictionary(
            core, "Kanjium Pitch Accents",
            terms = listOf(
                CoreTestSupport.TermRow(
                    "食べる", "たべる",
                    """{"reading":"たべる","pitches":[{"position":0}]}""",
                ),
            ),
            builtIn = true,
            catalogId = "kanjium-pitch-accents",
        )
        assertTrue(core.hasBuiltIn())
        val builtIn = core.findDictionaryByName("Kanjium Pitch Accents")!!
        assertTrue(builtIn.builtIn)
        assertTrue(core.dictionaries().first { it.name == "JMdict" }.glossIndexed)
        assertTrue(core.dictionaries().first { it.name == "Kanjium Pitch Accents" }.glossIndexed)

        val out = core.lookupText(deinflector, "食べる")!!
        assertTrue(out.entries.any { it.readingGroups.any { g -> g.pitchPositions == listOf(0) } })
        val inflected = core.lookupText(deinflector, "食べた")!!
        val hit = inflected.entries.first { it.term == "食べる" }
        assertEquals("past", hit.deinflection?.steps?.single())
    }

    @Test
    fun lookupTermWithKanjiUsesTheSuppliedWindowAndKanjiPass() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(
            core, "JMdict",
            terms = listOf(CoreTestSupport.TermRow("食べる", "たべる", """["eat"]""")),
        )
        CoreTestSupport.importDictionary(
            core, "KANJIDIC",
            kanji = listOf(
                CoreTestSupport.KanjiRow("食", onyomi = "ショク", kunyomi = "たべる", definitions = """["food"]""")
            ),
        )
        val active = listOf("食", "\u3000", "べ", "る")
        val out = core.lookupTermWithKanji(active, 0, "食べる", deinflector)!!
        assertEquals(4, out.maxLen)
        assertTrue(out.entries.any { it.dictionaryName == "JMdict" })
        assertTrue(out.entries.any { it.dictionaryName == "KANJIDIC" })
        // The plain tap lookup is also available over the same facade.
        val plain = core.lookupTerm(active, 0, "食べる", deinflector)!!
        assertEquals(4, plain.maxLen)
        assertTrue(plain.entries.any { it.dictionaryName == "JMdict" })
    }

    @Test
    fun glossSearchAndIndexLifecycle() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(
            core, "JMdict",
            terms = listOf(
                CoreTestSupport.TermRow("食べる", "たべる", """["to eat"]"""),
                CoreTestSupport.TermRow("植物", "しょくぶつ", """["plant","vegetation"]"""),
            ),
        )
        assertEquals("食べる", core.searchDefinitions("eat").single().term)
        assertEquals("食べる", core.lookupDefinitionText("to eat").single().term)
        val capped = core.searchDefinitions("plant", limit = 1)
        assertEquals(1, capped.size)
        assertEquals("植物", capped.single().term)

        val meta = core.dictionaries().single()
        core.handle.setDictionaryGlossIndexed(meta.id.toLong(), false)
        assertTrue(core.glossIndexPending())
        // Backfill from the definition rows through the shared DB helper.
        assertEquals(1, core.ensureGlossIndexed())
        assertFalse(core.glossIndexPending())
        core.rebuildGlossIndex()
        assertEquals("食べる", core.searchDefinitions("eat").single().term)
    }

    @Test
    fun bookmarksToggleListSortRemoveAndStampSavedState() = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(
            core, "JMdict",
            terms = listOf(CoreTestSupport.TermRow("食べる", "たべる", """["to eat"]""")),
        )
        val firstLookup = core.lookupText(deinflector, "食べる")!!
        val candidate = firstLookup.entries.first().bookmark!!
        assertFalse(firstLookup.entries.first().bookmarkSaved)
        assertFalse(core.isBookmarked(candidate.key))

        assertTrue(core.toggleBookmark(candidate))
        assertTrue(core.isBookmarked(candidate.key))
        val savedLookup = core.lookupText(deinflector, "食べる")!!
        assertTrue(savedLookup.entries.first().bookmarkSaved)

        val second = BookmarkCandidate("飲む", "のむ", "JMdict", "to drink")
        val third = BookmarkCandidate("猫", "ねこ", "JMdict", "cat")
        assertTrue(core.toggleBookmark(second))
        assertTrue(core.toggleBookmark(third))
        assertEquals(
            listOf("食べる", "飲む", "猫"),
            core.bookmarks(newestFirst = false).map { it.kanji },
        )
        assertEquals(
            listOf("猫", "飲む", "食べる"),
            core.bookmarks(newestFirst = true).map { it.kanji },
        )
        val csv = core.bookmarksCsv(newestFirst = false)
        assertTrue(csv.startsWith("kanji,reading,dictionary,definitions,added_at\n"))
        assertTrue(csv.contains("食べる,たべる,JMdict,to eat,"))
        assertTrue(csv.contains("猫,ねこ,JMdict,cat,"))

        assertTrue(core.removeBookmark(firstLookup.entries.first().bookmark!!.key))
        assertFalse(core.isBookmarked(candidate.key))
        assertTrue(core.toggleBookmark(candidate))
    }
}
