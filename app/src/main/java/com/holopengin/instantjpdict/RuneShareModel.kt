package com.holopengin.instantjpdict

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import com.google.gson.Gson
import dev.rune.RuneView
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The Rune model for [ShareImageActivity], the same contract the accessibility service
 * uses. The activity owns the image/OCR lifecycle; this class owns the JSON state, the
 * lookup/alternatives state machine and the action queue.
 */
internal class RuneShareModel(
    private val context: Context,
    private val controller: OcrOverlayStateController,
    private val scope: CoroutineScope,
    private val view: RuneView,
    private val passMutex: Mutex,
    val epoch: Long,
    private val onClose: () -> Unit,
    /**
     * Told which character the alternatives panel just opened for, so the
     * activity — which owns the composed image — can crop and upload its
     * preview. This model has no bitmap of its own to crop.
     */
    private val onAlternativesOpened: (line: Int, char: Int) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val gson = Gson()
    private var closed = false
    private var polling = false
    private var generation = 0L
    private var lines: List<Pair<Int, LineResult>> = emptyList()
    private var lookup: OcrOverlayStateController.Result? = null
    private var lookupLine = -1
    private var lookupChar = -1
    private var lookupJob: Job? = null
    private var loading = false
    private var altLine = -1
    private var altChar = -1
    private var panel: String? = null
    private var status = ""
    private var toast: String? = null
    private var imageWidth = 0
    private var imageHeight = 0

    private val poll = object : Runnable {
        override fun run() {
            if (closed || RuneSurfaceEpoch.liveHost() != epoch) return
            while (true) {
                val action = RuneOverlayBridge.takeAction(epoch) ?: break
                try {
                    handleAction(JSONObject(action))
                } catch (t: Throwable) {
                    Log.e(TAG, "Rune action failed: $action", t)
                }
                if (closed) return
            }
            handler.postDelayed(this, POLL_MS)
        }
    }

    fun start() {
        view.visibility = View.INVISIBLE
        view.alpha = 0f
        resume()
    }

    /** Stop polling and pause the surface when the Activity goes to the back. */
    fun pause() {
        if (closed) return
        polling = false
        handler.removeCallbacks(poll)
        // A dead view's onPause would dispatch into the host that replaced it.
        if (RuneSurfaceEpoch.liveHost() == epoch) view.onPause()
    }

    fun resume() {
        if (closed) return
        val live = RuneSurfaceEpoch.liveHost() == epoch
        if (live) view.onResume()
        if (live && !polling) {
            polling = true
            handler.postDelayed(poll, POLL_MS)
        }
    }

    fun setImage(bitmap: Bitmap): Job {
        if (closed || RuneSurfaceEpoch.liveHost() != epoch) return Job().apply { complete() }
        imageWidth = bitmap.width
        imageHeight = bitmap.height
        return scope.launch {
            val source = if (bitmap.config == Bitmap.Config.ARGB_8888) {
                bitmap
            } else {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
            } ?: run {
                Log.e(TAG, "ARGB_8888 copy failed")
                return@launch
            }
            val width = source.width
            val height = source.height
            val rgba = try {
                withContext(Dispatchers.IO) {
                    ByteBuffer.allocateDirect(source.byteCount).also {
                        source.copyPixelsToBuffer(it)
                        it.rewind()
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "pixel copy failed", t)
                null
            } finally {
                if (source !== bitmap) source.recycle()
            }
            val buffer = rgba ?: return@launch
            withContext(Dispatchers.Main) {
                if (!closed && RuneSurfaceEpoch.liveHost() == epoch) {
                    try {
                        RuneOverlayBridge.setImageRgba(epoch, width, height, buffer)
                        view.postOnAnimation {
                            view.postOnAnimation {
                                if (!closed && RuneSurfaceEpoch.liveHost() == epoch) {
                                    view.alpha = 1f
                                    view.visibility = View.VISIBLE
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        Log.e(TAG, "screenshot upload failed", t)
                    }
                }
            }
        }
    }

    fun runOcr(image: Bitmap, engine: OcrEngine): Job = scope.launch {
        generation++
        val pass = generation
        lookupJob?.cancel()
        loading = false
        val started = android.os.SystemClock.elapsedRealtime()
        val pageLines = try {
            withContext(Dispatchers.IO) {
                passMutex.withLock { engine.recognizePage(image) }
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            Log.e(TAG, "share OCR failed", t)
            status = "OCR failed"
            push()
            return@launch
        }
        // A rotation/rebuild may have started a newer pass while this one was
        // waiting on the engine; its coordinates no longer belong to the image.
        if (closed || pass != generation) return@launch
        controller.activeLineBoxes = pageLines.map { it.first }
        controller.activeLineResults = pageLines.map { it.second }.toMutableList()
        controller.updateGlobalData()
        lines = controller.activeLineResults.mapIndexedNotNull { index, line ->
            line?.let { index to it }
        }
        lookup = null
        lookupLine = -1
        lookupChar = -1
        panel = null
        status = "${lines.size} ln | ${controller.activeAllChars.size} chr | " +
            "${android.os.SystemClock.elapsedRealtime() - started}ms"
        push()
    }

    fun closeLayer(): Boolean {
        if (panel == null) return false
        lookupJob?.cancel()
        loading = false
        panel = if (panel == "alternatives") "lookup" else null
        altLine = -1
        altChar = -1
        push()
        return true
    }

    /** Stop polling without closing the host: another RuneView already did. */
    fun abandon() {
        if (closed) return
        closed = true
        polling = false
        handler.removeCallbacks(poll)
        lookupJob?.cancel()
    }

    fun close() {
        if (closed) return
        closed = true
        polling = false
        handler.removeCallbacks(poll)
        lookupJob?.cancel()
    }

    private fun handleAction(action: JSONObject) {
        Log.d(TAG, "rune share action: $action")
        when (action.optString("action")) {
            "lookup" -> lookup(action.optInt("line"), action.optInt("char"))
            "close" -> onClose()
            "tapAway" -> tapAway()
            "closePanel" -> {
                lookupJob?.cancel()
                loading = false
                panel = if (panel == "alternatives") "lookup" else null
                altLine = -1
                altChar = -1
                push()
            }
            "alternatives" -> openAlternatives(action.optInt("line"), action.optInt("char"))
            "candidate" -> replace(
                action.optInt("line"),
                action.optInt("char"),
                action.optString("candidate"),
            )
            "manual" -> replace(
                action.optInt("line"),
                action.optInt("char"),
                action.optString("text"),
            )
            "bookmark" -> toggleBookmark(action.optString("term"))
            "copy" -> copyText(action.optString("text"))
        }
    }

    private fun tapAway() {
        when (panel) {
            "alternatives" -> panel = "lookup"
            "lookup" -> {
                panel = null
                lookup = null
                lookupJob?.cancel()
                loading = false
            }
            else -> {
                onClose()
                return
            }
        }
        altLine = -1
        altChar = -1
        push()
    }

    private fun lookup(line: Int, char: Int) {
        if (lines.none { it.first == line } || char < 0) return
        if (controller.isBlankAt(line, char)) {
            openAlternatives(line, char)
            return
        }
        lookupLine = line
        lookupChar = char
        loading = true
        if (panel == null) panel = "lookup"
        status = ""
        push()
        lookupJob?.cancel()
        lookupJob = scope.launch {
            kotlinx.coroutines.delay(200)
            val result = withContext(Dispatchers.IO) { controller.lookup(line, char) }
            if (closed) return@launch
            loading = false
            if (result == null || result.matches.isEmpty()) {
                lookup = null
                panel = "lookup"
                status = ""
                push()
                return@launch
            }
            lookup = result
            lookupLine = line
            lookupChar = char
            panel = "lookup"
            status = ""
            push()
        }
    }

    private fun openAlternatives(line: Int, char: Int) {
        if (lines.none { it.first == line } || char < 0) return
        lookupJob?.cancel()
        loading = false
        if (controller.isBlankAt(line, char)) controller.selectBlankPosition(line, char)
        lookupLine = line
        lookupChar = char
        altLine = line
        altChar = char
        panel = "alternatives"
        status = ""
        push()
        onAlternativesOpened(line, char)
    }

    /**
     * Upload the alternatives preview crop for ([line], [char]) — an encoded
     * PNG, or empty to clear. A crop that lands after the panel has moved on
     * to another character (or closed) is dropped here rather than shown
     * against the wrong character; Rune also keys the crop by (line, char).
     */
    fun setPreview(line: Int, char: Int, png: ByteArray) {
        if (closed || RuneSurfaceEpoch.liveHost() != epoch) return
        if (panel != "alternatives" || altLine != line || altChar != char) return
        try {
            RuneOverlayBridge.setPreview(epoch, line, char, png)
            // The crop is encoded off the main thread; Choreographer is
            // thread-local, so schedule the frame from the view's thread.
            view.post {
                if (!closed && RuneSurfaceEpoch.liveHost() == epoch) view.scheduleFrame()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "preview upload failed", t)
        }
    }

    private fun replace(line: Int, char: Int, replacement: String) {
        val newChar = replacement.firstOrNull() ?: return
        controller.updateCharacter(line, char, newChar)
        lines = controller.activeLineResults.mapIndexedNotNull { index, item ->
            item?.let { index to it }
        }
        altLine = -1
        altChar = -1
        lookup(line, char)
    }

    private fun toggleBookmark(term: String) {
        val candidate = lookup?.matches?.firstOrNull { it.term == term }?.bookmark
        if (candidate == null) {
            showToast("Cannot bookmark $term")
            return
        }
        scope.launch {
            val saved = try {
                BookmarkStore.toggle(context, candidate)
            } catch (t: Throwable) {
                Log.e(TAG, "bookmark toggle failed", t)
                false
            }
            showToast(if (saved) "Bookmarked ${candidate.kanji}" else "Removed ${candidate.kanji}")
        }
    }

    private fun copyText(text: String) {
        if (text.isEmpty()) return
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("InstantJPDict", text))
            showToast("$text copied")
        } catch (t: Throwable) {
            Log.e(TAG, "copy failed", t)
        }
    }

    private fun showToast(text: String) {
        toast = text
        push()
        scope.launch {
            delay(2100)
            if (toast == text) {
                toast = null
                push()
            }
        }
    }

    private fun push() {
        if (closed || RuneSurfaceEpoch.liveHost() != epoch) return
        try {
            RuneOverlayBridge.setState(epoch, gson.toJson(buildState()))
        } catch (t: Throwable) {
            Log.e(TAG, "state upload failed", t)
        }
    }

    private fun buildState(): RuneUiState {
        val selection = if (lookupLine >= 0 && lines.any { it.first == lookupLine }) {
            RuneSelection(
                line = lookupLine,
                char = lookupChar.coerceAtLeast(0),
                length = (lookup?.maxLen ?: 1).coerceAtLeast(1),
            )
        } else {
            null
        }
        val lookupState = lookup?.let { result ->
            RuneLookup(
                line = lookupLine,
                char = lookupChar,
                word = result.cacheKey.take(result.maxLen).ifEmpty {
                    result.matches.firstOrNull()?.term.orEmpty()
                },
                entries = result.matches.map(::entry),
            )
        }
        val alternatives = if (panel == "alternatives" && altLine >= 0) {
            controller.getAlternativesUiState(altLine, altChar)?.let { ui ->
                RuneAlternatives(
                    line = altLine,
                    char = altChar,
                    manual = ui.showManualInput,
                    candidates = ui.candidates.map { candidate ->
                        RuneCandidate(
                            char = candidate.char.toString(),
                            selected = candidate.isSelected,
                            source = candidate.source.name.lowercase(),
                        )
                    },
                )
            }
        } else {
            null
        }
        val neighborLine = lookupLine.takeIf { it >= 0 } ?: altLine.takeIf { it >= 0 }
        val neighborLines = controller.getNeighborUiState().mapNotNull { state ->
            if (state.chars.isEmpty()) {
                null
            } else {
                RuneNeighborLine(state.lineIdx, state.chars.map { it.text })
            }
        }
        val selectedChar = if (panel == "alternatives") altChar else lookupChar
        val orderedNeighbors = neighborLine?.let { line ->
            val start = neighborLines.indexOfFirst { it.line == line }
            if (start > 0) neighborLines.drop(start) + neighborLines.take(start) else neighborLines
        } ?: neighborLines
        val neighbors = neighborLine
            ?.takeIf { line -> neighborLines.any { it.line == line } }
            ?.let { line ->
                RuneNeighbors(
                    lines = orderedNeighbors,
                    selectedLine = line,
                    selectedChar = selectedChar.coerceAtLeast(0),
                )
            }
        val density = context.resources.displayMetrics.density
        val statusBar = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            .takeIf { it > 0 }
            ?.let { context.resources.getDimensionPixelSize(it) }
            ?: (24 * density).toInt()
        return RuneUiState(
            generation = generation,
            status = status,
            progress = -1f,
            loading = loading,
            density = density,
            statusBarHeight = statusBar / density,
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            lines = lines.map { (index, line) -> line(index, line) },
            selection = selection,
            lookup = lookupState,
            alternatives = alternatives,
            neighbors = neighbors,
            toast = toast,
            panel = panel,
            showBack = true,
            showDiff = OverlayDiff.showButton(context),
        )
    }

    private fun line(index: Int, line: LineResult): RuneLine {
        val chars = line.text.map { it.toString() }
        return RuneLine(
            index = index,
            text = line.text,
            chars = chars,
            boxes = line.charBoxes.map {
                floatArrayOf(
                    it.left.toFloat(),
                    it.top.toFloat(),
                    it.right.toFloat(),
                    it.bottom.toFloat(),
                )
            },
            tilt = line.tiltDeg,
            vertical = line.isVertical,
            screenText = line.fromScreenText,
            glyphScale = line.glyphScale,
            charScales = line.charScales ?: FloatArray(0),
            halfWidth = BooleanArray(line.text.length) { OcrEngine.isHalfWidth(line.text[it]) },
        )
    }

    private fun entry(entry: FormattedEntry): RuneEntry {
        val groups = entry.readingGroups.map { group ->
            val senses = if (group.renderSenses) {
                group.senseGroups
                    .flatMap { it.senses }
                    .mapNotNull { sense -> nodes(sense.nodes) }
                    .filter { it.isNotBlank() }
            } else {
                emptyList()
            }
            val examples = group.senseGroups
                .flatMap { it.senses }
                .flatMap { it.nodes }
                .flatMap(::examples)
                .distinct()
            RuneReadingGroup(
                reading = group.reading,
                tags = group.senseGroups.flatMap { it.tags }.distinct().take(8),
                senses = senses,
                examples = examples,
            )
        }
        return RuneEntry(
            term = entry.term,
            dictionary = entry.dictionaryName,
            deinflection = entry.deinflection?.label(entry.term),
            bookmarkKey = entry.bookmark?.let { "${it.kanji}｜${it.reading}｜${it.dictionaryName}" },
            groups = groups,
        )
    }

    private fun nodes(nodes: List<DefinitionNode>): String =
        nodes.joinToString("") { node ->
            when (node) {
                is DefinitionNode.Text -> node.text
                is DefinitionNode.Ruby -> "${node.term}（${node.reading}）"
                is DefinitionNode.Tag -> "［${node.text}］"
                is DefinitionNode.Example -> listOfNotNull(node.japanese, node.english).joinToString(" / ")
                is DefinitionNode.ListBlock -> node.items.joinToString(" / ") { nodes(it) }
                is DefinitionNode.Table -> node.rows.joinToString(" / ") { row ->
                    row.joinToString(" | ") { cell -> nodes(cell) }
                }
                is DefinitionNode.Group -> nodes(node.nodes)
                is DefinitionNode.Citation -> node.text
            }
        }.replace(Regex("\\s+"), " ").trim()

    private fun examples(node: DefinitionNode): List<String> = when (node) {
        is DefinitionNode.Example -> listOfNotNull(
            node.japanese?.takeIf { it.isNotBlank() },
            node.english?.takeIf { it.isNotBlank() },
        ).joinToString(" / ").takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()
        is DefinitionNode.ListBlock -> node.items.flatten().flatMap(::examples)
        is DefinitionNode.Table -> node.rows.flatten().flatten().flatMap(::examples)
        is DefinitionNode.Group -> node.nodes.flatMap(::examples)
        else -> emptyList()
    }

    private companion object {
        const val TAG = "RuneShare"
        const val POLL_MS = 40L
    }
}
