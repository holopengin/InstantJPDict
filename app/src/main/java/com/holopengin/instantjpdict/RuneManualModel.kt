package com.holopengin.instantjpdict

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration.UI_MODE_NIGHT_MASK
import android.content.res.Configuration.UI_MODE_NIGHT_YES
import android.util.Log
import android.util.LruCache
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.holopengin.instantjpdict.data.CoreDatabase
import com.holopengin.instantjpdict.util.BookmarkCandidate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * #89: the manual lookup screen, rendered by the app-mode Rune surface.
 *
 * The lookup machine is the one the OCR overlay uses: [OcrOverlayStateController.lookupText]
 * (JP→EN) and [OcrOverlayStateController.lookupDefinitionText] (EN→JP). The
 * screen's field, direction switch and result cards are nodes; [RuneAppHost]
 * carries the actions back here. Results are built from the same
 * [FormattedEntry] data the native renderer used, so the words, readings,
 * senses, examples and citations match; the card layout is Rune's.
 */
internal class RuneManualModel(
    private val activity: AppCompatActivity,
    private val host: RuneAppHost,
    private val controller: OcrOverlayStateController,
    private val scope: CoroutineScope,
    private val onFinish: () -> Unit,
    private val onHideIme: () -> Unit,
) {
    private var query = ""
    private var mode = ManualLookupMode.DEFAULT
    private var loading = false
    private var entries: List<FormattedEntry> = emptyList()
    private var status = ""
    private var lookupJob: Job? = null
    private var indexNoticeShown = false

    /** EN→JP scans the dictionary; a repeat of the same query should not repeat it. */
    private val definitionCache = LruCache<String, List<FormattedEntry>>(16)

    /** The result count, for the process-text device test. */
    val resultCount: Int get() = entries.size

    /** The current field text, saved across a host-replacement recreate. */
    val currentQuery: String get() = query

    fun start() {
        mode = ManualLookupMode.read(activity)
        push()
    }

    /** A share/selection launch: seed the box and look the text up immediately. */
    fun prefill(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        query = trimmed
        runLookup(trimmed, 0)
    }

    fun handle(action: JSONObject) {
        when (val id = action.optString("id")) {
            "manual:back", "back" -> onFinish()
            "manual:submit" -> {
                onHideIme()
                if (query.isNotBlank()) runLookup(query, 0)
            }
            "manual:mode:jp" -> selectMode(ManualLookupMode.JP_TO_EN)
            "manual:mode:en" -> selectMode(ManualLookupMode.EN_TO_JP)
            "manual:query" -> {
                val text = action.optString("value")
                if (text == query) return
                query = text
                if (text.isBlank()) {
                    lookupJob?.cancel()
                    loading = false
                    status = ""
                    entries = emptyList()
                    push()
                } else {
                    runLookup(text, LIVE_LOOKUP_DEBOUNCE_MS)
                }
            }
            else -> {
                if (id.startsWith("manual:bookmark:")) {
                    val index = id.substringAfterLast(':').toIntOrNull() ?: return
                    toggleBookmark(index)
                } else if (id.startsWith("manual:copy:")) {
                    val index = id.substringAfterLast(':').toIntOrNull() ?: return
                    copyEntry(index)
                } else {
                    Log.d(TAG, "unhandled action: $action")
                }
            }
        }
    }

    private fun selectMode(next: ManualLookupMode) {
        if (next == mode) return
        mode = next
        ManualLookupMode.write(activity, next)
        if (query.isBlank()) {
            entries = emptyList()
            push()
        } else {
            runLookup(query, 0)
        }
    }

    /**
     * Run the shared chain off the main thread. A new run cancels the one in
     * flight, and the result is checked against the current query before it is
     * shown, exactly as the native screen did.
     */
    private fun runLookup(text: String, debounceMs: Long) {
        lookupJob?.cancel()
        val activeMode = mode
        val wasLoading = loading
        loading = true
        status = ""
        // A burst of typing is already showing the loading row; do not upload a
        // full state per keystroke on top of the field's local edit.
        if (!wasLoading) push()
        lookupJob = scope.launch {
            if (debounceMs > 0) delay(debounceMs)
            val started = System.currentTimeMillis()
            val result = try {
                withContext(Dispatchers.IO) {
                    when (activeMode) {
                        ManualLookupMode.EN_TO_JP -> {
                            CoreDatabase.get(activity).requestGlossIndex()
                            val key = text.trim().lowercase(java.util.Locale.ROOT)
                            val cached = key.takeIf { it.isNotEmpty() }?.let { definitionCache.get(it) }
                            if (cached != null) {
                                cached
                            } else {
                                val fresh = controller.lookupDefinitionText(text)
                                if (key.isNotEmpty()) definitionCache.put(key, fresh)
                                fresh
                            }
                        }
                        else -> controller.lookupJapaneseText(text)
                    }
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.e(TAG, "lookup $activeMode failed", t)
                if (activeMode == mode && query == text) {
                    loading = false
                    status = "Lookup failed: ${t.message ?: t.javaClass.simpleName}"
                    push()
                }
                return@launch
            }
            Log.d(
                TAG,
                "lookup $activeMode took ${System.currentTimeMillis() - started}ms, " +
                    "${result.size} entries, ${text.length} chars",
            )
            if (activeMode == ManualLookupMode.EN_TO_JP &&
                CoreDatabase.get(activity).isGlossIndexing() &&
                !indexNoticeShown
            ) {
                indexNoticeShown = true
                Toast.makeText(
                    activity,
                    "Preparing the English index. This search uses the slow path.",
                    Toast.LENGTH_LONG,
                ).show()
            }
            if (activeMode != mode || query != text) return@launch
            entries = result
            loading = false
            push()
        }
    }

    private fun toggleBookmark(index: Int) {
        val entry = entries.getOrNull(index) ?: return
        val candidate: BookmarkCandidate = entry.bookmark ?: return
        scope.launch {
            val saved = try {
                BookmarkStore.toggle(activity, candidate)
            } catch (t: Throwable) {
                Log.e(TAG, "bookmark toggle failed", t)
                return@launch
            }
            Toast.makeText(
                activity,
                if (saved) "Bookmarked ${candidate.kanji}" else "Removed ${candidate.kanji}",
                Toast.LENGTH_SHORT,
            ).show()
            push()
        }
    }

    private fun copyEntry(index: Int) {
        val entry = entries.getOrNull(index) ?: return
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(entry.term, entry.term))
        Toast.makeText(activity, "Copied ${entry.term}", Toast.LENGTH_SHORT).show()
    }

    private fun push() {
        val nodes = mutableListOf<RuneAppNode>()
        if (loading) {
            nodes += RuneAppNode.text("Looking up…", "caption")
        } else if (entries.isEmpty() && query.isNotBlank()) {
            nodes += RuneAppNode.text("No results found", "caption")
        }
        entries.forEachIndexed { index, entry -> nodes += entryCard(index, entry) }
        val dark = activity.resources.configuration.uiMode and UI_MODE_NIGHT_MASK ==
            UI_MODE_NIGHT_YES
        host.setState(
            RuneAppUiState(
                screen = "manual",
                title = "Manual lookup",
                status = status,
                dark = dark,
                nodes = nodes,
                manual = RuneManualUi(
                    query = query,
                    hint = activity.getString(mode.hintRes),
                    enToJp = mode == ManualLookupMode.EN_TO_JP,
                    loading = loading,
                ),
            )
        )
    }

    private fun entryCard(index: Int, entry: FormattedEntry): RuneAppNode {
        val children = mutableListOf<RuneAppNode>()
        children += RuneAppNode.text(entry.term, "title")
        val firstReading = entry.readingGroups.firstOrNull()?.reading
        if (!firstReading.isNullOrEmpty() && firstReading != entry.term) {
            children += RuneAppNode.text(firstReading, "caption")
        }
        entry.deinflection?.let { chain ->
            children += RuneAppNode.text(chain.label(entry.term), "caption")
        }
        entry.readingGroups.forEach { group ->
            if (!group.renderSenses) return@forEach
            group.senseGroups.forEach { senseGroup ->
                if (senseGroup.tags.isNotEmpty()) {
                    children += RuneAppNode.text(senseGroup.tags.joinToString(" · "), "caption")
                }
                senseGroup.senses.forEachIndexed { senseIndex, sense ->
                    val text = flatNodes(sense.nodes)
                    if (text.isNotBlank()) {
                        children += RuneAppNode.text("${senseIndex + 1}. $text")
                    }
                }
                senseGroup.senses
                    .flatMap { it.nodes }
                    .flatMap(::exampleTexts)
                    .distinct()
                    .forEach { children += RuneAppNode.text("例: $it", "caption") }
            }
        }
        entry.dictionaryName?.takeIf { it.isNotBlank() }?.let {
            children += RuneAppNode.text(it, "caption")
        }
        entry.bookmark?.let { candidate ->
            val saved = BookmarkStore.isBookmarked(candidate.key)
            children += RuneAppNode.button(
                "manual:bookmark:$index",
                if (saved) "★ Saved" else "☆ Bookmark",
                "outlined",
            )
        }
        children += RuneAppNode.button("manual:copy:$index", "Copy", "text")
        return RuneAppNode(
            id = "manual:entry:$index",
            type = "card",
            children = children,
        )
    }

    /** One line for a definition's structured nodes, like the overlay's card. */
    private fun flatNodes(nodes: List<DefinitionNode>): String =
        nodes.joinToString("") { node ->
            when (node) {
                is DefinitionNode.Text -> node.text
                is DefinitionNode.Ruby -> "${node.term}（${node.reading}）"
                is DefinitionNode.Tag -> "［${node.text}］"
                is DefinitionNode.Example -> listOfNotNull(node.japanese, node.english)
                    .joinToString(" / ")
                is DefinitionNode.ListBlock -> node.items.joinToString(" / ") { flatNodes(it) }
                is DefinitionNode.Table -> node.rows.joinToString(" / ") { row ->
                    row.joinToString(" | ") { cell -> flatNodes(cell) }
                }
                is DefinitionNode.Group -> flatNodes(node.nodes)
                is DefinitionNode.Citation -> node.text
            }
        }.replace(Regex("\\s+"), " ").trim()

    private fun exampleTexts(node: DefinitionNode): List<String> = when (node) {
        is DefinitionNode.Example -> listOfNotNull(
            node.japanese?.takeIf { it.isNotBlank() },
            node.english?.takeIf { it.isNotBlank() },
        ).joinToString(" / ").takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()
        is DefinitionNode.ListBlock -> node.items.flatten().flatMap(::exampleTexts)
        is DefinitionNode.Table -> node.rows.flatten().flatten().flatMap(::exampleTexts)
        is DefinitionNode.Group -> node.nodes.flatMap(::exampleTexts)
        else -> emptyList()
    }

    private companion object {
        const val TAG = "RuneManual"
        const val LIVE_LOOKUP_DEBOUNCE_MS = 200L
    }
}
