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
 * launching an Activity. Build each one against the real preferences/assets and
 * drive it through the same JSON actions the Rune surface queues; this catches a
 * wrong preference key or a dead control without a display.
 */
@RunWith(AndroidJUnit4::class)
class RunePanesTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private var shown: RuneAppNode? = null

    @Before
    fun setUp() {
        shown = null
        context.getSharedPreferences("gamepad_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        context.getSharedPreferences("gamepad_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun ids(node: RuneAppNode): List<String> =
        listOf(node.id) + node.children.flatMap { ids(it) }

    @Test
    fun gamepadPaneWritesThePrefsTheOverlayReads() {
        val pane = RuneGamepadScreen(context) { shown = it }
        pane.open()
        val card = shown!!
        assertEquals("Gamepad Controls", card.title)
        assertTrue("gamepad:layout" in ids(card))
        assertTrue("gamepad:delay" in ids(card))

        pane.handle(JSONObject("""{"action":"click","id":"gamepad:layout"}"""))
        assertTrue(
            context.getSharedPreferences("gamepad_prefs", Context.MODE_PRIVATE)
                .getBoolean("layout_swap", false),
        )

        pane.handle(
            JSONObject("""{"action":"click","id":"gamepad:delay","value":650}"""),
        )
        assertEquals(
            650,
            context.getSharedPreferences("gamepad_prefs", Context.MODE_PRIVATE)
                .getInt("repeat_delay", -1),
        )

        pane.close()
        assertEquals(null, shown)
    }

    @Test
    fun debugPaneTogglesAFeatureAndStoresATuningValue() {
        val pane = RuneDebugScreen(context) { shown = it }
        pane.open()
        val card = shown!!
        assertEquals("Debug Settings", card.title)
        assertTrue("debug:mode:ocr" in ids(card))
        assertTrue("debug:tuning:${DebugTuning.rows.first().key}" in ids(card))

        val before = DoubleTapZoom.isEnabled(context)
        pane.handle(JSONObject("""{"action":"click","id":"debug:feat:double_tap"}"""))
        assertEquals(!before, DoubleTapZoom.isEnabled(context))
        pane.handle(JSONObject("""{"action":"click","id":"debug:feat:double_tap"}"""))
        assertEquals(before, DoubleTapZoom.isEnabled(context))

        val row = DebugTuning.rows.first()
        val value = (row.default + row.step).coerceAtMost(row.max)
        pane.handle(
            JSONObject(
                """{"action":"click","id":"debug:tuning:${row.key}","value":$value}""",
            ),
        )
        val prefs = context.getSharedPreferences(OcrEngine.PREFS_NAME, Context.MODE_PRIVATE)
        val stored = if (row.isInt) {
            prefs.getInt(row.key, -1).toFloat()
        } else {
            prefs.getFloat(row.key, -1f)
        }
        assertTrue("$stored != $value", kotlin.math.abs(stored - value) < 0.001f)
        pane.handle(JSONObject("""{"action":"click","id":"debug:reset:${row.key}"}"""))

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
