package com.holopengin.instantjpdict

/**
 * One frame of the Rune overlay's model. Gson serializes this straight into the Rust
 * `UiState`; keep the field names in step with `rune_overlay/src/lib.rs`.
 */
internal data class RuneUiState(
    val generation: Long,
    val status: String,
    val progress: Float,
    val loading: Boolean,
    val density: Float,
    val statusBarHeight: Float,
    val imageWidth: Int,
    val imageHeight: Int,
    val lines: List<RuneLine>,
    val selection: RuneSelection?,
    val lookup: RuneLookup?,
    val alternatives: RuneAlternatives?,
    val neighbors: RuneNeighbors?,
    val toast: String?,
    val panel: String?,
    val showBack: Boolean = false,
    val showDiff: Boolean = false,
)

internal data class RuneLine(
    val index: Int,
    val text: String,
    val chars: List<String>,
    val boxes: List<FloatArray>,
    val tilt: Float,
    val vertical: Boolean,
    val screenText: Boolean,
    val glyphScale: Float,
    val charScales: FloatArray,
    val halfWidth: BooleanArray,
)

internal data class RuneSelection(
    val line: Int,
    val char: Int,
    val length: Int,
)

internal data class RuneLookup(
    val line: Int,
    val char: Int,
    val word: String,
    val entries: List<RuneEntry>,
)

internal data class RuneEntry(
    val term: String,
    val dictionary: String?,
    val deinflection: String?,
    val bookmarkKey: String?,
    val groups: List<RuneReadingGroup>,
)

internal data class RuneReadingGroup(
    val reading: String,
    val tags: List<String>,
    val senses: List<String>,
    val examples: List<String>,
)

internal data class RuneAlternatives(
    val line: Int,
    val char: Int,
    val manual: Boolean,
    val candidates: List<RuneCandidate>,
)

internal data class RuneCandidate(
    val char: String,
    val selected: Boolean,
    val source: String,
)

internal data class RuneNeighbors(
    val lines: List<RuneNeighborLine>,
    val selectedLine: Int,
    val selectedChar: Int,
)

internal data class RuneNeighborLine(
    val line: Int,
    val chars: List<String>,
)
