package com.holopengin.instantjpdict

import android.content.Intent
import android.content.res.Configuration.UI_MODE_NIGHT_MASK
import android.content.res.Configuration.UI_MODE_NIGHT_YES
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.lifecycleScope
import com.holopengin.instantjpdict.util.PitchAccent
import org.json.JSONObject

/**
 * The Kotlin model for the ordinary app UI. It owns the mutable home-screen
 * state and translates Rune click ids into the same actions the Harbour screen
 * performed: dialogs, preferences, intents and the camera handoff. No behaviour
 * lives in Rust.
 *
 * Phase 2: the home screen is Rune; the catalog and manager entry points still
 * open their existing Android dialogs (ported in the next slice).
 */
internal class RuneAppModel(
    private val activity: MainActivity,
    private val host: RuneAppHost,
) {
    private var status = ""
    private var denialShown = false
    private var serif = OverlayFont.face(activity) == OverlayFont.FACE_SERIF
    private var pitch = PitchAccent.isEnabled(activity)
    private var modal: RuneAppNode? = null
    private var screen = "home"

    private val catalog = RuneCatalogScreen(
        context = activity,
        scope = activity.lifecycleScope,
        onModal = { node -> modal = node; push() },
        onStatus = { text -> setStatus(text) },
    )
    private val manager = RuneManagerScreen(
        context = activity,
        scope = activity.lifecycleScope,
        onModal = { node -> modal = node; push() },
        onInstallZip = { activity.importLauncher.launch(arrayOf("application/zip")) },
    )

    fun start() {
        push()
    }

    /** Re-send the current state; the Rune surface can miss its first frame. */
    fun refresh() = push()

    fun setStatus(text: CharSequence) {
        status = text.toString()
        push()
    }

    private fun dark(): Boolean =
        activity.resources.configuration.uiMode and UI_MODE_NIGHT_MASK == UI_MODE_NIGHT_YES

    private fun closeModal() {
        // Set the screen first: close() clears the modal through onModal(null),
        // which pushes the home screen once. (The old double build/onModal left
        // a redundant second push and briefly re-showed the card.)
        screen = "home"
        catalog.close()
        manager.close()
        if (modal != null) {
            modal = null
            push()
        }
    }

    private fun push() {
        val startChildren = mutableListOf(
            RuneAppNode.text(
                "Install a dictionary, then turn on the accessibility service and point the " +
                    "overlay at any app, and tap a word to look it up."
            ),
            RuneAppNode.button("catalog", "Dictionary catalog", "tonal"),
            RuneAppNode.button("manual", "Look up text", "tonal"),
            RuneAppNode.button("accessibility", "Enable accessibility service"),
        )
        if (denialShown) {
            startChildren += RuneAppNode.text(
                "If Android shows an \"App was denied access\" popup, go to system settings, " +
                    "find 'InstantJPDict' in the app list, open the three-dot menu and choose " +
                    "'Allow restricted settings'."
            )
        }
        // The denial note is a disclosure: its body is present only while shown,
        // exactly the visibility toggle the Harbour screen had.
        startChildren += RuneAppNode.button("denial", "\"App was denied access\"?", "text")
        val getStarted = RuneAppNode.section(
            id = "get-started", title = "Get started", children = startChildren,
        )

        val settings = RuneAppNode.section(
            id = "settings",
            title = "Settings",
            children = listOf(
                RuneAppNode.switch("serif", "Serif overlay font", serif),
                RuneAppNode.switch("pitch", "Display pitch accent", pitch),
                RuneAppNode.row("gamepad", "Gamepad controls"),
                RuneAppNode.row("licenses", "Licenses & attribution"),
                RuneAppNode.row("debug", "Debug settings"),
            ),
        )

        host.setState(
            RuneAppUiState(
                screen = screen,
                title = "Instant JP Dict",
                subtitle = "Offline OCR",
                status = status,
                modal = modal,
                dark = dark(),
                fab = RuneAppNode(id = "camera", type = "button", title = "Scan with camera"),
                nodes = listOf(
                    getStarted,
                    RuneAppNode.button("manager", "Manage dictionaries", "outlined"),
                    RuneAppNode.button("bookmarks", "Bookmarks", "outlined"),
                    settings,
                    RuneAppNode.button("feedback", "Have Feedback?", "outlined"),
                ),
            )
        )
    }

    fun handle(action: JSONObject) {
        val id = action.optString("id")
        if (modal != null) {
            if (id == "modal:close" || id == "catalog:close" || id == "manager:close") {
                closeModal()
                return
            }
            if (catalog.handle(id) || manager.handle(id)) return
        }
        when (id) {
            "catalog" -> {
                screen = "catalog"
                catalog.open()
            }
            "manager" -> {
                screen = "manager"
                manager.open()
            }
            "bookmarks" -> BookmarkViewerDialog.show(activity)
            "manual" -> activity.openManualLookup()
            "accessibility" -> activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            "denial" -> {
                denialShown = !denialShown
                Log.d("MainActivity", "accessibility_note_shown=$denialShown")
                push()
            }
            "serif" -> {
                serif = !serif
                OverlayFont.setFace(
                    activity,
                    if (serif) OverlayFont.FACE_SERIF else OverlayFont.FACE_SANS,
                )
                Log.d("MainActivity", "overlay_font_face=${OverlayFont.face(activity)}")
                push()
            }
            "pitch" -> {
                pitch = !pitch
                PitchAccent.setEnabled(activity, pitch)
                Log.d("MainActivity", "pitch_accent_enabled=$pitch")
                push()
            }
            "gamepad" -> GamepadSettingsDialog.show(activity)
            "licenses" -> LicenseDialog.show(activity)
            "debug" -> activity.startActivity(Intent(activity, DebugSettingsActivity::class.java))
            "feedback" -> activity.sendFeedback()
            "camera" -> activity.openCamera()
            "back" -> if (modal != null) closeModal() else activity.finish()
            else -> Log.d("RuneAppModel", "unhandled action: $action")
        }
    }
}
