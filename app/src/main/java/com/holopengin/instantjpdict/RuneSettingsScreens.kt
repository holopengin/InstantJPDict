package com.holopengin.instantjpdict

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import com.holopengin.instantjpdict.data.Bookmark
import com.holopengin.instantjpdict.data.CoreDatabase
import com.holopengin.instantjpdict.util.BookmarkCsv
import com.holopengin.instantjpdict.util.InferLog
import com.holopengin.instantjpdict.util.LicenseEntry
import com.holopengin.instantjpdict.util.LicenseIndex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.util.Locale
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.roundToInt

private fun fmtValue(value: Float, isInt: Boolean, step: Float): String =
    if (isInt) {
        value.roundToInt().toString()
    } else {
        val decimals = if (step > 0f) maxOf(2, -floor(log10(step.toDouble())).toInt()) else 2
        String.format(Locale.ROOT, "%.${decimals}f", value)
    }

/** Default bookmark order: newest-added first, matching the shared sort option. */
internal val BOOKMARKS_NEWEST_FIRST_DEFAULT = true

/** Pure node builder for the gamepad pane (shared SettingsStore values). */
internal fun runeGamepadCard(settings: SettingsStore): RuneAppNode {
    val swap = settings.layoutSwap()
    val shortcut = settings.globalShortcutEnabled()
    val delay = settings.repeatDelayMs().coerceIn(100, 1000)
    val rate = settings.repeatRateHz().coerceIn(1, 60)
    return RuneAppNode(
        id = "gamepad:close", type = "card", title = "Gamepad Controls",
        children = listOf(
            RuneAppNode.switch("gamepad:layout", "Button layout", swap)
                .copy(subtitle = layoutLabel(swap)),
            RuneAppNode.switch("gamepad:shortcut", "Global shortcut (L1 + R1)", shortcut)
                .copy(subtitle = "Opens the overlay from any app"),
            RuneAppNode.slider(
                "gamepad:delay", "Key repeat delay", delay.toFloat(),
                100f, 1000f, 50f,
                "current ${delay}ms · 100–1000 ms",
            ),
            RuneAppNode.slider(
                "gamepad:rate", "Key repeat rate", rate.toFloat(),
                1f, 60f, 1f,
                "current $rate repeats/s · 1–60",
            ),
        ),
    )
}

private fun layoutLabel(swap: Boolean) =
    "Layout: ${if (swap) "B/A (Nintendo)" else "A/B (Xbox)"}"

private fun debugFeatureSwitch(id: String, title: String, supporting: String, checked: Boolean) =
    RuneAppNode.switch("debug:feat:$id", title, checked).copy(subtitle = supporting)

/** Pure node builder for the debug pane, reading every value from SettingsStore. */
internal fun runeDebugCard(settings: SettingsStore, mode: String): RuneAppNode {
    val children = mutableListOf<RuneAppNode>()
    children += RuneAppNode.text("Overlay behaviour", "label")
    children += debugFeatureSwitch(
        "double_tap", "Double-tap to zoom",
        "Downside: adds a delay to opening/closing the dictionary popup",
        settings.doubleTapZoom(),
    )
    children += debugFeatureSwitch(
        "blank_gaps", "Clickable blanks where a character looks missing",
        "Vertical text only; mostly affects punctuation",
        settings.blankGaps(),
    )
    children += debugFeatureSwitch(
        "det_rotated", "Detect rotated lines (experimental)",
        "Enables handling of tilted text lines. Most useful for the camera",
        settings.detRotated(),
    )
    children += debugFeatureSwitch(
        "furigana_screen", "Filter furigana in screenshots",
        "Overlay captures and shared images",
        settings.furiganaFilter(),
    )
    children += debugFeatureSwitch(
        "furigana_camera", "Filter furigana in camera mode",
        "Photos taken with the viewfinder",
        settings.furiganaFilterCamera(),
    )
    children += debugFeatureSwitch(
        "cap", "CTC-anchored char placement (experimental)",
        "Char boxes from activation runs + ink; off = the shipped chain",
        settings.boxPlacementCap(),
    )

    children += RuneAppNode.text("Capture text source", "label")
    ScreenTextPrefs.MODES.forEach { value ->
        children += RuneAppNode.radio(
            "debug:mode:$value", debugModeTitle(value), value == mode,
            debugModeSupporting(value),
        )
    }
    children += RuneAppNode.text("Takes effect on the next capture.", "caption")

    children += RuneAppNode.text("OCR parameters", "label")
    children += RuneAppNode.text(
        "Tuning parameters for the OCR pipeline. Defaults are the best for most " +
            "Japanese text. For Latin (English), try REC_SQUISH_FACTOR above 0.5.",
        "caption",
    )
    DebugTuning.rows.forEach { row ->
        val current = settings.tuningValue(row.key).coerceIn(row.min, row.max)
        children += RuneAppNode.slider(
            "debug:tuning:${row.key}",
            row.label,
            current,
            row.min,
            row.max,
            row.step,
            "current ${fmtValue(current, row.isInt, row.step)} · " +
                "default ${fmtValue(row.default, row.isInt, row.step)}",
        )
        children += RuneAppNode.button("debug:reset:${row.key}", "Reset ${row.label}", "text")
    }
    children += RuneAppNode.button("debug:copy", "Copy inference log", "outlined")
    children += RuneAppNode.button("debug:resetAll", "Reset all tuning to defaults", "outlined")
    return RuneAppNode(
        id = "debug:close", type = "card", title = "Debug Settings",
        children = children,
    )
}

private fun debugModeTitle(mode: String): String = when (mode) {
    ScreenTextPrefs.NODES -> "App text only (experimental)"
    ScreenTextPrefs.OCR -> "OCR only"
    else -> "Auto (experimental)"
}

private fun debugModeSupporting(mode: String): String = when (mode) {
    ScreenTextPrefs.NODES ->
        "Experimental. Never recognise; anything the app doesn't cover is not shown. " +
            "Screens with no app text still use OCR."
    ScreenTextPrefs.OCR -> "Always recognise; never use the app's text. Recommended."
    else -> "Experimental. Prefer the app's text; recognise the rest."
}

internal fun bookmarkCountLabel(rows: List<Bookmark>): String = when (rows.size) {
    0 -> "No bookmarks yet. Save a word from the dictionary."
    1 -> "1 bookmarked word"
    else -> "${rows.size} bookmarked words"
}

/** Pure node builder for the bookmarks modal (list, sort, export, remove). */
internal fun runeBookmarkCard(
    rows: List<Bookmark>,
    newestFirst: Boolean,
    loading: Boolean,
    error: String? = null,
): RuneAppNode {
    val children = mutableListOf<RuneAppNode>()
    children += RuneAppNode.text(bookmarkCountLabel(rows), "caption")
    children += RuneAppNode.button(
        "bookmarks:sort", if (newestFirst) "Sort: newest" else "Sort: oldest", "outlined",
    ).copy(disabled = loading)
    children += RuneAppNode.button("bookmarks:export", "Export CSV", "tonal")
        .copy(disabled = loading)
    if (error != null) {
        children += RuneAppNode.text(error, "error")
    }
    if (loading) {
        children += RuneAppNode(
            id = "bookmarks:loading", type = "progress", title = "Loading bookmarks…",
            progress = -1f,
        )
    } else if (rows.isEmpty()) {
        children += RuneAppNode.text(
            "No bookmarks yet. Save a word from the dictionary.", "caption",
        )
    } else {
        rows.forEachIndexed { index, bookmark ->
            children += RuneAppNode(
                id = "bookmarks:book:$index", type = "card", title = bookmark.kanji,
                children = listOfNotNull(
                    RuneAppNode.text(bookmark.reading, "caption"),
                    bookmark.definitionsText.takeIf { it.isNotBlank() }
                        ?.let { RuneAppNode.text(it, "caption") },
                    RuneAppNode.text(bookmark.dictionaryName, "caption"),
                    RuneAppNode.button("bookmarks:remove:$index", "Remove", "outlined"),
                ),
            )
        }
    }
    return RuneAppNode(
        id = "bookmarks:close", type = "card", title = "Bookmarks",
        children = children,
    )
}

/**
 * Gamepad/hardware-key settings, rendered as a Rune modal. Values live in the
 * shared [SettingsStore] `gamepad` section the accessibility service reads;
 * every change writes through immediately.
 */
internal class RuneGamepadScreen(
    private val context: Context,
    private val onModal: (RuneAppNode?) -> Unit,
) {
    private val settings get() = SettingsStore.get(context)
    private var active = false

    fun open() {
        active = true
        build()
    }

    fun close() {
        if (!active) return
        active = false
        onModal(null)
    }

    fun handle(action: JSONObject): Boolean {
        val id = action.optString("id")
        when {
            id == "gamepad:close" -> close()
            id == "gamepad:layout" -> {
                settings.setLayoutSwap(!settings.layoutSwap())
                build()
            }
            id == "gamepad:shortcut" -> {
                settings.setGlobalShortcutEnabled(!settings.globalShortcutEnabled())
                build()
            }
            id == "gamepad:delay" -> {
                val value = action.optDouble("value", settings.repeatDelayMs().toDouble())
                settings.setRepeatDelayMs(value.roundToInt().coerceIn(100, 1000))
                build()
            }
            id == "gamepad:rate" -> {
                val value = action.optDouble("value", settings.repeatRateHz().toDouble())
                settings.setRepeatRateHz(value.roundToInt().coerceIn(1, 60))
                build()
            }
            else -> return false
        }
        return true
    }

    private fun build() {
        if (!active) return
        onModal(runeGamepadCard(settings))
    }
}

/**
 * Licences and attribution, as a two-step Rune modal: the component list, then
 * the selected notice. The index and notices are the same bundled assets the
 * native dialog read; nothing is fetched.
 */
internal class RuneLicenseScreen(
    private val context: Context,
    private val onModal: (RuneAppNode?) -> Unit,
) {
    private var active = false
    private var entries: List<LicenseEntry> = emptyList()
    private var selected = -1
    private var errorText: String? = null
    private var selectedText = ""

    fun open() {
        active = true
        selected = -1
        errorText = null
        val index = readAsset(LicenseIndex.INDEX_ASSET)
        if (index == null) {
            errorText = "${LicenseIndex.INDEX_ASSET} is missing from the APK"
        } else {
            try {
                entries = LicenseIndex.parse(index)
                if (entries.isEmpty()) {
                    errorText = "${LicenseIndex.INDEX_ASSET} lists no components"
                }
            } catch (t: Throwable) {
                errorText = "Could not read ${LicenseIndex.INDEX_ASSET}: ${t.message}"
                entries = emptyList()
            }
        }
        build()
    }

    fun close() {
        if (!active) return
        active = false
        entries = emptyList()
        selectedText = ""
        onModal(null)
    }

    fun handle(action: JSONObject): Boolean {
        when (val id = action.optString("id")) {
            "license:close" -> close()
            "license:back" -> {
                selected = -1
                selectedText = ""
                build()
            }
            else -> {
                if (id.startsWith("license:select:")) {
                    val index = id.substringAfterLast(':').toIntOrNull() ?: return true
                    val entry = entries.getOrNull(index) ?: return true
                    selected = index
                    selectedText = LicenseIndex.render(entry) { readAsset(it) }
                    build()
                } else {
                    return false
                }
            }
        }
        return true
    }

    private fun build() {
        if (!active) return
        val children = mutableListOf<RuneAppNode>()
        if (errorText != null) {
            children += RuneAppNode.text(errorText.orEmpty(), "error")
        } else if (selected in entries.indices) {
            children += RuneAppNode.button("license:back", "← Back", "outlined")
            children += RuneAppNode.text(entries[selected].summary(), "caption")
            children += RuneAppNode.text(selectedText, "caption")
        } else {
            children += RuneAppNode.text(
                "${entries.size} bundled components, models and dictionaries.",
                "caption",
            )
            entries.forEachIndexed { index, entry ->
                children += RuneAppNode.button(
                    "license:select:$index", entry.summary(), "outlined",
                )
            }
        }
        onModal(
            RuneAppNode(
                id = "license:close", type = "card", title = "Licenses & Attribution",
                children = children,
            )
        )
    }

    private fun readAsset(path: String): String? = try {
        BufferedInputStream(context.assets.open(path)).use {
            it.readBytes().toString(Charsets.UTF_8)
        }
    } catch (_: Throwable) {
        null
    }
}

/**
 * Debug/tuning, as a Rune modal: feature switches, the capture text-source
 * choice, every DebugTuning slider, and the copy/reset actions. The settings
 * keys and defaults are DebugTuning's own, so reset-all cannot miss a row.
 */
internal class RuneDebugScreen(
    private val context: Context,
    private val onModal: (RuneAppNode?) -> Unit,
) {
    private val settings get() = SettingsStore.get(context)
    private var active = false

    fun open() {
        active = true
        build()
    }

    fun close() {
        if (!active) return
        active = false
        onModal(null)
    }

    fun handle(action: JSONObject): Boolean {
        val id = action.optString("id")
        when {
            id == "debug:close" -> close()
            id == "debug:copy" -> {
                copyInferenceLog()
                return true
            }
            id == "debug:resetAll" -> {
                resetAll()
                build()
                return true
            }
            id.startsWith("debug:feat:") -> {
                toggleFeature(id.removePrefix("debug:feat:"))
                build()
                return true
            }
            id.startsWith("debug:mode:") -> {
                ScreenTextPrefs.setMode(context, id.removePrefix("debug:mode:"))
                build()
                return true
            }
            id.startsWith("debug:tuning:") -> {
                val key = id.removePrefix("debug:tuning:")
                val row = DebugTuning.rows.firstOrNull { it.key == key } ?: return true
                val value = action.optDouble("value", currentTuning(row).toDouble())
                    .toFloat()
                    .coerceIn(row.min, row.max)
                setTuning(row, value)
                build()
                return true
            }
            id.startsWith("debug:reset:") -> {
                val key = id.removePrefix("debug:reset:")
                val row = DebugTuning.rows.firstOrNull { it.key == key } ?: return true
                setTuning(row, row.default)
                build()
                return true
            }
            else -> return false
        }
        return true
    }

    private fun build() {
        if (!active) return
        onModal(runeDebugCard(settings, ScreenTextPrefs.mode(context)))
    }

    private fun toggleFeature(id: String) {
        val key = when (id) {
            "double_tap" -> SettingsStore.KEY_DOUBLE_TAP_ZOOM
            "blank_gaps" -> SettingsStore.KEY_BLANK_GAPS
            "det_rotated" -> SettingsStore.KEY_DET_ROTATED
            "furigana_screen" -> SettingsStore.KEY_FURIGANA_FILTER
            "furigana_camera" -> SettingsStore.KEY_FURIGANA_FILTER_CAMERA
            "cap" -> SettingsStore.KEY_BOX_PLACEMENT_CAP
            else -> return
        }
        val checked = !settings.featureValue(key)
        settings.setFeatureValue(key, checked)
        Log.d(TAG, "$id=$checked")
    }

    private fun currentTuning(row: TuningRow): Float =
        settings.tuningValue(row.key).coerceIn(row.min, row.max)

    private fun setTuning(row: TuningRow, value: Float) {
        val v = value.coerceIn(row.min, row.max)
        settings.setTuningValue(row.key, if (row.isInt) v.roundToInt().toFloat() else v)
        Log.d(TAG, "tuning ${row.key}=$v")
    }

    private fun resetAll() {
        settings.resetDebugTuning()
        Toast.makeText(context, "All tuning reset to defaults", Toast.LENGTH_LONG).show()
    }

    private fun copyInferenceLog() {
        val text = InferLog.dump()
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("infer-log", text))
        Toast.makeText(
            context, "Inference log copied (${text.lines().size} lines)", Toast.LENGTH_SHORT,
        ).show()
    }

    private companion object {
        const val TAG = "RuneDebug"
    }
}

/**
 * The bookmark viewer, as a Rune modal: the list (newest first by default),
 * sort toggle, CSV export through the shared `BookmarkCsv` renderer/name, and
 * per-row Remove through the shared bookmark table.
 */
internal class RuneBookmarkScreen(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onModal: (RuneAppNode?) -> Unit,
) {
    private var active = false
    private var newestFirst = BOOKMARKS_NEWEST_FIRST_DEFAULT
    private var rows: List<Bookmark> = emptyList()
    private var loading = true
    private var error: String? = null

    fun open() {
        active = true
        newestFirst = BOOKMARKS_NEWEST_FIRST_DEFAULT
        error = null
        reload()
    }

    /** Re-read the table without touching the sort choice (used after a remove). */
    private fun reload() {
        loading = true
        error = null
        build()
        scope.launch {
            val loaded = try {
                CoreDatabase.get(context).bookmarks(newestFirst)
            } catch (t: Throwable) {
                Log.w(TAG, "bookmark list failed", t)
                error = "Could not load bookmarks: ${t.message}"
                emptyList()
            }
            if (!active) return@launch
            rows = loaded
            BookmarkStore.replace(loaded)
            loading = false
            build()
        }
    }

    fun close() {
        if (!active) return
        active = false
        rows = emptyList()
        onModal(null)
    }

    fun handle(action: JSONObject): Boolean {
        val id = action.optString("id")
        when {
            id == "bookmarks:close" -> close()
            id == "bookmarks:sort" -> {
                newestFirst = !newestFirst
                reload()
            }
            id == "bookmarks:export" -> exportCsv()
            id.startsWith("bookmarks:remove:") -> {
                val index = id.substringAfterLast(':').toIntOrNull() ?: return true
                val bookmark = rows.getOrNull(index) ?: return true
                remove(bookmark)
            }
            else -> return false
        }
        return true
    }

    private fun build() {
        if (!active) return
        onModal(runeBookmarkCard(rows, newestFirst, loading, error))
    }

    private fun remove(bookmark: Bookmark) {
        scope.launch {
            BookmarkStore.remove(context, bookmark.key)
            Toast.makeText(context, "Removed ${bookmark.kanji}", Toast.LENGTH_SHORT).show()
            reload()
        }
    }

    private fun exportCsv() {
        val exportRows = rows
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val csv = BookmarkCsv.render(exportRows)
                    val dir = File(context.cacheDir, EXPORT_DIR).apply { mkdirs() }
                    File(dir, BookmarkCsv.fileName(System.currentTimeMillis()))
                        .apply { writeText(csv, Charsets.UTF_8) }
                }
                val uri = FileProvider.getUriForFile(
                    context, "${context.packageName}$FILE_PROVIDER_SUFFIX", file,
                )
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/csv"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_TITLE, file.name)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(send, "Export Bookmarks"))
            } catch (t: Throwable) {
                Toast.makeText(context, "Export failed: ${t.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private companion object {
        const val TAG = "RuneBookmarks"
        const val EXPORT_DIR = "bookmarks"
        const val FILE_PROVIDER_SUFFIX = ".protofileprovider"
    }
}
