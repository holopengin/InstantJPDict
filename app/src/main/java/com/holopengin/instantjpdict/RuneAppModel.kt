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
 * The home, catalog, manager and the second-level panes (bookmarks, gamepad
 * settings, licences, debug) are all Rune. Only the camera activity stays
 * Android-native.
 */
internal class RuneAppModel(
    private val activity: MainActivity,
    private val host: RuneAppHost,
) {
    private var status = ""
    private var denialShown = false
    private var modal: RuneAppNode? = null
    private var modalKind: String? = null
    private var screen = "home"

    private val catalog = RuneCatalogScreen(
        context = activity,
        scope = activity.lifecycleScope,
        onModal = { node -> setModal("catalog", node) },
        onStatus = { text -> setStatus(text) },
    )
    private val manager = RuneManagerScreen(
        context = activity,
        scope = activity.lifecycleScope,
        onModal = { node -> setModal("manager", node) },
        onInstallZip = { activity.importLauncher.launch(arrayOf("application/zip")) },
    )
    private val gamepad = RuneGamepadScreen(activity) { node -> setModal("gamepad", node) }
    private val license = RuneLicenseScreen(activity) { node -> setModal("licenses", node) }
    private val debug = RuneDebugScreen(activity) { node -> setModal("debug", node) }
    private val bookmarks = RuneBookmarkScreen(activity, activity.lifecycleScope) { node ->
        setModal("bookmarks", node)
    }

    private fun setModal(kind: String, node: RuneAppNode?) {
        if (node != null) {
            modalKind = kind
            modal = node
        } else if (modalKind == kind) {
            modalKind = null
            modal = null
            screen = "home"
        }
        push()
    }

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
        val kind = modalKind
        when (kind) {
            "catalog" -> catalog.close()
            "manager" -> manager.close()
            "gamepad" -> gamepad.close()
            "licenses" -> license.close()
            "debug" -> debug.close()
            "bookmarks" -> bookmarks.close()
        }
        // A screen's close() normally clears the modal through onModal(null); this
        // fallback covers a screen that has not built one yet.
        if (modal != null) {
            modal = null
            modalKind = null
            screen = "home"
            push()
        }
    }

    private fun push() {
        val prefs = SettingsStore.get(activity)
        val serif = prefs.overlayFont() == OverlayFont.FACE_SERIF
        val pitch = prefs.pitchAccent()
        val diffButton = prefs.showOverlayDiffButton()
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
                RuneAppNode.switch("diffButton", "Overlay diff button", diffButton),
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
                face = prefs.overlayFont(),
            )
        )
    }

    fun handle(action: JSONObject) {
        val id = action.optString("id")
        if (modal != null) {
            if (id == "modal:close") {
                closeModal()
                return
            }
            val handled = when (modalKind) {
                "catalog" -> catalog.handle(id)
                "manager" -> manager.handle(id)
                "gamepad" -> gamepad.handle(action)
                "licenses" -> license.handle(action)
                "debug" -> debug.handle(action)
                "bookmarks" -> bookmarks.handle(action)
                else -> false
            }
            if (handled) return
        }
        when (id) {
            "runeError" -> Log.e("RuneAppModel", action.optString("error"))
            "catalog" -> {
                screen = "catalog"
                catalog.open()
            }
            "manager" -> {
                screen = "manager"
                manager.open()
            }
            "bookmarks" -> bookmarks.open()
            "manual" -> activity.openManualLookup()
            "accessibility" -> activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            "denial" -> {
                denialShown = !denialShown
                Log.d("MainActivity", "accessibility_note_shown=$denialShown")
                push()
            }
            "serif" -> {
                val settings = SettingsStore.get(activity)
                val next = settings.overlayFont() != OverlayFont.FACE_SERIF
                OverlayFont.setFace(
                    activity,
                    if (next) OverlayFont.FACE_SERIF else OverlayFont.FACE_SANS,
                )
                Log.d("MainActivity", "overlay_font_face=${OverlayFont.face(activity)}")
                push()
            }
            "pitch" -> {
                val settings = SettingsStore.get(activity)
                val next = !settings.pitchAccent()
                PitchAccent.setEnabled(activity, next)
                Log.d("MainActivity", "pitch_accent_enabled=$next")
                push()
            }
            "diffButton" -> {
                val settings = SettingsStore.get(activity)
                val next = !settings.showOverlayDiffButton()
                OverlayDiff.setShowButton(activity, next)
                Log.d("MainActivity", "overlay_diff_button=$next")
                push()
            }
            "gamepad" -> gamepad.open()
            "licenses" -> license.open()
            "debug" -> debug.open()
            "feedback" -> activity.sendFeedback()
            "camera" -> activity.openCamera()
            "back" -> if (modal != null) closeModal() else activity.finish()
            else -> Log.d("RuneAppModel", "unhandled action: $action")
        }
    }
}
