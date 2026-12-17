package com.holopengin.instantjpdict

import com.google.gson.Gson
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The app-mode JSON shape shared with `jpdict_ui::app_ui::AppUiModel`: field
 * names must stay camelCase (serde rename_all camelCase) and optional fields
 * must default rather than disappear or break older hosts.
 */
class RuneAppStateTest {

    private val gson = Gson()

    @Test
    fun appStateSerializesTheSharedCamelCaseShape() {
        val state = RuneAppUiState(
            screen = "home",
            title = "Instant JP Dict",
            subtitle = "Offline OCR",
            status = "Ready",
            toast = "Copied",
            dark = true,
            fab = RuneAppNode(id = "camera", type = "button", title = "Scan"),
            nodes = listOf(
                RuneAppNode.switch("pitch", "Display pitch accent", true),
                RuneAppNode.slider("delay", "Delay", 1.5f, 0f, 10f, 0.5f, "support"),
                RuneAppNode(type = "progress", id = "progress:1", title = "Downloading", progress = 0.4f),
            ),
            modal = RuneAppNode(type = "card", id = "modal:close", title = "Modal", compact = true),
            manual = RuneManualUi("食べる", "Search", enToJp = true, loading = true),
            face = "serif",
        )
        val obj = JsonParser.parseString(gson.toJson(state)).asJsonObject
        assertEquals("home", obj["screen"].asString)
        assertEquals("Instant JP Dict", obj["title"].asString)
        assertEquals("Offline OCR", obj["subtitle"].asString)
        assertEquals("Ready", obj["status"].asString)
        assertEquals("Copied", obj["toast"].asString)
        assertTrue(obj["dark"].asBoolean)
        assertEquals("serif", obj["face"].asString)
        val fab = obj["fab"].asJsonObject
        assertEquals("camera", fab["id"].asString)
        assertEquals("button", fab["type"].asString)
        val switch = obj["nodes"].asJsonArray[0].asJsonObject
        assertEquals("switch", switch["type"].asString)
        assertTrue(switch["checked"].asBoolean)
        val slider = obj["nodes"].asJsonArray[1].asJsonObject
        assertEquals("1.5", slider["value"].asString)
        assertEquals(0.5f, slider["step"].asFloat, 0.0001f)
        val progress = obj["nodes"].asJsonArray[2].asJsonObject
        assertEquals("progress", progress["type"].asString)
        assertEquals(0.4f, progress["progress"].asFloat, 0.0001f)
        val modal = obj["modal"].asJsonObject
        assertTrue(modal["compact"].asBoolean)
        val manual = obj["manual"].asJsonObject
        assertEquals("食べる", manual["query"].asString)
        assertTrue(manual["enToJp"].asBoolean)
        assertTrue(manual["loading"].asBoolean)
    }

    @Test
    fun defaultsArePresentInTheSerializedShapeAndAbsentOptionalsAreOmitted() {
        val state = RuneAppUiState(screen = "manual", title = "Manual lookup")
        val obj = JsonParser.parseString(gson.toJson(state)).asJsonObject
        assertEquals("manual", obj["screen"].asString)
        assertEquals("", obj["subtitle"].asString)
        assertEquals("", obj["status"].asString)
        assertFalse(obj["dark"].asBoolean)
        assertTrue(obj["nodes"].asJsonArray.size() == 0)
        assertFalse(obj.has("toast"))
        assertFalse(obj.has("fab"))
        assertFalse(obj.has("modal"))
        assertFalse(obj.has("manual"))
        assertFalse(obj.has("face"))

        val minimal = """{"screen":"manual","title":"Manual lookup","manual":{"query":"猫","hint":"Search"}}"""
        val decoded = gson.fromJson(minimal, RuneAppUiState::class.java)
        assertEquals("manual", decoded.screen)
        assertEquals("猫", decoded.manual?.query)
        assertEquals("Search", decoded.manual?.hint)
    }

    @Test
    fun nodeBuildersUseTheSharedKindsAndDefaults() {
        val text = RuneAppNode.text("hello", style = "error", id = "t")
        assertEquals("t", text.id)
        assertEquals("text", text.type)
        assertEquals("hello", text.value)
        assertEquals("error", text.style)
        val row = RuneAppNode.row("gamepad", "Gamepad controls")
        assertEquals("chevron", row.trailing)
        val radio = RuneAppNode.radio("mode", "Auto", selected = true, supporting = "hint")
        assertTrue(radio.selected)
        assertEquals("hint", radio.subtitle)
        val progress = RuneAppNode(id = "p", type = "progress", progress = -1f)
        assertFalse(progress.checked)
        assertFalse(progress.disabled)
    }
}
