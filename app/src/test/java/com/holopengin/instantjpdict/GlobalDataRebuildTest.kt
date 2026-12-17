package com.holopengin.instantjpdict

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nav_graph_core.OverlayGamepadAction

/**
 * Page-wide derived data and navigation now live in the shared
 * `OverlaySession`: installing a page once derives the flat char stream and
 * lazy nav graph, an override refreshes it, and a container refit moves the
 * boxes while keeping the OCR text.
 */
class GlobalDataRebuildTest {

    private val top = "あいうえおか"
    private val bottom = "かきくけこさ"

    private fun line(row: Int, text: String): LineResult = LineResult(
        text = text,
        charBoxes = (0..5).map { c ->
            val x = 100 + c * 32
            val y = 100 + row * 80
            JpDictRect(x, y, x + 24, y + 24)
        },
        alternatives = text.map { mutableListOf(it to 1f) },
    )

    private fun installedPage(): OcrOverlayStateController {
        val c = OcrOverlayStateController()
        val boxes = listOf(
            LineBox(JpDictRect(100, 100, 292, 124)),
            LineBox(JpDictRect(100, 180, 292, 204)),
        )
        c.installPage(boxes, listOf(line(0, top), line(1, bottom)))
        return c
    }

    private fun snapshot(c: OcrOverlayStateController) =
        JsonParser.parseString(c.session.viewSnapshotJson()).asJsonObject

    @Test
    fun one_page_install_derives_the_flat_char_stream() {
        val c = installedPage()
        assertEquals("$top$bottom", c.session.activeChars().joinToString(""))
        assertEquals(12, c.session.activeChars().size)
        val snap = snapshot(c)
        assertEquals("$top$bottom", snap.getAsJsonArray("lines")
            .joinToString("") { it.asJsonObject.get("text").asString })
    }

    @Test
    fun a_clear_resets_the_page_stream() {
        val c = installedPage()
        c.resetState()
        assertTrue(c.session.activeChars().isEmpty())
        assertEquals(0, snapshot(c).getAsJsonArray("lines").size())
    }

    @Test
    fun an_override_edit_refreshes_the_globals_it_changed() {
        val c = installedPage()
        c.updateCharacter(0, 4, 'A')
        assertEquals("あいうえAか$bottom", c.session.activeChars().joinToString(""))
        c.updateCharacter(0, 4, 'あ')
        c.ensureCursorPosition()
        assertTrue(c.navigate(OverlayGamepadAction.NAVIGATE_RIGHT))
        assertEquals(0 to 5, c.currentCursor()?.let { it.lineIdx to it.charIdx })
    }

    @Test
    fun navigation_moves_across_lines_via_the_lazy_graph() {
        val c = installedPage()
        c.ensureCursorPosition()
        assertTrue(c.navigate(OverlayGamepadAction.NAVIGATE_DOWN))
        val cursor = c.currentCursor()
        assertNotNull(cursor)
        assertEquals(1, cursor!!.lineIdx)
        assertEquals(0, cursor.charIdx)
    }

    @Test
    fun a_container_refit_moves_the_boxes_and_keeps_the_text() {
        val c = installedPage()
        c.refitBoxes(
            ImageShareFit.Refit(scaleX = 2f, scaleY = 2f, offsetX = 10f, offsetY = 20f),
            imageWidth = 1000,
            imageHeight = 1000,
            windowWidth = 1000f,
            windowHeight = 1000f,
        )
        val snap = snapshot(c)
        val firstBox = snap.getAsJsonArray("lines")[0].asJsonObject
            .getAsJsonArray("charBoxes")[0].asJsonObject
        assertEquals(210, firstBox.get("x").asInt)
        assertEquals(220, firstBox.get("y").asInt)
        assertEquals(48, firstBox.get("w").asInt)
        assertEquals(48, firstBox.get("h").asInt)
        assertEquals("$top$bottom", c.session.activeChars().joinToString(""))
    }

    @Test
    fun a_same_size_refit_is_a_no_op() {
        val c = installedPage()
        val before = snapshot(c)
        c.refitBoxes(
            ImageShareFit.Refit(1f, 1f, 0f, 0f),
            imageWidth = 1000,
            imageHeight = 1000,
            windowWidth = 1000f,
            windowHeight = 1000f,
        )
        val after = snapshot(c)
        assertEquals(
            before.getAsJsonArray("lines").toString(),
            after.getAsJsonArray("lines").toString(),
        )
    }

    @Test
    fun a_page_past_the_nav_cap_still_navigates_same_line() {
        val c = OcrOverlayStateController()
        val chars = OcrOverlayStateController.MAX_NAV_BOXES + 1
        val line = LineResult(
            text = "あ".repeat(chars),
            charBoxes = (0 until chars).map { i -> JpDictRect(100 + i, 100, 101 + i, 124) },
            alternatives = List(chars) { mutableListOf('あ' to 1f) },
        )
        c.installPage(
            listOf(LineBox(JpDictRect(100, 100, 100 + chars, 124))),
            listOf(line),
        )
        c.ensureCursorPosition()
        assertTrue(c.navigate(OverlayGamepadAction.NAVIGATE_RIGHT))
        assertEquals(0 to 1, c.currentCursor()?.let { it.lineIdx to it.charIdx })
    }
}
