package com.holopengin.instantjpdict

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.MainScope
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The four settings panes are Rune modals now, so they cannot be exercised by
 * launching an Activity. Build each one against the real shared settings/assets
 * and drive it through the same JSON actions the Rune surface queues; this
 * catches a wrong settings key or a dead control without a display.
 */
@RunWith(AndroidJUnit4::class)
class RunePanesTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private var shown: RuneAppNode? = null

    private var savedGamepad: uniffi.nav_graph_core.GamepadSettingsRecord? = null
    private var savedDoubleTap: Boolean? = null
    private var savedTuning: Map<String, Float> = emptyMap()

    @Before
    fun setUp() {
        shown = null
        val settings = SettingsStore.get(context)
        savedGamepad = settings.gamepad()
        savedDoubleTap = settings.doubleTapZoom()
        savedTuning = DebugTuning.rows.associate { it.key to settings.tuningValue(it.key) }
    }

    @After
    fun tearDown() {
        val settings = SettingsStore.get(context)
        savedGamepad?.let { settings.setGamepad(it) }
        savedDoubleTap?.let { settings.setDoubleTapZoom(it) }
        savedTuning.forEach { (key, value) -> settings.setTuningValue(key, value) }
    }

    private fun ids(node: RuneAppNode): List<String> =
        listOf(node.id) + node.children.flatMap { ids(it) }

    @Test
    fun gamepadPaneWritesTheSettingsTheOverlayReads() {
        val settings = SettingsStore.get(context)
        val pane = RuneGamepadScreen(context) { shown = it }
        pane.open()
        val card = shown!!
        assertEquals("Gamepad Controls", card.title)
        assertTrue("gamepad:layout" in ids(card))
        assertTrue("gamepad:delay" in ids(card))

        val beforeLayout = settings.layoutSwap()
        pane.handle(JSONObject("""{"action":"click","id":"gamepad:layout"}"""))
        assertEquals(!beforeLayout, settings.layoutSwap())

        pane.handle(
            JSONObject("""{"action":"click","id":"gamepad:delay","value":650}"""),
        )
        assertEquals(650, settings.repeatDelayMs())

        pane.close()
        assertEquals(null, shown)
    }

    @Test
    fun debugPaneTogglesAFeatureAndStoresATuningValue() {
        val settings = SettingsStore.get(context)
        val pane = RuneDebugScreen(context) { shown = it }
        pane.open()
        val card = shown!!
        assertEquals("Debug Settings", card.title)
        assertTrue("debug:mode:ocr" in ids(card))
        assertTrue("debug:tuning:${DebugTuning.rows.first().key}" in ids(card))

        val before = settings.doubleTapZoom()
        pane.handle(JSONObject("""{"action":"click","id":"debug:feat:double_tap"}"""))
        assertEquals(!before, settings.doubleTapZoom())
        pane.handle(JSONObject("""{"action":"click","id":"debug:feat:double_tap"}"""))
        assertEquals(before, settings.doubleTapZoom())

        val row = DebugTuning.rows.first()
        val value = (row.default + row.step).coerceAtMost(row.max)
        pane.handle(
            JSONObject(
                """{"action":"click","id":"debug:tuning:${row.key}","value":$value}""",
            ),
        )
        assertTrue(
            "${settings.tuningValue(row.key)} != $value",
            kotlin.math.abs(settings.tuningValue(row.key) - value) < 0.001f,
        )
        pane.handle(JSONObject("""{"action":"click","id":"debug:reset:${row.key}"}"""))
        assertTrue(
            "reset did not return to the shared default",
            kotlin.math.abs(settings.tuningValue(row.key) - row.default) < 0.001f,
        )

        pane.close()
        assertEquals(null, shown)
    }

    @Test
    fun licensePaneListsTheBundledIndexAndOpensAnEntry() {
        val pane = RuneLicenseScreen(context) { shown = it }
        pane.open()
        val list = shown!!
        assertEquals("Licenses & Attribution", list.title)
        assertTrue("index has no entries", ids(list).count { it.startsWith("license:select:") } > 1)

        pane.handle(JSONObject("""{"action":"click","id":"license:select:0"}"""))
        val detail = shown!!
        assertTrue("license:back" in ids(detail))
        assertTrue("detail text missing", detail.children.any { it.type == "text" })

        pane.handle(JSONObject("""{"action":"click","id":"license:back"}"""))
        assertTrue(ids(shown!!).any { it.startsWith("license:select:") })
        pane.close()
        assertEquals(null, shown)
    }

    @Test
    fun bookmarkPaneBuildsAndCloses() {
        val pane = RuneBookmarkScreen(context, MainScope()) { shown = it }
        pane.open()
        val card = shown!!
        assertEquals("Bookmarks", card.title)
        assertTrue("bookmarks:sort" in ids(card))
        assertTrue("bookmarks:export" in ids(card))
        pane.close()
        assertEquals(null, shown)
    }
}
