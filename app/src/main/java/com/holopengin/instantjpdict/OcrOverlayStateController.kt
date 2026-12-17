package com.holopengin.instantjpdict

import com.holopengin.instantjpdict.data.CoreDatabase
import com.holopengin.instantjpdict.util.Deinflector
import com.holopengin.instantjpdict.util.DeinflectionChain
import com.holopengin.instantjpdict.util.OovCandidates
import com.holopengin.instantjpdict.util.CharLm
import com.holopengin.instantjpdict.util.GapCandidates
import com.holopengin.instantjpdict.util.OovSuggestions
import com.holopengin.instantjpdict.util.BookmarkCandidate
import uniffi.nav_graph_core.*

data class LineResult(
    var text: String,
    val charBoxes: List<JpDictRect>,
    val alternatives: List<MutableList<Pair<Char, Float>>>,
    val isVertical: Boolean = false,
    val overrides: MutableMap<Int, Pair<Char, Float>> = mutableMapOf(),
    /**
     * Cached top-15 alternatives for EVERY timestep, for slider re-decode without re-running model.
     *
     * Recognition stores a [TimestepTopK] here rather than the nested rows: it
     * *is* a `List<List<Pair<Char, Float>>>`, so this field, `copy`, `equals`
     * and every reader are unchanged, but the rows are built lazily from the
     * decode's flat cell list the first time something reads one. The page path
     * never does — only the slider re-decode, the blank-candidate list and the
     * rare second gap plan call do.
     */
    val rawAlternatives: List<List<Pair<Char, Float>>> = emptyList(),
    val seqLenTotal: Int = 0,
    val cropW: Int = 0,
    val cropH: Int = 0,
    val cropX: Int = 0,
    val cropY: Int = 0,
    /** CTC timestep column per emitted char (#49) — lets tests recompute
     * char boxes under any BOX_LAYOUT_MODE from one recognition run. */
    val charCols: FloatArray = floatArrayOf(),
    /** #53: this Line's upright-crop placement when it was detected rotated;
     * null on the default axis-aligned path. The char boxes above stay
     * source-space AABBs (of the rotated cells) so every consumer that only
     * knows rects keeps working; [tiltDeg] tells the renderer how far to turn
     * each glyph, and [glyphSizePx] measures text in the upright frame. */
    val quad: JpDictQuad? = null,
    /**
     * #106: this line's characters came from the accessibility tree rather than
     * from recognition, and the overlay draws them in the tree's own colour
     * (orange) so the two sources can be told apart at a glance — the app's red is
     * a recognition. Purely a display fact: nothing downstream branches on it.
     *
     * Last parameter on purpose: this class is built positionally in a few places,
     * and a field added in the middle would silently shift those arguments.
     */
    val fromScreenText: Boolean = false,
    /**
     * #106: how much a node-backed line's glyphs are scaled so their measured width
     * matches the width of the line they were drawn as ([ScreenTextPlan.measuredScale]
     * computes it). 1 for every recognised line, and for any line whose text already
     * spans its box. Last parameter on purpose, like [fromScreenText]: this class is
     * built positionally in places.
     */
    val glyphScale: Float = 1f,
    /**
     * #106: the per-character size factors of a tree-sourced line, `null` for every
     * line that is drawn at one size (which is every recognised line, and every
     * node-backed line with no larger run).
     *
     * The app may draw one line at several sizes — Aedict's `外為: がいため rare` at
     * ~50px, ~33px and ~14px — and [ScreenTextInkProfile] recovers those sizes from
     * the screenshot's ink. The values here are **normalised so the largest is 1**:
     * the line's own frame ([glyphScale], the char boxes' height) is unchanged and
     * the *body* characters shrink, which is the app's geometry — the detected box
     * hugs the tallest run, and everything else is smaller within it.
     *
     * A line with all-1 scales and a `null` array are the same thing to every reader;
     * `null` is the default so the recognised path allocates nothing. Last parameter
     * on purpose, like [fromScreenText] and [glyphScale].
     */
    val charScales: FloatArray? = null,
) {
    /** #53: clockwise glyph rotation in source pixels; 0 = exactly as today. */
    val tiltDeg: Float get() = quad?.tiltDeg ?: 0f

    /** #53: the source-pixel glyph size the overlay draws this Line at. The
     *  default path is the old inline expression (the largest char box
     *  height); the rotated path measures the upright frame's CROSS axis,
     *  because its char boxes are AABBs of rotated cells and would oversize
     *  the glyphs.
     *
     *  The upright frame's cross axis is `cropH` for a horizontal Line and
     *  `cropW` for a vertical one — the same axis `computeCharBoxes` treats as
     *  the char height/short side. Dividing `cropH` by `seqLenTotal` for the
     *  vertical case (as an earlier revision did) yields the per-timestep step
     *  in model pixels, ~6x smaller than a glyph, and rendered tategaki text
     *  at a fraction of its size. */
    fun glyphSizePx(): Int = if (quad == null) {
        charBoxes.maxOfOrNull { it.height() } ?: 0
    } else if (isVertical) {
        cropW.coerceAtLeast(1)
    } else {
        cropH.coerceAtLeast(1)
    }
}

sealed class DefinitionNode {
    data class Text(val text: String) : DefinitionNode()
    data class Ruby(val term: String, val reading: String, val isMini: Boolean) : DefinitionNode()
    data class Tag(val text: String, val category: String = "general") : DefinitionNode()
    data class Example(
        val japanese: String?,
        val english: String?,
        val content: List<DefinitionNode>?,
        /** #88: an example split into parts (Jitendex's `example-sentence-a`
         *  Japanese and `example-sentence-b` English divisors); each part is
         *  rendered as its own line, so a ruby-laden Japanese sentence is not
         *  joined to its translation by a comma. Empty on the plain-content
         *  shape. */
        val parts: List<List<DefinitionNode>> = emptyList(),
    ) : DefinitionNode()
    data class ListBlock(val items: List<List<DefinitionNode>>, val type: String?) : DefinitionNode()
    data class Table(val rows: List<List<List<DefinitionNode>>>) : DefinitionNode()
    data class Group(val nodes: List<DefinitionNode>, val isInline: Boolean) : DefinitionNode()
    /**
     * #88 follow-up: the source citation that closes a Jitendex entry
     * (`JMdict`, `JMdict | Tatoeba`). Its own node so the renderer can draw it
     * as a small, faint footnote rather than definition-weight text.
     */
    data class Citation(val text: String) : DefinitionNode()
}

data class FormattedSense(
    val index: Int,
    val nodes: List<DefinitionNode>
)

data class FormattedSenseGroup(
    val tags: List<String>,
    val senses: List<FormattedSense>,
    val isForms: Boolean,
    /**
     * #88: structured group-level metadata (Jitendex `part-of-speech-info`,
     * `field-info`, `misc-info`, …), rendered once before [senses]. Empty for
     * JMdict/KANJIDIC, whose group metadata is the string [tags] instead.
     */
    val header: List<DefinitionNode> = emptyList(),
    /**
     * #88: structured non-sense content that trails the senses — the Jitendex
     * forms table and attribution — rendered once after [senses], unnumbered.
     */
    val trailing: List<DefinitionNode> = emptyList()
)

data class FormattedHeadword(
    val kanji: String,
    val onyomi: String?,
    val kunyomi: String?
)

data class FormattedReadingGroup(
    val reading: String,
    val headwords: List<FormattedHeadword>,
    val senseGroups: List<FormattedSenseGroup>,
    val isKanjiEntry: Boolean,
    /** #43: downstep positions for this reading (empty = no pitch data).
     * Rendered as one colored-morae item on the entry's pitch line. */
    val pitchPositions: List<Int> = emptyList(),
    /**
     * False when an earlier reading group already rendered this same glossary.
     * A word's readings are all shown in the headword block, and Jitendex (and
     * JMdict) repeat one glossary across the rows of every reading, so
     * rendering the senses per reading would repeat every sense — and its
     * example box — once per reading.
     */
    val renderSenses: Boolean = true
)

data class FormattedEntry(
    val term: String,
    val readingGroups: List<FormattedReadingGroup>,
    /** Non-null when this entry matched via deinflection (or a JMdict
     * redirect, folded in as a "redirect" chain step, #65); null for direct
     * surface matches (which render exactly as before). */
    val deinflection: DeinflectionChain? = null,
    /** Display name of the dictionary this entry came from (null = unknown,
     * caption omitted). Entries never mix dictionaries. */
    val dictionaryName: String? = null,
    /** #67: what the popup's bookmark toggle saves, or null when this block has
     * no concrete headword to save. Stamped by the shared Rust formatter. */
    val bookmark: BookmarkCandidate? = null,
    /** Whether [bookmark]'s natural key is currently saved in the shared DB. */
    val bookmarkSaved: Boolean = false,
)

data class NeighborChar(
    val text: String,
    val isSelected: Boolean,
    val lineIdx: Int,
    val charIdx: Int
)

data class NeighborLine(
    val chars: List<NeighborChar>,
    val lineIdx: Int
)

data class AlternativeChar(
    val char: Char,
    val isSelected: Boolean,
    /**
     * Where this entry came from (#44): the head's own ranking, a component neighbour of
     * the current character, or one of its variant forms. The panel tints the generated
     * entries so "what the model saw" stays distinguishable from "what the components
     * suggest".
     */
    val source: OovSuggestions.Source = OovSuggestions.Source.HEAD
)

data class AlternativesUiState(
    val candidates: List<AlternativeChar>,
    val showManualInput: Boolean
)

enum class GamepadAction {
    NONE,
    NAVIGATE_LEFT, NAVIGATE_RIGHT, NAVIGATE_UP, NAVIGATE_DOWN,
    CONFIRM, BACK,
    SCROLL_UP, SCROLL_DOWN
}

class OcrOverlayStateController {

    /**
     * Component-derived popup candidates (#44). Null until the service finishes loading the
     * 266 KB component table off the main thread; the panel falls back to the head's own
     * list meanwhile, which is exactly the previous behaviour.
     */
    private var oovCandidates: OovCandidates? = null

    /** Character LM for ranking gap candidates (#44). Null until the service loads it off
     *  the main thread, and null forever if the asset is missing — either way the blank
     *  just offers the placeholder alone. */
    private var charLm: CharLm? = null
    var deinflector: Deinflector? = null
    var core: CoreDatabase? = null

    /**
     * The tap path's formatted results, keyed by the exact 20-character window it
     * searches. Moving the tap between characters on the same page usually revisits
     * a window (and every neighbour tap re-runs the same query), so a cache hit
     * skips the database scan, redirect BFS, formatting and kanji second pass that
     * made a revisit feel like a fresh lookup. Access-ordered so the least recently
     * used window is the one evicted; the value is immutable to the caller.
     */
    private val lookupCache = object : LinkedHashMap<String, ChainResult>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ChainResult>): Boolean =
            size > LOOKUP_CACHE_SIZE
    }

    /** Drop formatted results whose embedded bookmark state has changed. */
    fun clearLookupCache() = lookupCache.clear()

    var currentScale = 1f
    var currentTransX = 0f
    var currentTransY = 0f
    var currentWordLength = 0

    var activeLineBoxes: List<LineBox> = emptyList()
    var activeAllChars = mutableListOf<String>()
    var activeAllAlternatives = mutableListOf<List<Pair<Char, Float>>>()
    
    var currentTappedIdx = -1
    var currentTappedLineIdx = -1
    var currentTappedCharIdxInLine = -1
    
    var activeLineResults: MutableList<LineResult?> = mutableListOf()
    var navGraph: NavGraph? = null
    var lastHighlightedCoords = mutableListOf<Pair<Int, Int>>()
    var lastJoystickKeyCode = 0
    var lastLandscapeGravity = JpDictGravity.END
    var lastPortraitGravity = JpDictGravity.BOTTOM
    var lastManualInputCloseTime = 0L
    var lastNeighborHighlightedLine = -1
    var lastNeighborHighlightedChar = -1
    var isControllerNavigation = false
    
    var isDictionaryVisible = false
    var isAlternativesVisible = false

    /**
     * 2026-09-25 overlay-install perf pass: rebuild accounting, so "how often is
     * the page's derived data recomputed" is a number in logcat instead of an
     * inference from the source. [updateGlobalData] is O(page) — it re-derives
     * [activeAllChars] and [activeAllAlternatives] and rebuilds the WHOLE nav
     * graph — so a caller that runs it per installed line pays one prefix rebuild
     * per line, ~21 ms of the ~892 ms page for a 17-line page, and throws all but
     * the last away. `OcrOverlayView.startOcr` therefore calls it once after the
     * install loop and logs the delta; `GlobalDataRebuildTest` pins the
     * once-per-page contract and that the three other call sites still refresh.
     *
     * Cumulative for the life of the object and deliberately NOT reset by
     * [resetState]: the interesting number is a per-page delta, and a counter
     * that a clear could zero is one a log line can misread.
     */
    var globalDataUpdates = 0
        private set

    /** Nav-graph builds, counted apart from [globalDataUpdates] so a direct
     *  [rebuildNavGraph] (there is none today, but it is public) cannot be
     *  mistaken for a global refresh. One per [updateGlobalData]. */
    var navGraphBuilds = 0
        private set

    fun updateGlobalData() {
        globalDataUpdates++
        activeAllChars.clear()
        activeAllAlternatives.clear()
        activeLineResults.forEach { line ->
            line?.let {
                it.text.forEach { char -> activeAllChars.add(char.toString()) }
                it.alternatives.forEach { alts -> activeAllAlternatives.add(alts) }
            }
        }
        rebuildNavGraph()
    }

    /**
     * The most character boxes [rebuildNavGraph] will build a graph over.
     *
     * `jpdict_core::nav_graph::NavGraph::build` is O(n log n) since #107 — a
     * k-d tree answers the candidate queries and memory is O(n) — measured on
     * the host: 3,500 boxes ≈ 104 ms, 10,000 ≈ 147 ms, 50,000 ≈ 930 ms,
     * 100,000 ≈ 2.35 s. The cap is 20,000 (~0.3 s by that scaling): it covers
     * every realistic page many times over while still bounding what a hostile
     * tree can ask for.
     *
     * Above it [navGraph] is left **null**, which is the same graceful state a
     * page with fewer than five boxes gets: `navigate` falls back to same-line
     * left/right (see its null branch), and every other feature — tap-to-lookup,
     * the cursor, the neighbour chips — reads `activeLineResults` directly and is
     * unaffected. The alternative, truncating the box list, would build a graph
     * that silently navigates only a prefix of the page.
     *
     * The attacker case is why the bound exists: the accessibility tree can
     * publish up to `MAX_NODES` (512) nodes of `MAX_TEXT` (1000) characters each,
     * i.e. ~512k boxes; 20,000 is far below that, so a hostile page takes the
     * same-line fallback above rather than a half-million-node build.
     */
    companion object {
        const val MAX_NAV_BOXES = 20000

        /** The tap path's window length: [lookup] slices `globalIdx..globalIdx+20`. */
        const val LOOKUP_WINDOW = 20

        /** Formatted tap-path results retained for instant revisits. */
        const val LOOKUP_CACHE_SIZE = 24

        /**
         * #89: the manual path's input scope — the tap path's behaviour, mirrored.
         *
         * A tap does not search the whole line: it searches the window that STARTS
         * at the tapped character (`activeAllChars.subList(globalIdx, globalIdx + 20)`),
         * and the dedup pass keeps the LONGEST dictionary match that begins there.
         * A manual box means "search what I typed", so the window starts at the
         * first non-whitespace character and the same longest-match rule applies;
         * leading whitespace in a pasted share is trimmed for exactly that reason.
         * The 20-char cap is the tap's, kept here so the two paths disagree on
         * nothing but the origin.
         *
         * Pure (no Android, no provider), so the input-scope rule is pinned without
         * a controller harness.
         */
        fun inputScope(text: String): String {
            val trimmed = text.trimStart()
            return if (trimmed.length <= LOOKUP_WINDOW) trimmed else trimmed.substring(0, LOOKUP_WINDOW)
        }
    }

    fun rebuildNavGraph() {
        navGraphBuilds++
        val boxes = mutableListOf<BoundingBox>()
        for (line in activeLineResults) {
            line?.let {
                // Stop aggregating at the cap. Continuing would spend memory
                // building a list the graph will not be asked to consume, and the
                // count is the only thing the guard below needs.
                if (boxes.size + it.charBoxes.size > MAX_NAV_BOXES) {
                    boxes.clear()
                    break
                }
                for (box in it.charBoxes) {
                    boxes.add(BoundingBox(box.left, box.top, box.width(), box.height()))
                }
            }
        }
        navGraph = if (boxes.size in 5..MAX_NAV_BOXES) buildNavGraph(boxes) else null
    }

    fun getGlobalIdx(lineIdx: Int, charIdxInLine: Int): Int {
        var count = 0
        for (i in 0 until lineIdx) {
            count += activeLineResults[i]?.text?.length ?: 0
        }
        return count + charIdxInLine
    }

    fun getCoordsFromGlobalIdx(globalIdx: Int): Pair<Int, Int>? {
        var count = 0
        for (lineIdx in activeLineResults.indices) {
            val line = activeLineResults[lineIdx] ?: continue
            if (globalIdx < count + line.text.length) {
                return Pair(lineIdx, globalIdx - count)
            }
            count += line.text.length
        }
        return null
    }

    fun resetState() {
        currentScale = 1f
        currentTransX = 0f
        currentTransY = 0f
        currentTappedIdx = -1
        currentTappedLineIdx = -1
        currentTappedCharIdxInLine = -1
        activeLineResults.clear()
        activeLineBoxes = emptyList()
        isControllerNavigation = false
        isDictionaryVisible = false
        isAlternativesVisible = false
        // Results from the previous overlay can be stale after a dictionary or
        // bookmark change; a new session starts uncached, while revisits within
        // one page still hit the cache.
        lookupCache.clear()
        updateGlobalData()
    }

    /**
     * #78: the container changed size with the OCR run KEPT, so the boxes have to
     * be moved into the new composite's pixel space here rather than re-derived by
     * a second pass. [ShareImageActivity] handles a quarter turn in place now
     * (`configChanges` + `onConfigurationChanged`) and re-composes the composite at
     * the new container size; this is the other half — the transform, computed from
     * the two fit placements by [ImageShareFit.refit] and pinned by
     * `ImageShareRefitTest`, applied to every coordinate this object holds:
     *
     *  - [activeLineBoxes], the detect boxes, which draw the line borders;
     *  - every [LineResult.charBoxes] entry, which draws the per-character hit
     *    rects, the cursor and the lookup crop, and which [lookup] reads;
     *  - and, through [updateGlobalData], the derived [navGraph], which is built
     *    from the character boxes and would otherwise navigate by the OLD layout.
     *
     * The RUN itself is untouched: the text, the alternatives, the overrides and
     * the activity's own "turns the last pass read" bookkeeping are all kept — that
     * is the point of the change. Nothing here calls the engine.
     *
     * WHAT IS DELIBERATELY DROPPED, and why:
     *  - THE ZOOM/PAN. `currentScale`/`currentTransX`/`currentTransY` are the screen
     *    transform of the OLD composite (`screen = box * scale + trans`, with the
     *    content container's pivot at its origin), so a box number moved into the
     *    new pixel space would be drawn in a different place on screen unless the
     *    zoom were re-expressed for the new mapping too. The identity — scale 1, no
     *    translation — is the one choice that is right BY CONSTRUCTION: with it the
     *    composite is 1:1 with the container, which is exactly what the re-fit
     *    composed, and the tap-to-box inversion in [isNearCharacter] and
     *    [updateGravity] keeps agreeing with what is drawn. It is also what a
     *    re-created activity would have shown, so nothing the user could rely on is
     *    lost that the old behaviour did not lose; a maintained zoom would need its
     *    own anchor choice and is not what this asks for.
     *  - THE SELECTION AND THE OPEN PANEL: the tapped index and the
     *    dictionary/alternatives flags. The panel is positioned from the tapped
     *    box's screen position and the view's gravity rule, and re-deriving that
     *    placement here would be a second implementation of it. The view re-renders
     *    the boxes and the cursor from the kept results afterwards
     *    ([OcrOverlayView.refitContent]), so the run is still visible and still
     *    tappable — a tap simply starts a new lookup.
     */
    fun refitBoxes(refit: ImageShareFit.Refit) {
        // A container that did not change size asks for nothing: the activity's
        // re-fit is only run for a real size change, and this keeps the two in step.
        if (refit.isIdentity) return
        activeLineBoxes = activeLineBoxes.map { it.refitted(refit) }
        activeLineResults = activeLineResults.map { line ->
            line?.copy(
                charBoxes = line.charBoxes.map { it.refitted(refit) },
                // #53: the frame moves with the boxes; a rotated border that
                // kept its old corners would drift off its glyphs.
                quad = line.quad?.refitted(refit),
            )
        }.toMutableList()
        currentScale = 1f
        currentTransX = 0f
        currentTransY = 0f
        currentTappedIdx = -1
        currentTappedLineIdx = -1
        currentTappedCharIdxInLine = -1
        isDictionaryVisible = false
        isAlternativesVisible = false
        lastHighlightedCoords.clear()
        lastNeighborHighlightedLine = -1
        lastNeighborHighlightedChar = -1
        updateGlobalData()
    }

    /** One box through the re-fit transform: [ImageShareFit.Refit] owns the maths
     *  (plain ints, pinned by unit tests); this is only the [JpDictRect] spelling of
     *  it, so the object above stays free of app types and this file free of maths. */
    private fun JpDictRect.refitted(refit: ImageShareFit.Refit): JpDictRect =
        JpDictRect(
            refit.x(left),
            refit.y(top),
            refit.x(right),
            refit.y(bottom),
        )

    /** #53: a rotated Line's frame goes through the same transform, corner by
     *  corner. Under the app's re-fit (uniform scale, no rotation) the frame
     *  stays a rectangle; under a non-uniform one it shears, which the border
     *  renderer draws as-is. */
    private fun JpDictQuad.refitted(refit: ImageShareFit.Refit): JpDictQuad =
        JpDictQuad(
            QuadPoint(refit.offsetX + c0.x * refit.scaleX, refit.offsetY + c0.y * refit.scaleY),
            QuadPoint(refit.offsetX + c1.x * refit.scaleX, refit.offsetY + c1.y * refit.scaleY),
            QuadPoint(refit.offsetX + c2.x * refit.scaleX, refit.offsetY + c2.y * refit.scaleY),
            QuadPoint(refit.offsetX + c3.x * refit.scaleX, refit.offsetY + c3.y * refit.scaleY),
        )

    private fun LineBox.refitted(refit: ImageShareFit.Refit): LineBox =
        LineBox(rect.refitted(refit), quad?.refitted(refit))

    fun updateCharacter(lineIdx: Int, charIdx: Int, newChar: Char) {
        val line = activeLineResults.getOrNull(lineIdx) ?: return
        val charArray = line.text.toCharArray()
        if (charIdx in charArray.indices) {
            charArray[charIdx] = newChar
            line.text = String(charArray)
            
            // Save override (charIdx-based for PP-OCR)
            line.overrides[charIdx] = newChar to 1f

            updateGlobalData()
        }
    }

    fun navigate(keyCode: Int, rootWidth: Double, rootHeight: Double): Boolean {
        if (activeLineResults.isEmpty()) return false
        if (currentTappedLineIdx == -1 || currentTappedCharIdxInLine == -1) return false

        // Use nav graph if available
        val graph = navGraph
        if (graph != null) {
            val dir = when (keyCode) {
                JpDictKeyEvent.KEYCODE_DPAD_UP -> 0
                JpDictKeyEvent.KEYCODE_DPAD_DOWN -> 1
                JpDictKeyEvent.KEYCODE_DPAD_RIGHT -> 2
                JpDictKeyEvent.KEYCODE_DPAD_LEFT -> 3
                else -> return false
            }
            val target = navigate(graph, currentTappedIdx, dir) ?: return false
            val coords = getCoordsFromGlobalIdx(target) ?: return false
            currentTappedLineIdx = coords.first
            currentTappedCharIdxInLine = coords.second
            currentTappedIdx = target
            return true
        }

        // Legacy fallback: same-line left/right
        val line = activeLineResults[currentTappedLineIdx] ?: return false
        when (keyCode) {
            JpDictKeyEvent.KEYCODE_DPAD_LEFT, JpDictKeyEvent.KEYCODE_DPAD_RIGHT -> {
                val dir = if (keyCode == JpDictKeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
                if (currentTappedCharIdxInLine + dir in line.charBoxes.indices) {
                    currentTappedCharIdxInLine += dir
                    currentTappedIdx = getGlobalIdx(currentTappedLineIdx, currentTappedCharIdxInLine)
                    return true
                }
            }
        }
        return false
    }

    fun ensureCursorPosition() {
        val currentLine = activeLineResults.getOrNull(currentTappedLineIdx)
        if (currentTappedLineIdx == -1 || currentTappedCharIdxInLine == -1 || 
            currentLine == null || currentTappedCharIdxInLine >= currentLine.charBoxes.size) {
            for (i in activeLineResults.indices) {
                val line = activeLineResults[i]
                if (line != null && line.charBoxes.isNotEmpty()) {
                    currentTappedLineIdx = i
                    currentTappedCharIdxInLine = 0
                    currentTappedIdx = getGlobalIdx(i, 0)
                    break
                }
            }
        }
    }

    /**
     * True when the character at [lineIdx]/[charIdx] is the reversible blank placeholder
     * (#44 Feature 2). [lookup] returns null for a placeholder, so the tap path branches on
     * this and opens the alternatives panel instead of doing dictionary work.
     */
    fun isBlankAt(lineIdx: Int, charIdx: Int): Boolean =
        activeLineResults.getOrNull(lineIdx)?.text?.getOrNull(charIdx) == OcrEngine.GAP_CHAR

    /**
     * Anchor the tapped position on a blank without running a lookup. The alternatives state
     * then carries the placeholder (marked selected) plus the manual input entry, which is
     * how the ground-truth character gets typed in; filling it writes an ordinary override,
     * so it reverts like any other correction.
     */
    fun selectBlankPosition(lineIdx: Int, charIdx: Int) {
        currentTappedIdx = getGlobalIdx(lineIdx, charIdx)
        currentTappedLineIdx = lineIdx
        currentTappedCharIdxInLine = charIdx
    }

    suspend fun lookup(lineIdx: Int, charIdx: Int): Result? {
        val deinf = deinflector ?: return null
        val db = core ?: return null
        val line = activeLineResults.getOrNull(lineIdx) ?: return null
        // A placeholder has no definition. The tap path routes it to the
        // alternatives panel instead (see [isBlankAt] / [selectBlankPosition]).
        if (line.text.getOrNull(charIdx) == OcrEngine.GAP_CHAR) return null

        val globalIdx = getGlobalIdx(lineIdx, charIdx)
        currentTappedIdx = globalIdx
        currentTappedLineIdx = lineIdx
        currentTappedCharIdxInLine = charIdx
        val tappedBox = line.charBoxes.getOrNull(charIdx) ?: JpDictRect(0, 0, 0, 0)

        val endIdx = kotlin.math.min(globalIdx + LOOKUP_WINDOW, activeAllChars.size)
        if (globalIdx < 0 || endIdx <= globalIdx) return null
        val followingText = activeAllChars.subList(globalIdx, endIdx).joinToString("")

        lookupCache[followingText]?.let { cached ->
            currentWordLength = cached.maxLen
            return Result(cached.matches, cached.maxLen, tappedBox, followingText)
        }

        val outcome = db.lookupTermWithKanji(
            activeAllChars = activeAllChars.toList(),
            globalIdx = globalIdx,
            followingText = followingText,
            deinflector = deinf,
        )
        val matches = outcome?.entries.orEmpty()
        val maxLen = outcome?.maxLen ?: 0
        val result = ChainResult(matches, maxLen)
        lookupCache[followingText] = result
        currentWordLength = maxLen
        return Result(matches, maxLen, tappedBox, followingText)
    }

    /**
     * A tap-path result already in [lookupCache], without suspending or touching
     * the database. The caller uses this to publish a revisit on the spot.
     */
    fun cachedLookup(lineIdx: Int, charIdx: Int): Result? {
        if (deinflector == null || core == null) return null
        val line = activeLineResults.getOrNull(lineIdx) ?: return null
        if (line.text.getOrNull(charIdx) == OcrEngine.GAP_CHAR) return null

        val globalIdx = getGlobalIdx(lineIdx, charIdx)
        val endIdx = kotlin.math.min(globalIdx + LOOKUP_WINDOW, activeAllChars.size)
        if (globalIdx < 0 || endIdx <= globalIdx) return null
        val followingText = activeAllChars.subList(globalIdx, endIdx).joinToString("")
        val cached = lookupCache[followingText] ?: return null

        currentTappedIdx = globalIdx
        currentTappedLineIdx = lineIdx
        currentTappedCharIdxInLine = charIdx
        currentWordLength = cached.maxLen
        val tappedBox = line.charBoxes.getOrNull(charIdx) ?: JpDictRect(0, 0, 0, 0)
        return Result(cached.matches, cached.maxLen, tappedBox, followingText)
    }

    /** #89: manual JP→EN lookup through the shared core chain. */
    suspend fun lookupText(text: String): List<FormattedEntry> {
        val deinf = deinflector ?: return emptyList()
        val db = core ?: return emptyList()
        return db.lookupText(deinf, text)?.entries.orEmpty()
    }

    /** #108: manual Japanese-mode lookup (romaji/kana fallback in the core). */
    suspend fun lookupJapaneseText(text: String): List<FormattedEntry> {
        val deinf = deinflector ?: return emptyList()
        val db = core ?: return emptyList()
        return db.lookupJapaneseText(deinf, text)?.entries.orEmpty()
    }

    /** #108: manual EN→JP lookup through the shared gloss search. */
    suspend fun lookupDefinitionText(text: String): List<FormattedEntry> {
        val db = core ?: return emptyList()
        return db.lookupDefinitionText(text)
    }

    suspend fun searchDefinitions(query: String, limit: Int = 0): List<FormattedEntry> {
        val db = core ?: return emptyList()
        return db.searchDefinitions(query, limit)
    }

    data class Result(
        val matches: List<FormattedEntry>,
        val maxLen: Int,
        val tappedBox: JpDictRect,
        val cacheKey: String,
    )

    private data class ChainResult(
        val matches: List<FormattedEntry>,
        val maxLen: Int,
    )

    fun getNeighborUiState(): List<NeighborLine> {
        return activeLineResults.mapIndexed { lIdx, line ->
            if (line == null) NeighborLine(emptyList(), lIdx)
            else NeighborLine(
                line.text.mapIndexed { cIdx, char ->
                    NeighborChar(
                        char.toString(),
                        isSelected = (lIdx == currentTappedLineIdx && cIdx == currentTappedCharIdxInLine),
                        lIdx,
                        cIdx
                    )
                },
                lIdx
            )
        }
    }

    fun getAlternativesUiState(
        lineIdx: Int = currentTappedLineIdx,
        charIdx: Int = currentTappedCharIdxInLine,
    ): AlternativesUiState? {
        // Indices are parameters, not just the controller's own fields: the neighbour panel
        // opens the alternatives for a character it was handed, and without a lookup first
        // those fields are stale — which showed up as a completely blank list (#44).
        val line = activeLineResults.getOrNull(lineIdx) ?: return null
        val candidates = alternativeCharsFor(line, charIdx) ?: return null

        return AlternativesUiState(candidates, showManualInput = true)
    }

    /**
     * The popup list for one character (#44): the head's own top-15, plus — once the
     * component table has loaded — component neighbours and variant forms of that character.
     * Both the panel and keyboard navigation read this, so they can never disagree about what
     * the list contains. Unconditional: the setting this used to consult is gone.
     */
    private fun alternativeCharsFor(line: LineResult, cIdx: Int): List<AlternativeChar>? {
        val current = line.text.getOrNull(cIdx)
        // A blank is not a character to expand by components: its list is the placeholder
        // plus the evidence-ranked candidates, and it is checked *before* the alternatives
        // table because the table does have an entry for the placeholder — an earlier version
        // handled only the case where it did not, so the ranked candidates were unreachable
        // and the list came back as the dotted circle alone (#44).
        if (current == OcrEngine.GAP_CHAR) return gapCandidates(line, cIdx)
        val alts = line.alternatives.getOrNull(cIdx) ?: return null
        val head = alts.take(15).map { it.first }
        val suggestions = if (oovCandidates != null && current != null) {
            OovSuggestions.assemble(current, head, oovCandidates)
        } else {
            head.map { OovSuggestions.Suggestion(it, OovSuggestions.Source.HEAD) }
        }
        return suggestions.map {
            AlternativeChar(it.char, isSelected = it.char == current, source = it.source)
        }
    }

    /**
     * The blank's list: the placeholder itself (so the entry is selectable and carries the
     * manual IME) followed by the LM-ranked kanji the recogniser offered along this line.
     * Unconditional, like the component suggestions it shares its loading state with.
     */
    private fun gapCandidates(line: LineResult, cIdx: Int): List<AlternativeChar> {
        val out = mutableListOf(
            AlternativeChar(OcrEngine.GAP_CHAR, isSelected = true, source = OovSuggestions.Source.HEAD))
        val ranked = GapCandidates.generate(line.text, line.rawAlternatives, cIdx, charLm)
        // Evidence first, then the punctuation and kana a gap most often holds. A blank with
        // nothing to choose from is worse than a guess, so this list is never just the
        // placeholder; even the fallback is ordered by context when the model is loaded.
        val alternatives = ranked.ifEmpty { GapCandidates.fallback(line.text, cIdx, charLm) }
        alternatives.forEach { out.add(AlternativeChar(it, isSelected = false, source = OovSuggestions.Source.LM)) }
        return out
    }

    fun navigateAlternatives(keyCode: Int, isLandscape: Boolean): Char? {
        val diff = when (keyCode) {
            JpDictKeyEvent.KEYCODE_DPAD_DOWN -> if (isLandscape) 1 else 0
            JpDictKeyEvent.KEYCODE_DPAD_UP -> if (isLandscape) -1 else 0
            JpDictKeyEvent.KEYCODE_DPAD_RIGHT -> if (!isLandscape) 1 else 0
            JpDictKeyEvent.KEYCODE_DPAD_LEFT -> if (!isLandscape) -1 else 0
            else -> 0
        }
        if (diff == 0) return null

        val line = activeLineResults.getOrNull(currentTappedLineIdx) ?: return null
        val currentChar = line.text.getOrNull(currentTappedCharIdxInLine) ?: return null
        val candidates = alternativeCharsFor(line, currentTappedCharIdxInLine)?.map { it.char }
            ?: return null
        val currentIndex = candidates.indexOf(currentChar)

        if (currentIndex != -1) {
            val newIndex = (currentIndex + diff).coerceIn(0, candidates.size - 1)
            if (newIndex != currentIndex) {
                return candidates[newIndex]
            }
        }
        return null
    }

    /**
     * Component-derived suggestions (#44). The service loads the 266 KB component table off
     * the main thread and calls this once it lands; until then the panel shows the head's
     * own list, exactly as before. Unconditional since the setting was removed: the table's
     * arrival is the only thing that gates the suggestions.
     */
    fun installOovSuggestions(candidates: OovCandidates) {
        oovCandidates = candidates
    }

    /**
     * The character LM the blank's candidates are ranked with (#44). Loaded by the service
     * off the main thread like the component table; until it lands, and if the asset is
     * missing, a blank offers the placeholder and the manual IME and nothing else.
     */
    fun installCharLm(lm: CharLm?) {
        charLm = lm
    }

    fun getPanelDimensions(rootWidth: Int, rootHeight: Int): Pair<Float, Float> {
        val isLandscape = rootWidth > rootHeight
        val panelWidth = if (isLandscape) (rootWidth * 0.4f) else rootWidth.toFloat()
        val panelHeight = if (isLandscape) rootHeight.toFloat() else (rootHeight * 0.4f)
        return Pair(panelWidth, panelHeight)
    }

    /**
     * Top clearance (px) that keeps the dictionary content clear of the status
     * bar.
     *
     * The overlay windows lay out UNDER the system bars (`FLAG_LAYOUT_NO_LIMITS`
     * in ShareImageActivity, the accessibility overlay in the service), so
     * nothing insets for them automatically. The clearance is owed exactly
     * where the panel's top edge IS the screen's top edge, and [activeGravity]
     * says where the panel is hung:
     *
     *  - `TOP` — a portrait panel hung at the top;
     *  - `START` / `END` — a landscape side panel, which runs the full screen
     *    height and so always has its top edge at the top;
     *  - `BOTTOM` — a portrait panel near the navigation bar, nowhere near the
     *    status bar, so nothing is owed.
     *
     * The test is therefore on BOTTOM *not* being set rather than on equality:
     * a side gravity read back out of a laid-out view arrives as `START|LEFT`
     * / `END|RIGHT`, the round trip through `Gravity`, and must still count.
     * The caller spends it as content padding inside the scroll view (the
     * panel itself must keep its top edge at the screen's), so at rest the
     * first entry sits just below the bar and scrolling takes content up
     * beneath it. [statusBarPx] is the bar's runtime height, resolved by the
     * caller (the overlay already reads it for the #64 strip scrim).
     */
    fun dictionaryTopInset(activeGravity: Int, statusBarPx: Int): Int =
        if (activeGravity and JpDictGravity.BOTTOM == 0) statusBarPx else 0

    fun updateGravity(rootWidth: Int, rootHeight: Int, tappedBox: JpDictRect) {
        val isLandscape = rootWidth > rootHeight

        // Calculate screen center of the character, taking into account current scale and translation
        val screenCenterX = tappedBox.centerX() * currentScale + currentTransX
        val screenCenterY = tappedBox.centerY() * currentScale + currentTransY

        if (isLandscape) {
            lastLandscapeGravity = if (screenCenterX < rootWidth / 2f) {
                JpDictGravity.END
            } else {
                JpDictGravity.START
            }
        } else {
            lastPortraitGravity = if (screenCenterY < rootHeight / 2f) {
                JpDictGravity.BOTTOM
            } else {
                JpDictGravity.TOP
            }
        }
    }

    fun centerOnCharacter(lineIdx: Int, charIdx: Int, rootWidth: Int, rootHeight: Int): Boolean {
        val line = activeLineResults.getOrNull(lineIdx) ?: return false
        val charBox = line.charBoxes.getOrNull(charIdx) ?: return false
        
        var changed = false
        if (isControllerNavigation) {
            isControllerNavigation = false
            
            val visibleCenterX: Float
            val visibleCenterY: Float
            
            if (!isDictionaryVisible) {
                val left = charBox.left * currentScale + currentTransX
                val right = charBox.right * currentScale + currentTransX
                val top = charBox.top * currentScale + currentTransY
                val bottom = charBox.bottom * currentScale + currentTransY
                
                var nudgeX = 0f
                if (left < 0) nudgeX = -left
                else if (right > rootWidth) nudgeX = rootWidth.toFloat() - right
                
                var nudgeY = 0f
                if (top < 0) nudgeY = -top
                else if (bottom > rootHeight) nudgeY = rootHeight.toFloat() - bottom
                
                if (nudgeX != 0f || nudgeY != 0f) {
                    currentTransX += nudgeX
                    currentTransY += nudgeY
                    changed = true
                }
            } else {
                val (panelWidth, panelHeight) = getPanelDimensions(rootWidth, rootHeight)
                val isLandscape = rootWidth > rootHeight
                if (isLandscape) {
                    val isEnd = lastLandscapeGravity == JpDictGravity.END
                    visibleCenterX = if (isEnd) (rootWidth - panelWidth) / 2f else panelWidth + (rootWidth - panelWidth) / 2f
                    visibleCenterY = rootHeight / 2f
                } else {
                    val isBottom = lastPortraitGravity == JpDictGravity.BOTTOM
                    visibleCenterX = rootWidth / 2f
                    visibleCenterY = if (isBottom) (rootHeight - panelHeight) / 2f else panelHeight + (rootHeight - panelHeight) / 2f
                }
                
                currentTransX = visibleCenterX - charBox.centerX() * currentScale
                currentTransY = visibleCenterY - charBox.centerY() * currentScale
                changed = true
            }
        }
        return changed
    }

    fun isNearCharacter(screenX: Float, screenY: Float, marginDp: Float, density: Float): Boolean {
        val s = currentScale
        val ix = (screenX - currentTransX) / s
        val iy = (screenY - currentTransY) / s
        val m = (marginDp * density) / s
        
        return activeLineResults.filterNotNull().any { line ->
            line.charBoxes.any { b ->
                ix >= b.left - m && ix <= b.right + m && iy >= b.top - m && iy <= b.bottom + m
            }
        } || activeLineBoxes.any { b ->
            ix >= b.rect.left - m && ix <= b.rect.right + m && iy >= b.rect.top - m && iy <= b.rect.bottom + m
        }
    }

    fun resolveGamepadAction(keyCode: Int, layoutSwap: Boolean): GamepadAction {
        val mappedEnter = if (layoutSwap) JpDictKeyEvent.KEYCODE_BUTTON_B else JpDictKeyEvent.KEYCODE_BUTTON_A
        val mappedBack = if (layoutSwap) JpDictKeyEvent.KEYCODE_BUTTON_A else JpDictKeyEvent.KEYCODE_BUTTON_B

        return when (keyCode) {
            JpDictKeyEvent.KEYCODE_DPAD_LEFT -> GamepadAction.NAVIGATE_LEFT
            JpDictKeyEvent.KEYCODE_DPAD_RIGHT -> GamepadAction.NAVIGATE_RIGHT
            JpDictKeyEvent.KEYCODE_DPAD_UP -> GamepadAction.NAVIGATE_UP
            JpDictKeyEvent.KEYCODE_DPAD_DOWN -> GamepadAction.NAVIGATE_DOWN
            JpDictKeyEvent.KEYCODE_ENTER, JpDictKeyEvent.KEYCODE_DPAD_CENTER, mappedEnter -> GamepadAction.CONFIRM
            JpDictKeyEvent.KEYCODE_BACK, JpDictKeyEvent.KEYCODE_ESCAPE, mappedBack -> GamepadAction.BACK
            JpDictKeyEvent.KEYCODE_BUTTON_L1, JpDictKeyEvent.KEYCODE_BUTTON_L2 -> GamepadAction.SCROLL_UP
            JpDictKeyEvent.KEYCODE_BUTTON_R1, JpDictKeyEvent.KEYCODE_BUTTON_R2 -> GamepadAction.SCROLL_DOWN
            else -> GamepadAction.NONE
        }
    }

    fun isHandledKey(keyCode: Int): Boolean {
        // Simple check without considering layoutSwap as most keys are shared
        return resolveGamepadAction(keyCode, false) != GamepadAction.NONE || 
               resolveGamepadAction(keyCode, true) != GamepadAction.NONE
    }

    fun getRepeatInterval(rate: Int): Long = (1000L / rate.toLong()).coerceAtLeast(16L)

    fun updateHighlightCoords(lineIdx: Int, charIdx: Int, wordLength: Int) {
        lastHighlightedCoords.clear()
        lastHighlightedCoords.add(Pair(lineIdx, charIdx))
        for (i in 1 until wordLength) {
            val targetGlobalIdx = getGlobalIdx(lineIdx, charIdx) + i
            getCoordsFromGlobalIdx(targetGlobalIdx)?.let { lastHighlightedCoords.add(it) }
        }
    }

}
