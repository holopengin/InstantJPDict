package com.holopengin.instantjpdict

import com.google.gson.JsonParser
import com.holopengin.instantjpdict.util.Deinflector
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nav_graph_core.BoundingBox
import uniffi.nav_graph_core.GapCell
import uniffi.nav_graph_core.OverlayEffect
import uniffi.nav_graph_core.OverlayGamepadAction
import uniffi.nav_graph_core.OverlayLineRecord
import uniffi.nav_graph_core.OverlaySessionHandle
import uniffi.nav_graph_core.RefitRecord
import uniffi.nav_graph_core.appSettingsDefault
import uniffi.nav_graph_core.doubleTapZoomConfig
import uniffi.nav_graph_core.doubleTapZoomToggle
import uniffi.nav_graph_core.gamepadAlternativesDelta
import uniffi.nav_graph_core.gamepadNavigateDirection
import uniffi.nav_graph_core.gamepadRepeatIntervalMs
import uniffi.nav_graph_core.gamepadResolveAction
import uniffi.nav_graph_core.gamepadSettingsRepeatIntervalMs
import uniffi.nav_graph_core.overlayCopyTargetEffects

/**
 * End-to-end host JVM tests for the shared `OverlaySessionHandle` surface:
 * two-phase lookup, lookup cache, copy targets, bookmark toggle, alternatives
 * and refit, plus the shared double-tap and gamepad pure helpers.
 */
class OverlaySessionHostTest {

    private fun line(
        text: String,
        boxes: List<BoundingBox> = text.mapIndexed { i, _ ->
            BoundingBox(10 + i * 30, 100, 30, 30)
        },
    ): OverlayLineRecord = OverlayLineRecord(
        text = text,
        charBoxes = boxes,
        alternatives = text.map { ch -> listOf(GapCell(ch.code, 1f)) },
        rawAlternatives = emptyList(),
        sampleTxt = null,
        isVertical = false,
        chunkBoxes = emptyList(),
        charCols = emptyList(),
        overrides = emptyList(),
        cropW = 0,
        cropH = 0,
        cropX = 0,
        cropY = 0,
        seqLenTotal = 0,
        quad = null,
        fromScreenText = false,
        glyphScale = 1f,
        charScales = null,
    )

    private fun snapshot(session: OverlaySessionHandle) =
        JsonParser.parseString(session.viewSnapshotJson()).asJsonObject

    private fun testDictionary(): CoreTestSupportFixture = runBlocking {
        val core = CoreTestSupport.inMemory()
        CoreTestSupport.importDictionary(
            core,
            "TestDict",
            terms = listOf(CoreTestSupport.TermRow("食べる", "たべる", """["to eat"]""")),
        )
        CoreTestSupportFixture(core)
    }

    private data class CoreTestSupportFixture(val core: com.holopengin.instantjpdict.data.CoreDatabase)

    @Test
    fun two_phase_lookup_applies_rich_entries_and_cache() = runBlocking {
        val db = testDictionary()
        val deinflector = Deinflector("{}".reader())
        val session = OverlaySessionHandle(400, 800, 400f, 800f)
        session.setLines(listOf(line("食べる")), listOf(BoundingBox(10, 100, 90, 30)))

        val effects = session.tapGlyph(0, 0)
        val request = effects.single() as OverlayEffect.RequestLookup
        assertEquals("食べる", request.window)
        assertEquals(0L, request.globalIdx)

        val outcome = db.core.handle.lookupForSession(
            session.activeChars(),
            request.globalIdx,
            request.window,
            deinflector.inner,
        )
        assertNotNull(outcome)
        session.applyLookup(0, 0, request.token, outcome!!)

        val snap = snapshot(session)
        assertEquals("lookup", snap.get("panel").asString)
        assertEquals("食べる", snap.getAsJsonObject("lookup").get("word").asString)
        assertEquals(3, snap.getAsJsonObject("selection").get("length").asInt)
        assertEquals(
            "食べる",
            snap.getAsJsonObject("lookup").getAsJsonArray("entries")[0]
                .asJsonObject.get("term").asString,
        )
        assertEquals(1L, session.lookupCacheLen())

        // Cache hit: prepare_lookup applies immediately, no worker needed.
        val cached = session.prepareLookup(0, 0)
        assertNotNull(cached)
        assertNotNull(cached?.cached)
    }

    @Test
    fun copy_targets_neighbour_menu_and_bookmark_toggle() = runBlocking {
        val db = testDictionary()
        val deinflector = Deinflector("{}".reader())
        val session = OverlaySessionHandle(400, 800, 400f, 800f)
        session.setLines(listOf(line("食べる")), listOf(BoundingBox(10, 100, 90, 30)))
        val request = session.tapGlyph(0, 0).single() as OverlayEffect.RequestLookup
        val outcome = db.core.handle.lookupForSession(
            session.activeChars(),
            request.globalIdx,
            request.window,
            deinflector.inner,
        )!!
        session.applyLookup(0, 0, request.token, outcome)

        val targets = session.copyTargets(0, 0)
        assertEquals(1, targets.size)
        assertEquals("Copy highlight", targets[0].label)
        assertEquals("食べる", targets[0].value)
        val copyEffects = overlayCopyTargetEffects(targets[0])
        assertTrue(copyEffects.any { it is OverlayEffect.Clipboard })
        assertTrue(copyEffects.any { it is OverlayEffect.Toast })
        assertTrue(copyEffects.filterIsInstance<OverlayEffect.Toast>().single().text.endsWith(" copied"))

        val menu = session.neighbourCopyMenu(0, 0)
        assertEquals(
            listOf("Copy highlight", "Copy character", "Copy word"),
            menu.map { it.label },
        )
        // A chip away from the lookup anchor offers its character only.
        val other = session.neighbourCopyMenu(0, 1)
        assertEquals(listOf("Copy character"), other.map { it.label })
        assertEquals("べ", other.single().value)

        val bookmarkEffects = session.toggleBookmarkEffects("食べる｜たべる｜TestDict")
        val persist = bookmarkEffects.filterIsInstance<OverlayEffect.PersistBookmark>().single()
        assertTrue(persist.saved)
        assertTrue(db.core.handle.toggleBookmark(persist.candidate))
        assertEquals(0L, session.lookupCacheLen())
        val snap = snapshot(session)
        assertTrue(
            snap.getAsJsonObject("lookup").getAsJsonArray("entries")[0]
                .asJsonObject.get("bookmark_saved").asBoolean,
        )
    }

    @Test
    fun blank_routes_to_alternatives_and_refit_moves_boxes() {
        val session = OverlaySessionHandle(200, 200, 200f, 200f)
        session.setLines(listOf(line("食\u25CCる")), emptyList())
        val effects = session.tapGlyph(0, 1)
        assertTrue(effects.single() is OverlayEffect.RequestPreview)
        val alt = session.alternativesUiState(0, 1)!!
        assertEquals('\u25CC', Char(alt.candidates.first().ch))
        assertTrue(alt.candidates.first().isSelected)
        assertTrue("a blank must offer ranked fallbacks too", alt.candidates.size > 1)

        session.updateCharacter(0, 1, 'び'.code)
        assertEquals("食びる", snapshot(session).getAsJsonArray("lines")[0].asJsonObject.get("text").asString)
        session.refit(RefitRecord(scaleX = 2f, scaleY = 2f, offsetX = 0f, offsetY = 0f))
        val snap = snapshot(session)
        assertEquals(null, if (snap.get("panel").isJsonNull) null else snap.get("panel").asString)
        val box = snap.getAsJsonArray("lines")[0].asJsonObject
            .getAsJsonArray("charBoxes")[0].asJsonObject
        assertEquals(20, box.get("x").asInt)
        assertEquals(200, box.get("y").asInt)

        // Host adapter refit re-opens the lookup at the same anchor from the
        // retained cache (the shared refit itself resets panel/selection).
        val controller = OcrOverlayStateController()
        controller.installPage(
            listOf(LineBox(JpDictRect(10, 100, 100, 130))),
            listOf(
                LineResult(
                    text = "食べる",
                    charBoxes = listOf(
                        JpDictRect(10, 100, 40, 130),
                        JpDictRect(40, 100, 70, 130),
                        JpDictRect(70, 100, 100, 130),
                    ),
                    alternatives = "食べる".map { mutableListOf(it to 1f) },
                )
            ),
        )
        controller.session.tapGlyph(0, 0)
        assertEquals("lookup", controller.panelName())
        controller.refitBoxes(
            ImageShareFit.Refit(2f, 2f, 0f, 0f),
            imageWidth = 400,
            imageHeight = 800,
            windowWidth = 400f,
            windowHeight = 800f,
        )
        assertEquals("lookup", controller.panelName())
        val reopened = JsonParser.parseString(controller.snapshotJson()).asJsonObject
        val movedBox = reopened.getAsJsonArray("lines")[0].asJsonObject
            .getAsJsonArray("charBoxes")[0].asJsonObject
        assertEquals(20, movedBox.get("x").asInt)
        assertEquals(200, movedBox.get("y").asInt)
    }

    @Test
    fun shared_double_tap_and_gamepad_helpers_are_live() {
        val config = doubleTapZoomConfig()
        assertEquals(0.5f, config.minScale)
        assertEquals(5f, config.maxScale)
        assertEquals(2.5f, config.zoomedScale)
        val zoomed = doubleTapZoomToggle(1f, 0f, 0f, 100f, 200f)
        assertEquals(2.5f, zoomed.scale)
        assertEquals(100f, 100f * zoomed.scale + zoomed.transX, 0.001f)
        assertEquals(200f, 200f * zoomed.scale + zoomed.transY, 0.001f)
        assertEquals(1f, doubleTapZoomToggle(zoomed.scale, zoomed.transX, zoomed.transY, 100f, 200f).scale)

        assertEquals(
            OverlayGamepadAction.CONFIRM,
            gamepadResolveAction("KEYCODE_BUTTON_A", false),
        )
        assertEquals(
            OverlayGamepadAction.BACK,
            gamepadResolveAction("KEYCODE_BUTTON_A", true),
        )
        assertEquals(50L, gamepadRepeatIntervalMs(20))
        assertEquals(50L, gamepadSettingsRepeatIntervalMs(appSettingsDefault().gamepad))
        assertEquals(1, gamepadAlternativesDelta(OverlayGamepadAction.NAVIGATE_DOWN, true))
        assertEquals(3, gamepadNavigateDirection(OverlayGamepadAction.NAVIGATE_LEFT))
    }
}
