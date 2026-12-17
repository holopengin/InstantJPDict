package com.holopengin.instantjpdict

import com.holopengin.instantjpdict.util.BookmarkCandidate
import com.holopengin.instantjpdict.util.DeinflectionChain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure card builder for manual-lookup results. */
class RuneManualModelTest {

    private fun allNodes(node: RuneAppNode): List<RuneAppNode> =
        listOf(node) + node.children.flatMap(::allNodes)

    private fun sampleEntry(saved: Boolean) = FormattedEntry(
        term = "食べる",
        readingGroups = listOf(
            FormattedReadingGroup(
                reading = "たべる",
                headwords = listOf(FormattedHeadword("食べる", "ショク", "たべる")),
                senseGroups = listOf(
                    FormattedSenseGroup(
                        tags = listOf("v1", "transitive"),
                        header = listOf(DefinitionNode.Text("header note")),
                        senses = listOf(
                            FormattedSense(
                                index = 1,
                                nodes = listOf(
                                    DefinitionNode.Text("to eat"),
                                    DefinitionNode.Tag("verb"),
                                    DefinitionNode.Ruby("食", "た", isMini = true),
                                    DefinitionNode.Example("食べる", "eat", content = null),
                                ),
                            )
                        ),
                        isForms = false,
                        trailing = listOf(DefinitionNode.Citation("JMdict")),
                    )
                ),
                isKanjiEntry = true,
                pitchPositions = listOf(0),
                renderSenses = true,
            )
        ),
        deinflection = DeinflectionChain("食べた", listOf("past")),
        dictionaryName = "JMdict",
        bookmark = BookmarkCandidate("食べる", "たべる", "JMdict", "to eat"),
        bookmarkSaved = saved,
    )

    @Test
    fun cardRendersSensesExamplesTopicsAndSavedBookmarkState() {
        val unsaved = manualEntryCard(0, sampleEntry(saved = false), saved = false)
        assertEquals("manual:entry:0", unsaved.id)
        assertEquals("card", unsaved.type)
        val nodes = allNodes(unsaved)
        assertTrue(nodes.any { it.value == "食べる" && it.style == "title" })
        assertTrue(nodes.any { it.value == "たべる" })
        assertTrue(nodes.any { it.value.contains("音 ショク") && it.value.contains("訓 たべる") })
        assertTrue(nodes.any { it.value.contains("past") })
        assertTrue(nodes.any { it.value == "header note" })
        assertTrue(nodes.any { it.value == "v1 · transitive" })
        assertTrue(nodes.any { it.value == "1. to eat［verb］食（た）食べる / eat" })
        assertTrue(nodes.any { it.value == "例: 食べる / eat" })
        assertTrue(nodes.any { it.value == "JMdict" })
        assertEquals("☆ Bookmark", unsaved.children.first { it.id == "manual:bookmark:0" }.title)
        assertTrue(unsaved.children.any { it.id == "manual:copy:0" })

        val saved = manualEntryCard(0, sampleEntry(saved = true), saved = true)
        assertEquals("★ Saved", saved.children.first { it.id == "manual:bookmark:0" }.title)
    }

    @Test
    fun entryWithoutBookmarkHasNoBookmarkAction() {
        val entry = sampleEntry(saved = false).copy(bookmark = null)
        val card = manualEntryCard(1, entry, saved = false)
        val nodes = allNodes(card)
        assertFalse(nodes.any { it.id == "manual:bookmark:1" })
        assertTrue(nodes.any { it.id == "manual:copy:1" })
    }
}
