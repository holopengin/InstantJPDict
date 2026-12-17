package com.holopengin.instantjpdict

import com.holopengin.instantjpdict.data.Bookmark
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pure settings-screen node builders over the shared `SettingsStore`: gamepad,
 * debug and bookmark panes read the shared JSON schema instead of stale
 * SharedPreferences.
 */
class RuneSettingsScreensTest {

    private fun withStore(block: (SettingsStore) -> Unit) {
        val dir = File(System.getProperty("java.io.tmpdir"), "ijd-pane-test-${System.nanoTime()}")
        try {
            block(SettingsStore(dir.absolutePath))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun allNodes(node: RuneAppNode): List<RuneAppNode> =
        listOf(node) + node.children.flatMap(::allNodes)

    private fun find(node: RuneAppNode, id: String): RuneAppNode? =
        allNodes(node).firstOrNull { it.id == id }

    @Test
    fun gamepadPaneReflectsSharedSettings() = withStore { store ->
        store.setLayoutSwap(true)
        store.setGlobalShortcutEnabled(true)
        store.setRepeatDelayMs(700)
        store.setRepeatRateHz(12)

        val card = runeGamepadCard(store)
        assertEquals("Gamepad Controls", card.title)
        val layout = find(card, "gamepad:layout")!!
        assertTrue(layout.checked)
        assertTrue(layout.subtitle.contains("B/A"))
        assertTrue(find(card, "gamepad:shortcut")!!.checked)
        val delay = find(card, "gamepad:delay")!!
        assertEquals("700.0", delay.value)
        assertTrue(delay.subtitle.contains("700ms"))
        val rate = find(card, "gamepad:rate")!!
        assertEquals("12.0", rate.value)
        assertTrue(rate.subtitle.contains("12 repeats/s"))
    }

    @Test
    fun debugPaneReflectsSharedSettingsAndMode() = withStore { store ->
        store.setDoubleTapZoom(true)
        store.setBlankGaps(false)
        store.setFuriganaFilter(true)
        store.setFuriganaFilterCamera(true)
        store.setDetRotated(false)
        store.setBoxPlacementCap(false)
        store.setDetThresh(0.42f)
        store.setOverlayScreenshotAlpha(0.55f)

        val card = runeDebugCard(store, "nodes")
        assertEquals("Debug Settings", card.title)
        assertTrue(find(card, "debug:feat:double_tap")!!.checked)
        assertFalse(find(card, "debug:feat:blank_gaps")!!.checked)
        assertTrue(find(card, "debug:feat:furigana_screen")!!.checked)
        assertTrue(find(card, "debug:feat:furigana_camera")!!.checked)
        assertFalse(find(card, "debug:feat:det_rotated")!!.checked)
        assertFalse(find(card, "debug:feat:cap")!!.checked)

        assertTrue(find(card, "debug:mode:nodes")!!.selected)
        assertFalse(find(card, "debug:mode:ocr")!!.selected)
        assertFalse(find(card, "debug:mode:auto")!!.selected)

        val thresh = find(card, "debug:tuning:${SettingsStore.KEY_DET_THRESH}")!!
        assertEquals("0.42", thresh.value)
        assertTrue(thresh.subtitle.contains("current 0.42"))
        val alpha = find(card, "debug:tuning:${SettingsStore.KEY_OVERLAY_SCREENSHOT_ALPHA}")!!
        assertEquals("0.55", alpha.value)
        assertTrue(find(card, "debug:resetAll") != null)
        assertTrue(find(card, "debug:copy") != null)
    }

    @Test
    fun bookmarkPaneDefaultsToNewestFirstAndShowsLoadingEmptyAndRows() = withStore { store ->
        assertTrue(BOOKMARKS_NEWEST_FIRST_DEFAULT)
        val empty = runeBookmarkCard(emptyList(), BOOKMARKS_NEWEST_FIRST_DEFAULT, loading = false)
        assertEquals("Bookmarks", empty.title)
        assertTrue(find(empty, "bookmarks:sort")!!.title.contains("newest"))
        assertTrue(allNodes(empty).any { it.type == "text" && it.value.contains("No bookmarks") })
        assertFalse(find(empty, "bookmarks:export")!!.disabled)

        val loading = runeBookmarkCard(emptyList(), newestFirst = true, loading = true)
        assertNotNull(find(loading, "bookmarks:loading"))
        assertTrue(find(loading, "bookmarks:sort")!!.disabled)
        assertTrue(find(loading, "bookmarks:export")!!.disabled)

        val row = Bookmark(
            id = 1, kanji = "食べる", reading = "たべる", dictionaryName = "JMdict",
            definitionsText = "to eat", createdAt = 1700000000000L,
        )
        val filled = runeBookmarkCard(
            listOf(row), newestFirst = BOOKMARKS_NEWEST_FIRST_DEFAULT, loading = false,
        )
        assertEquals("食べる", find(filled, "bookmarks:book:0")!!.title)
        assertNotNull(find(filled, "bookmarks:remove:0"))
        assertTrue(allNodes(filled).any { it.value == "1 bookmarked word" })
        assertTrue(allNodes(filled).any { it.value == "to eat" })
        assertNull(find(filled, "bookmarks:loading"))
    }
}
