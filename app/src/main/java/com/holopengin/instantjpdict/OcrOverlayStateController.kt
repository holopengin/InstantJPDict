package com.holopengin.instantjpdict

import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.holopengin.instantjpdict.data.CoreDatabase
import com.holopengin.instantjpdict.util.BookmarkCandidate
import com.holopengin.instantjpdict.util.CharLm
import com.holopengin.instantjpdict.util.Deinflector
import com.holopengin.instantjpdict.util.DeinflectionChain
import com.holopengin.instantjpdict.util.KanjiVariants
import com.holopengin.instantjpdict.util.OovCandidates
import com.holopengin.instantjpdict.util.OovSuggestions
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uniffi.nav_graph_core.AlternativeCandidateRecord
import uniffi.nav_graph_core.AppSettingsRecord
import uniffi.nav_graph_core.BoundingBox
import uniffi.nav_graph_core.BookmarkCandidateRecord
import uniffi.nav_graph_core.CopyTargetRecord
import uniffi.nav_graph_core.CursorRecord
import uniffi.nav_graph_core.GapCell
import uniffi.nav_graph_core.GapOverride
import uniffi.nav_graph_core.LookupOutcomeRecord
import uniffi.nav_graph_core.OverlayEffect
import uniffi.nav_graph_core.OverlayGamepadAction
import uniffi.nav_graph_core.OverlayLineRecord
import uniffi.nav_graph_core.OverlaySessionHandle
import uniffi.nav_graph_core.RefitRecord
import uniffi.nav_graph_core.RotatedGeometryPoint
import uniffi.nav_graph_core.RotatedGeometryQuad
import uniffi.nav_graph_core.SuggestionSource
import uniffi.nav_graph_core.copyConfirmation
import uniffi.nav_graph_core.gamepadAlternativesDelta
import uniffi.nav_graph_core.gamepadIsHandledKey
import uniffi.nav_graph_core.gamepadNavigateDirection
import uniffi.nav_graph_core.gamepadRepeatIntervalMs
import uniffi.nav_graph_core.gamepadResolveAction
import uniffi.nav_graph_core.gamepadSettingsRepeatIntervalMs
import uniffi.nav_graph_core.manualLookupInputScope
import uniffi.nav_graph_core.overlayCopyTargetEffects

data class LineResult(
    var text: String,
    val charBoxes: List<JpDictRect>,
    val alternatives: List<MutableList<Pair<Char, Float>>>,
    val isVertical: Boolean = false,
    val overrides: MutableMap<Int, Pair<Char, Float>> = mutableMapOf(),
    val rawAlternatives: List<List<Pair<Char, Float>>> = emptyList(),
    val seqLenTotal: Int = 0,
    val cropW: Int = 0,
    val cropH: Int = 0,
    val cropX: Int = 0,
    val cropY: Int = 0,
    val charCols: FloatArray = floatArrayOf(),
    val quad: JpDictQuad? = null,
    val fromScreenText: Boolean = false,
    val glyphScale: Float = 1f,
    val charScales: FloatArray? = null,
) {
    val tiltDeg: Float get() = quad?.tiltDeg ?: 0f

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
        val parts: List<List<DefinitionNode>> = emptyList(),
    ) : DefinitionNode()
    data class ListBlock(val items: List<List<DefinitionNode>>, val type: String?) : DefinitionNode()
    data class Table(val rows: List<List<List<DefinitionNode>>>) : DefinitionNode()
    data class Group(val nodes: List<DefinitionNode>, val isInline: Boolean) : DefinitionNode()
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
    val header: List<DefinitionNode> = emptyList(),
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
    val pitchPositions: List<Int> = emptyList(),
    val renderSenses: Boolean = true
)

data class FormattedEntry(
    val term: String,
    val readingGroups: List<FormattedReadingGroup>,
    val deinflection: DeinflectionChain? = null,
    val dictionaryName: String? = null,
    val bookmark: BookmarkCandidate? = null,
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

/**
 * Host-side seam between [OcrOverlayStateController] and the Android host
 * (accessibility service or share activity). The shared [OverlaySessionHandle]
 * emits effects; the host performs the platform work (clipboard, bookmark DB,
 * close overlay, preview crop, copy menu).
 */
interface OverlayEffectHost {
    fun clipboard(value: String, label: String)
    suspend fun persistBookmark(candidate: BookmarkCandidateRecord): Boolean
    fun closeOverlay()
    fun requestPreview(line: Int, char: Int) {}
    fun showCopyMenu(targets: List<CopyTargetRecord>) {}
}

/**
 * Thin Android host adapter over the shared Rust `OverlaySessionHandle`
 * (`jpdict_core::overlay_session::OverlaySession`).
 *
 * All state-machine logic — lines/overrides, cursor/selection, panel routing,
 * LRU(24) window lookup cache, two-phase lookup, alternatives/OOV/variants/gap,
 * lazy nav graph, gravity, refit, copy targets, bookmarks and snapshot JSON —
 * lives in the shared core. This class only:
 *   - maps Kotlin page models to/from the UniFFI records,
 *   - runs the host-side lookup worker against [CoreDatabase] on IO,
 *   - performs effects through [OverlayEffectHost],
 *   - patches host settings (screenshot alpha, double-tap pref) into the JSON,
 *   - keeps the manual-lookup convenience used by RuneManualModel.
 */
class OcrOverlayStateController {
    private var sessionHandle: OverlaySessionHandle = OverlaySessionHandle(0, 0, 0f, 0f)
    val session: OverlaySessionHandle get() = sessionHandle

    private var deinflectorField: Deinflector? = null
    var deinflector: Deinflector?
        get() = deinflectorField
        set(value) {
            deinflectorField = value
            sessionHandle.installDeinflector(value?.inner)
        }

    var core: CoreDatabase? = null

    private var oovCandidates: OovCandidates? = null
    private var charLm: CharLm? = null

    var effectHost: OverlayEffectHost? = null
    var onStateChanged: (() -> Unit)? = null
    var scope: CoroutineScope? = null

    private var lookupJob: Job? = null
    private var toastJob: Job? = null
    private var toastText: String? = null
    private var overlayScreenshotAlpha: Float = 0.86f
    private var doubleTapZoom: Boolean = false
    private val cameraResetCounter = AtomicLong(0)

    fun bindScope(scope: CoroutineScope) {
        this.scope = scope
    }

    // ── Session lifecycle / configuration ──────────────────────────────────

    private fun installTables() {
        sessionHandle.installDeinflector(deinflectorField?.inner)
        sessionHandle.installOovCandidates(oovCandidates?.inner)
        sessionHandle.installCharLm(charLm?.inner)
        sessionHandle.installKanjiVariants(
            runCatching { KanjiVariants.installed.inner }.getOrNull(),
        )
    }

    /** Drop the previous page/session state (a fresh capture or share image). */
    fun resetForPage(imgW: Int, imgH: Int, windowW: Float, windowH: Float) {
        lookupJob?.cancel()
        lookupJob = null
        toastJob?.cancel()
        toastJob = null
        toastText = null
        sessionHandle = OverlaySessionHandle(imgW, imgH, windowW, windowH)
        installTables()
        cameraResetCounter.incrementAndGet()
    }

    fun resetState() {
        lookupJob?.cancel()
        lookupJob = null
        sessionHandle.setImageSize(0, 0)
        sessionHandle.setLines(emptyList(), emptyList())
    }

    fun configure(
        density: Float,
        statusBarHeight: Float,
        face: String,
        showPitch: Boolean,
        showDiff: Boolean,
        showBack: Boolean,
        overlayScreenshotAlpha: Float,
        doubleTapZoom: Boolean,
    ) {
        this.overlayScreenshotAlpha = overlayScreenshotAlpha.coerceIn(0f, 1f)
        this.doubleTapZoom = doubleTapZoom
        sessionHandle.setDensity(density.coerceAtLeast(0.1f))
        sessionHandle.setStatusBarHeight(statusBarHeight.coerceAtLeast(0f))
        sessionHandle.setFace(face)
        sessionHandle.setShowPitch(showPitch)
        sessionHandle.setShowDiff(showDiff)
        sessionHandle.setShowBack(showBack)
    }

    fun configureFromSettings(
        settings: AppSettingsRecord,
        density: Float,
        statusBarHeight: Float,
        showBack: Boolean,
    ) {
        configure(
            density = density,
            statusBarHeight = statusBarHeight,
            face = settings.overlayFont,
            showPitch = settings.pitchAccent,
            showDiff = settings.showOverlayDiffButton,
            showBack = showBack,
            overlayScreenshotAlpha = settings.overlayScreenshotAlpha,
            doubleTapZoom = settings.doubleTapZoom,
        )
    }

    fun setStatus(status: String, progress: Float? = null, loading: Boolean = false) {
        sessionHandle.setStatus(status, progress, loading)
        notifyChanged()
    }

    fun setProgress(progress: Float?) = sessionHandle.setProgress(progress)

    fun setLoading(loading: Boolean) = sessionHandle.setLoading(loading)

    fun setToast(toast: String?) {
        toastText = toast
        sessionHandle.setToast(toast)
    }

    fun bumpCameraReset() {
        cameraResetCounter.incrementAndGet()
    }

    /**
     * The session snapshot JSON (rich `FormattedEntry` nodes, full geometry)
     * with the host-owned settings the shared snapshot does not carry (the
     * screenshot opacity from `AppSettings`, the double-tap preference and the
     * camera-reset generation for container refits).
     */
    fun snapshotJson(): String {
        val value = JsonParser.parseString(sessionHandle.viewSnapshotJson()).asJsonObject
        value.addProperty("overlayScreenshotAlpha", overlayScreenshotAlpha)
        value.addProperty("doubleTapZoom", doubleTapZoom)
        value.addProperty("cameraReset", cameraResetCounter.get())
        return value.toString()
    }

    // ── Candidate tables ───────────────────────────────────────────────────

    fun installOovSuggestions(candidates: OovCandidates) {
        oovCandidates = candidates
        sessionHandle.installOovCandidates(candidates.inner)
    }

    fun installCharLm(lm: CharLm?) {
        charLm = lm
        sessionHandle.installCharLm(lm?.inner)
    }

    fun installKanjiVariants(table: KanjiVariants.Table) {
        sessionHandle.installKanjiVariants(table.inner)
    }

    // ── Page install ───────────────────────────────────────────────────────

    private fun JpDictRect.toBoundingBox(): BoundingBox =
        BoundingBox(left, top, width(), height())

    private fun JpDictQuad.toRustQuad(): RotatedGeometryQuad = RotatedGeometryQuad(
        c0 = RotatedGeometryPoint(c0.x, c0.y),
        c1 = RotatedGeometryPoint(c1.x, c1.y),
        c2 = RotatedGeometryPoint(c2.x, c2.y),
        c3 = RotatedGeometryPoint(c3.x, c3.y),
    )

    private fun emptyLine(): LineResult = LineResult(
        text = "",
        charBoxes = emptyList(),
        alternatives = emptyList(),
    )

    private fun LineResult.toRecord(): OverlayLineRecord = OverlayLineRecord(
        text = text,
        charBoxes = charBoxes.map { it.toBoundingBox() },
        alternatives = alternatives.map { row ->
            row.map { (ch, score) -> GapCell(ch.code, score) }
        },
        rawAlternatives = rawAlternatives.map { row ->
            row.map { (ch, score) -> GapCell(ch.code, score) }
        },
        sampleTxt = null,
        isVertical = isVertical,
        chunkBoxes = emptyList(),
        charCols = charCols.toList(),
        overrides = overrides.map { (idx, pair) ->
            GapOverride(idx, pair.first.code, pair.second)
        },
        cropW = cropW,
        cropH = cropH,
        cropX = cropX,
        cropY = cropY,
        seqLenTotal = seqLenTotal,
        quad = quad?.toRustQuad(),
        fromScreenText = fromScreenText,
        glyphScale = glyphScale,
        charScales = charScales?.toList(),
    )

    /**
     * Install a complete page. `lines` is indexed by page-box position; a null
     * slot (a detector box with no result of its own, e.g. a node-paid secondary
     * row) becomes an empty placeholder line so snapshot line indices stay
     * aligned with the page box indices.
     */
    fun installPage(boxes: List<LineBox>, lines: List<LineResult?>) {
        val records = lines.map { (it ?: emptyLine()).toRecord() }
        sessionHandle.setLines(records, boxes.map { it.rect.toBoundingBox() })
    }

    fun activeCharCount(): Int = sessionHandle.activeChars().size

    // ── Lookup worker / effects ────────────────────────────────────────────

    private fun notifyChanged() {
        onStateChanged?.invoke()
    }

    fun dispatch(effects: List<OverlayEffect>) {
        for (effect in effects) {
            when (effect) {
                is OverlayEffect.CloseOverlay -> effectHost?.closeOverlay()
                is OverlayEffect.RequestLookup -> startLookup(effect)
                is OverlayEffect.RequestPreview ->
                    effectHost?.requestPreview(effect.lineIdx, effect.charIdx)
                is OverlayEffect.Clipboard ->
                    effectHost?.clipboard(effect.value, effect.label)
                is OverlayEffect.Toast -> showToast(effect.text, notify = false)
                is OverlayEffect.PersistBookmark -> persistBookmark(effect)
            }
        }
        notifyChanged()
    }

    private fun startLookup(effect: OverlayEffect.RequestLookup) {
        lookupJob?.cancel()
        val deinf = deinflectorField
        val db = core
        val activeScope = scope
        val activeChars = sessionHandle.activeChars()
        if (deinf == null || db == null || activeScope == null) {
            lookupJob = null
            sessionHandle.lookupFailed(
                effect.lineIdx,
                effect.charIdx,
                effect.token,
            )
            return
        }
        lookupJob = activeScope.launch {
            delay(LOOKUP_SETTLE_MS)
            val outcome = try {
                withContext(Dispatchers.IO) {
                    db.handle.lookupForSession(
                        activeChars,
                        effect.globalIdx,
                        effect.window,
                        deinf.inner,
                    )
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.e(TAG, "session lookup failed", t)
                null
            }
            if (outcome != null) {
                dispatch(
                    sessionHandle.applyLookup(
                        effect.lineIdx,
                        effect.charIdx,
                        effect.token,
                        outcome,
                    )
                )
            } else {
                dispatch(
                    sessionHandle.lookupFailed(
                        effect.lineIdx,
                        effect.charIdx,
                        effect.token,
                    )
                )
            }
        }
    }

    private fun persistBookmark(effect: OverlayEffect.PersistBookmark) {
        val activeScope = scope
        if (activeScope == null) {
            sessionHandle.invalidateLookupCache()
            return
        }
        activeScope.launch {
            val saved = try {
                effectHost?.persistBookmark(effect.candidate) ?: false
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.e(TAG, "bookmark persist failed", t)
                false
            }
            if (saved != effect.saved) {
                Log.w(TAG, "bookmark persist returned $saved, session expected ${effect.saved}")
            }
            sessionHandle.invalidateLookupCache()
            notifyChanged()
        }
    }

    private fun showToast(text: String, notify: Boolean) {
        toastText = text
        sessionHandle.setToast(text)
        toastJob?.cancel()
        val activeScope = scope
        if (activeScope != null) {
            toastJob = activeScope.launch {
                delay(TOAST_MS)
                if (toastText == text) {
                    toastText = null
                    sessionHandle.setToast(null)
                    notifyChanged()
                }
            }
        }
        if (notify) notifyChanged()
    }

    // ── Actions from the Rune view ─────────────────────────────────────────

    fun handleAction(action: JSONObject) {
        Log.d(TAG, "rune action: $action")
        when (action.optString("action")) {
            "lookup" -> dispatch(
                sessionHandle.tapGlyph(action.optInt("line"), action.optInt("char"))
            )
            "close" -> dispatch(sessionHandle.closeLayer())
            "tapAway" -> dispatch(sessionHandle.tapOutside())
            "closePanel" -> dispatch(sessionHandle.closePanel())
            "alternatives" -> dispatch(
                sessionHandle.openAlternatives(action.optInt("line"), action.optInt("char"))
            )
            "openManual" -> dispatch(sessionHandle.openManual())
            "candidate" -> {
                val raw = action.optString("candidate")
                if (raw.isNotEmpty()) {
                    dispatch(sessionHandle.selectAlternative(raw.codePointAt(0)))
                }
            }
            "manual" -> {
                val raw = action.optString("text")
                if (raw.isNotEmpty()) {
                    dispatch(
                        sessionHandle.updateCharacter(
                            action.optInt("line"),
                            action.optInt("char"),
                            raw.codePointAt(0),
                        )
                    )
                }
            }
            "bookmark" -> dispatch(
                sessionHandle.toggleBookmarkEffects(action.optString("term"))
            )
            "copy" -> {
                val text = action.optString("text")
                if (text.isNotEmpty()) {
                    val label = action.optString("label").ifBlank { "InstantJPDict" }
                    effectHost?.clipboard(text, label)
                    showToast(copyConfirmation(text), notify = true)
                }
            }
            "copyMenu" -> {
                val line = action.optInt("line")
                val char = action.optInt("char")
                val targets = sessionHandle.neighbourCopyMenu(line, char)
                    .ifEmpty { sessionHandle.copyTargets(line, char) }
                if (targets.isNotEmpty()) effectHost?.showCopyMenu(targets)
            }
            "debug" -> Log.e(TAG, "rune debug: ${action.optString("error")}")
            else -> Log.d(TAG, "rune action ignored: ${action.optString("action")}")
        }
    }

    fun applyCopyTarget(target: CopyTargetRecord) {
        dispatch(overlayCopyTargetEffects(target))
    }

    // ── Direct session transitions (gamepad, tests, hosts) ─────────────────

    fun tapGlyph(line: Int, char: Int) =
        dispatch(sessionHandle.tapGlyph(line, char))

    fun openAlternatives(line: Int, char: Int) =
        dispatch(sessionHandle.openAlternatives(line, char))

    fun closeLayer() = dispatch(sessionHandle.closeLayer())

    fun updateCharacter(line: Int, char: Int, ch: Char) =
        dispatch(sessionHandle.updateCharacter(line, char, ch.code))

    fun selectAlternative(ch: Char) =
        dispatch(sessionHandle.selectAlternative(ch.code))

    fun navigateAlternativesApply(action: OverlayGamepadAction, landscape: Boolean) =
        dispatch(sessionHandle.navigateAlternativesApply(action, landscape))

    fun navigate(action: OverlayGamepadAction): Boolean = sessionHandle.navigate(action)

    fun ensureCursorPosition() = sessionHandle.ensureCursorPosition()

    fun currentCursor(): CursorRecord? = sessionHandle.currentCursor()

    fun isBlankAt(line: Int, char: Int): Boolean = sessionHandle.isBlankAt(line, char)

    fun panelName(): String? {
        val snapshot = JsonParser.parseString(sessionHandle.viewSnapshotJson()).asJsonObject
        val panel = snapshot.get("panel") ?: return null
        return if (panel.isJsonNull) null else panel.asString
    }

    /** Current alternatives panel anchor `(line, char)`, or null when closed. */
    fun alternativesAnchor(): Pair<Int, Int>? {
        val snapshot = JsonParser.parseString(sessionHandle.viewSnapshotJson()).asJsonObject
        val alternatives = snapshot.get("alternatives")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return null
        val line = alternatives.get("line")?.asInt ?: return null
        val ch = alternatives.get("char")?.asInt ?: return null
        return line to ch
    }

    fun alternativesUiState(line: Int?, char: Int?): AlternativesUiState? {
        val ui = sessionHandle.alternativesUiState(line, char) ?: return null
        return AlternativesUiState(
            candidates = ui.candidates.map { candidate ->
                AlternativeChar(
                    char = Char(candidate.ch),
                    isSelected = candidate.isSelected,
                    source = convertSource(candidate.source),
                )
            },
            showManualInput = ui.showManualInput,
        )
    }

    fun neighborUiState(): List<NeighborLine> =
        sessionHandle.neighborUiState().map { line ->
            NeighborLine(
                chars = line.chars.map { ch ->
                    NeighborChar(
                        text = ch.text,
                        isSelected = ch.isSelected,
                        lineIdx = ch.lineIdx,
                        charIdx = ch.charIdx,
                    )
                },
                lineIdx = line.lineIdx,
            )
        }

    private fun convertSource(source: SuggestionSource): OovSuggestions.Source = when (source) {
        SuggestionSource.HEAD -> OovSuggestions.Source.HEAD
        SuggestionSource.COMPONENTS -> OovSuggestions.Source.COMPONENTS
        SuggestionSource.VARIANT -> OovSuggestions.Source.VARIANT
        SuggestionSource.LM -> OovSuggestions.Source.LM
    }

    fun copyTargets(line: Int, char: Int): List<CopyTargetRecord> =
        sessionHandle.copyTargets(line, char)

    fun neighbourCopyMenu(line: Int, char: Int): List<CopyTargetRecord> =
        sessionHandle.neighbourCopyMenu(line, char)

    fun toggleBookmarkEffects(termOrKey: String) =
        dispatch(sessionHandle.toggleBookmarkEffects(termOrKey))

    fun navigateAlternatives(action: OverlayGamepadAction, landscape: Boolean): Char? =
        sessionHandle.navigateAlternatives(action, landscape)?.let { Char(it) }

    fun resolveGamepadAction(keyName: String, layoutSwap: Boolean): OverlayGamepadAction? =
        gamepadResolveAction(keyName, layoutSwap)

    fun isHandledKey(keyName: String): Boolean = gamepadIsHandledKey(keyName)

    fun navigateDirection(action: OverlayGamepadAction): Int? =
        gamepadNavigateDirection(action)

    fun alternativesDelta(action: OverlayGamepadAction, landscape: Boolean): Int =
        gamepadAlternativesDelta(action, landscape)

    fun repeatIntervalMs(rateHz: Int): Long = gamepadRepeatIntervalMs(rateHz)

    fun settingsRepeatIntervalMs(settings: AppSettingsRecord): Long =
        gamepadSettingsRepeatIntervalMs(settings.gamepad)

    // ── Geometry / refit ───────────────────────────────────────────────────

    fun refitBoxes(
        refit: ImageShareFit.Refit,
        imageWidth: Int,
        imageHeight: Int,
        windowWidth: Float,
        windowHeight: Float,
    ) {
        val panelBefore = panelName()
        val lookupAnchor = sessionHandle.currentCursor()?.let { it.lineIdx to it.charIdx }
        val altAnchor = if (panelBefore == "alternatives") alternativesAnchor() else null
        sessionHandle.setImageSize(imageWidth, imageHeight)
        sessionHandle.setWindow(windowWidth, windowHeight)
        val effects = sessionHandle.refit(
            RefitRecord(
                scaleX = refit.scaleX,
                scaleY = refit.scaleY,
                offsetX = refit.offsetX,
                offsetY = refit.offsetY,
            )
        ).toMutableList()
        // The shared refit resets the panel/selection (old contract); a device
        // turn with the panel open re-opens it at the same anchor from the
        // retained lookup cache so the lookup survives the re-fit.
        if (!refit.isIdentity) {
            when (panelBefore) {
                "alternatives" -> altAnchor?.let { (line, char) ->
                    effects += sessionHandle.openAlternatives(line, char)
                }
                "lookup" -> lookupAnchor?.let { (line, char) ->
                    effects += sessionHandle.tapGlyph(line, char)
                }
            }
        }
        bumpCameraReset()
        dispatch(effects)
    }

    fun updateGravity(rootWidth: Int, rootHeight: Int, tappedBox: JpDictRect): Int {
        sessionHandle.setWindow(rootWidth.toFloat(), rootHeight.toFloat())
        val gravity = sessionHandle.updateGravity(
            BoundingBox(tappedBox.left, tappedBox.top, tappedBox.width(), tappedBox.height()),
            uniffi.nav_graph_core.CameraRecord(1f, 0f, 0f),
        )
        return when (gravity) {
            uniffi.nav_graph_core.OverlayGravity.START -> JpDictGravity.START
            uniffi.nav_graph_core.OverlayGravity.END -> JpDictGravity.END
            uniffi.nav_graph_core.OverlayGravity.TOP -> JpDictGravity.TOP
            uniffi.nav_graph_core.OverlayGravity.BOTTOM -> JpDictGravity.BOTTOM
        }
    }

    fun activeGravity(rootWidth: Int, rootHeight: Int): Int {
        sessionHandle.setWindow(rootWidth.toFloat(), rootHeight.toFloat())
        return when (sessionHandle.activeGravity()) {
            uniffi.nav_graph_core.OverlayGravity.START -> JpDictGravity.START
            uniffi.nav_graph_core.OverlayGravity.END -> JpDictGravity.END
            uniffi.nav_graph_core.OverlayGravity.TOP -> JpDictGravity.TOP
            uniffi.nav_graph_core.OverlayGravity.BOTTOM -> JpDictGravity.BOTTOM
        }
    }

    fun dictionaryTopInset(activeGravity: Int, statusBarPx: Int): Int =
        if (activeGravity and JpDictGravity.BOTTOM == 0) statusBarPx else 0

    /**
     * Reconstruct the geometry of one installed line from the shared snapshot,
     * for [CharPreviewCrop] (preview crops use the current refitted boxes/quads).
     */
    fun previewLine(lineIdx: Int): LineResult? {
        return try {
            val root = JsonParser.parseString(sessionHandle.viewSnapshotJson()).asJsonObject
            val lines = root.getAsJsonArray("lines") ?: return null
            val line = lines.firstOrNull {
                val obj = it as? JsonObject ?: return@firstOrNull false
                obj.get("index")?.asInt == lineIdx
            }?.asJsonObject ?: return null
            val text = line.get("text")?.asString ?: ""
            val charBoxes = line.getAsJsonArray("charBoxes")?.mapNotNull { el ->
                val box = el as? JsonObject ?: return@mapNotNull null
                val x = box.get("x")?.asInt ?: 0
                val y = box.get("y")?.asInt ?: 0
                val w = box.get("w")?.asInt ?: 0
                val h = box.get("h")?.asInt ?: 0
                JpDictRect(x, y, x + w, y + h)
            }.orEmpty()
            val quad = line.get("quad")?.takeIf { it.isJsonObject }?.asJsonObject?.let { q ->
                val cx = q.get("cx")?.asFloat ?: 0f
                val cy = q.get("cy")?.asFloat ?: 0f
                val w = q.get("w")?.asFloat ?: 0f
                val h = q.get("h")?.asFloat ?: 0f
                val angle = q.get("angle")?.asFloat ?: 0f
                val xaX = kotlin.math.cos(angle)
                val xaY = kotlin.math.sin(angle)
                val yaX = -xaY
                val yaY = xaX
                val ox = cx - w / 2f * xaX - h / 2f * yaX
                val oy = cy - w / 2f * xaY - h / 2f * yaY
                JpDictQuad(
                    c0 = QuadPoint(ox, oy),
                    c1 = QuadPoint(ox + w * xaX, oy + w * xaY),
                    c2 = QuadPoint(ox + w * xaX + h * yaX, oy + w * xaY + h * yaY),
                    c3 = QuadPoint(ox + h * yaX, oy + h * yaY),
                )
            }
            val charScales = line.getAsJsonArray("charScales")?.takeIf { it.size() > 0 }?.map {
                it.asFloat
            }?.toFloatArray()
            LineResult(
                text = text,
                charBoxes = charBoxes,
                alternatives = emptyList(),
                isVertical = line.get("vertical")?.asBoolean ?: false,
                quad = quad,
                fromScreenText = line.get("screenText")?.asBoolean ?: false,
                glyphScale = line.get("glyphScale")?.asFloat ?: 1f,
                charScales = charScales,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "preview line decode failed", t)
            null
        }
    }

    // ── Manual lookup APIs (RuneManualModel) ──────────────────────────────

    suspend fun lookupText(text: String): List<FormattedEntry> {
        val deinf = deinflectorField ?: return emptyList()
        val db = core ?: return emptyList()
        return db.lookupText(deinf, text)?.entries.orEmpty()
    }

    suspend fun lookupJapaneseText(text: String): List<FormattedEntry> {
        val deinf = deinflectorField ?: return emptyList()
        val db = core ?: return emptyList()
        return db.lookupJapaneseText(deinf, text)?.entries.orEmpty()
    }

    suspend fun lookupDefinitionText(text: String): List<FormattedEntry> {
        val db = core ?: return emptyList()
        return db.lookupDefinitionText(text)
    }

    suspend fun searchDefinitions(query: String, limit: Int = 0): List<FormattedEntry> {
        val db = core ?: return emptyList()
        return db.searchDefinitions(query, limit)
    }

    /**
     * Synchronous-style tap lookup kept for host tests / legacy callers: uses
     * the shared two-phase session lookup and the shared DB handle.
     */
    suspend fun lookup(lineIdx: Int, charIdx: Int): Result? {
        val deinf = deinflectorField ?: return null
        val db = core ?: return null
        val plan = sessionHandle.prepareLookup(lineIdx, charIdx) ?: return null
        val outcome = plan.cached ?: withContext(Dispatchers.IO) {
            db.handle.lookupForSession(
                plan.activeAllChars,
                plan.globalIdx,
                plan.window,
                deinf.inner,
            )
        }
        if (outcome == null) {
            sessionHandle.lookupFailed(lineIdx, charIdx, plan.token)
            val box = previewLine(lineIdx)?.charBoxes?.getOrNull(charIdx) ?: JpDictRect(0, 0, 0, 0)
            return Result(emptyList(), 0, box, plan.window)
        }
        if (plan.cached == null) {
            sessionHandle.applyLookup(lineIdx, charIdx, plan.token, outcome)
        }
        val matches = FormattedEntryJson.decodeEntries(outcome.matchesJson)
        val box = previewLine(lineIdx)?.charBoxes?.getOrNull(charIdx) ?: JpDictRect(0, 0, 0, 0)
        return Result(matches, outcome.maxLen.toInt(), box, plan.window)
    }

    data class Result(
        val matches: List<FormattedEntry>,
        val maxLen: Int,
        val tappedBox: JpDictRect,
        val cacheKey: String,
    )

    companion object {
        private const val TAG = "OcrOverlayStateController"
        const val MAX_NAV_BOXES = 20000
        const val LOOKUP_WINDOW = 20
        private const val LOOKUP_SETTLE_MS = 200L
        private const val TOAST_MS = 2100L
        private val EMPTY_CAMERA = uniffi.nav_graph_core.CameraRecord(1f, 0f, 0f)

        fun inputScope(text: String): String = manualLookupInputScope(text)
    }
}
