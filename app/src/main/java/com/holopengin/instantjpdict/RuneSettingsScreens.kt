package com.holopengin.instantjpdict

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import com.holopengin.instantjpdict.data.AppDatabase
import com.holopengin.instantjpdict.data.Bookmark
import com.holopengin.instantjpdict.util.BlankGaps
import com.holopengin.instantjpdict.util.BookmarkCsv
import com.holopengin.instantjpdict.util.BookmarkSort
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

/**
 * Gamepad/hardware-key settings, rendered as a Rune modal. The preference keys
 * are the same `gamepad_prefs` the accessibility service reads; every change
 * writes through immediately.
 */
internal class RuneGamepadScreen(
    private val context: Context,
    private val onModal: (RuneAppNode?) -> Unit,
) {
    private val prefs = context.getSharedPreferences("gamepad_prefs", Context.MODE_PRIVATE)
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
                prefs.edit().putBoolean(KEY_LAYOUT, !prefs.getBoolean(KEY_LAYOUT, false)).apply()
                build()
            }
            id == "gamepad:shortcut" -> {
                prefs.edit().putBoolean(KEY_SHORTCUT, !prefs.getBoolean(KEY_SHORTCUT, false)).apply()
                build()
            }
            id == "gamepad:delay" -> {
                val value = action.optDouble("value", prefs.getInt(KEY_DELAY, 500).toDouble())
                prefs.edit().putInt(KEY_DELAY, value.roundToInt().coerceIn(100, 1000)).apply()
                build()
            }
            id == "gamepad:rate" -> {
                val value = action.optDouble("value", prefs.getInt(KEY_RATE, 20).toDouble())
                prefs.edit().putInt(KEY_RATE, value.roundToInt().coerceIn(1, 60)).apply()
                build()
            }
            else -> return false
        }
        return true
    }

    private fun build() {
        if (!active) return
        val swap = prefs.getBoolean(KEY_LAYOUT, false)
        val shortcut = prefs.getBoolean(KEY_SHORTCUT, false)
        val delay = prefs.getInt(KEY_DELAY, 500).coerceIn(100, 1000)
        val rate = prefs.getInt(KEY_RATE, 20).coerceIn(1, 60)
        onModal(
            RuneAppNode(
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
        )
    }

    private fun layoutLabel(swap: Boolean) =
        "Layout: ${if (swap) "B/A (Nintendo)" else "A/B (Xbox)"}"

    private companion object {
        const val KEY_LAYOUT = "layout_swap"
        const val KEY_SHORTCUT = "global_shortcut_enabled"
        const val KEY_DELAY = "repeat_delay"
        const val KEY_RATE = "repeat_rate"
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
 * choice, every DebugTuning slider, and the copy/reset actions. The preference
 * keys and defaults are DebugTuning's own, so reset-all cannot miss a row.
 */
internal class RuneDebugScreen(
    private val context: Context,
    private val onModal: (RuneAppNode?) -> Unit,
) {
    private val prefs = context.getSharedPreferences(OcrEngine.PREFS_NAME, Context.MODE_PRIVATE)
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
        val children = mutableListOf<RuneAppNode>()
        children += RuneAppNode.text("Overlay behaviour", "label")
        children += featureSwitch(
            "double_tap", "Double-tap to zoom",
            "Downside: adds a delay to opening/closing the dictionary popup",
            DoubleTapZoom.isEnabled(context),
        )
        children += featureSwitch(
            "blank_gaps", "Clickable blanks where a character looks missing",
            "Vertical text only; mostly affects punctuation",
            BlankGaps.isEnabled(context),
        )
        children += featureSwitch(
            "det_rotated", "Detect rotated lines (experimental)",
            "Enables handling of tilted text lines. Most useful for the camera",
            OcrEngine.isDetRotated(context),
        )
        children += featureSwitch(
            "furigana_screen", "Filter furigana in screenshots",
            "Overlay captures and shared images",
            OcrEngine.isDetFurigana(context, OcrEngine.PREF_DET_FURIGANA_SCREEN),
        )
        children += featureSwitch(
            "furigana_camera", "Filter furigana in camera mode",
            "Photos taken with the viewfinder",
            OcrEngine.isDetFurigana(context, OcrEngine.PREF_DET_FURIGANA_CAMERA),
        )
        children += featureSwitch(
            "cap", "CTC-anchored char placement (experimental)",
            "Char boxes from activation runs + ink; off = the shipped chain",
            prefs.getBoolean(OcrEngine.PREF_BOX_PLACEMENT_CAP, OcrEngine.DEF_BOX_PLACEMENT_CAP),
        )

        children += RuneAppNode.text("Capture text source", "label")
        val mode = ScreenTextPrefs.mode(context)
        ScreenTextPrefs.MODES.forEach { value ->
            children += RuneAppNode.radio(
                "debug:mode:$value", modeTitle(value), value == mode, modeSupporting(value),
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
            val current = currentTuning(row)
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

        onModal(
            RuneAppNode(
                id = "debug:close", type = "card", title = "Debug Settings",
                children = children,
            )
        )
    }

    private fun featureSwitch(id: String, title: String, supporting: String, checked: Boolean) =
        RuneAppNode.switch("debug:feat:$id", title, checked).copy(subtitle = supporting)

    private fun toggleFeature(id: String) {
        val checked: Boolean
        when (id) {
            "double_tap" -> {
                checked = !DoubleTapZoom.isEnabled(context)
                DoubleTapZoom.setEnabled(context, checked)
            }
            "blank_gaps" -> {
                checked = !BlankGaps.isEnabled(context)
                BlankGaps.setEnabled(context, checked)
            }
            "det_rotated" -> {
                checked = !OcrEngine.isDetRotated(context)
                OcrEngine.setDetRotated(context, checked)
            }
            "furigana_screen" -> {
                checked = !OcrEngine.isDetFurigana(context, OcrEngine.PREF_DET_FURIGANA_SCREEN)
                OcrEngine.setDetFurigana(context, checked, OcrEngine.PREF_DET_FURIGANA_SCREEN)
            }
            "furigana_camera" -> {
                checked = !OcrEngine.isDetFurigana(context, OcrEngine.PREF_DET_FURIGANA_CAMERA)
                OcrEngine.setDetFurigana(context, checked, OcrEngine.PREF_DET_FURIGANA_CAMERA)
            }
            "cap" -> {
                checked = !prefs.getBoolean(
                    OcrEngine.PREF_BOX_PLACEMENT_CAP, OcrEngine.DEF_BOX_PLACEMENT_CAP,
                )
                prefs.edit().putBoolean(OcrEngine.PREF_BOX_PLACEMENT_CAP, checked).apply()
            }
            else -> return
        }
        Log.d(TAG, "$id=$checked")
    }

    private fun currentTuning(row: TuningRow): Float {
        val raw = if (row.isInt) {
            prefs.getInt(row.key, row.default.roundToInt()).toFloat()
        } else {
            prefs.getFloat(row.key, row.default)
        }
        return raw.coerceIn(row.min, row.max)
    }

    private fun setTuning(row: TuningRow, value: Float) {
        val v = value.coerceIn(row.min, row.max)
        if (row.isInt) prefs.edit().putInt(row.key, v.roundToInt()).apply()
        else prefs.edit().putFloat(row.key, v).apply()
        Log.d(TAG, "tuning ${row.key}=$v")
    }

    private fun resetAll() {
        val editor = prefs.edit()
        DebugTuning.rows.forEach { row ->
            if (row.isInt) editor.putInt(row.key, row.default.roundToInt())
            else editor.putFloat(row.key, row.default)
        }
        DebugTuning.features.forEach { feature -> editor.putBoolean(feature.key, feature.default) }
        editor.apply()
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

    private fun modeTitle(mode: String): String = when (mode) {
        ScreenTextPrefs.NODES -> "App text only (experimental)"
        ScreenTextPrefs.OCR -> "OCR only"
        else -> "Auto (experimental)"
    }

    private fun modeSupporting(mode: String): String = when (mode) {
        ScreenTextPrefs.NODES ->
            "Experimental. Never recognise; anything the app doesn't cover is not shown. " +
                "Screens with no app text still use OCR."
        ScreenTextPrefs.OCR -> "Always recognise; never use the app's text. Recommended."
        else -> "Experimental. Prefer the app's text; recognise the rest."
    }

    private companion object {
        const val TAG = "RuneDebug"
    }
}

/**
 * The bookmark viewer, as a Rune modal: the list, sort toggle, CSV export and
 * per-row Remove. The database, CSV renderer and FileProvider are the native
 * dialog's.
 */
internal class RuneBookmarkScreen(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onModal: (RuneAppNode?) -> Unit,
) {
    private var active = false
    private var newestFirst = false
    private var rows: List<Bookmark> = emptyList()
    private var loading = true

    fun open() {
        active = true
        newestFirst = false
        reload()
    }

    /** Re-read the table without touching the sort choice (used after a remove). */
    private fun reload() {
        loading = true
        build()
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                AppDatabase.getDatabase(context).bookmarkDao().getAll()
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
                build()
            }
            id == "bookmarks:export" -> exportCsv()
            id.startsWith("bookmarks:remove:") -> {
                val index = id.substringAfterLast(':').toIntOrNull() ?: return true
                val bookmark = BookmarkSort.apply(rows, newestFirst).getOrNull(index) ?: return true
                remove(bookmark)
            }
            else -> return false
        }
        return true
    }

    private fun build() {
        if (!active) return
        val sorted = BookmarkSort.apply(rows, newestFirst)
        val children = mutableListOf<RuneAppNode>()
        children += RuneAppNode.text(countLabel(), "caption")
        children += RuneAppNode.button(
            "bookmarks:sort", if (newestFirst) "Sort: newest" else "Sort: oldest", "outlined",
        )
        children += RuneAppNode.button("bookmarks:export", "Export CSV", "tonal")
        if (loading) {
            children += RuneAppNode.text("Loading…", "caption")
        } else if (sorted.isEmpty()) {
            children += RuneAppNode.text(
                "No bookmarks yet. Save a word from the dictionary.", "caption",
            )
        } else {
            sorted.forEachIndexed { index, bookmark ->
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
        onModal(
            RuneAppNode(
                id = "bookmarks:close", type = "card", title = "Bookmarks",
                children = children,
            )
        )
    }

    private fun remove(bookmark: Bookmark) {
        scope.launch {
            withContext(Dispatchers.IO) {
                AppDatabase.getDatabase(context).bookmarkDao().deleteByKey(
                    bookmark.kanji, bookmark.reading, bookmark.dictionaryName,
                )
            }
            Toast.makeText(context, "Removed ${bookmark.kanji}", Toast.LENGTH_SHORT).show()
            reload()
        }
    }

    private fun exportCsv() {
        val csv = BookmarkCsv.render(BookmarkSort.apply(rows, newestFirst))
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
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

    private fun countLabel(): String = when (rows.size) {
        0 -> "No bookmarks yet. Save a word from the dictionary."
        1 -> "1 bookmarked word"
        else -> "${rows.size} bookmarked words"
    }

    private companion object {
        const val EXPORT_DIR = "bookmarks"
        const val FILE_PROVIDER_SUFFIX = ".protofileprovider"
    }
}
