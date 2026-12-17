package com.holopengin.instantjpdict

import uniffi.nav_graph_core.BoundingBox
import uniffi.nav_graph_core.ScreenTextLineRangeRecord
import uniffi.nav_graph_core.ScreenTextMeasurer
import uniffi.nav_graph_core.ScreenTextNodeRecord
import uniffi.nav_graph_core.screenTextCharBoxesAt
import uniffi.nav_graph_core.screenTextFits
import uniffi.nav_graph_core.screenTextInkHeightFit
import uniffi.nav_graph_core.screenTextIsFullWidth
import uniffi.nav_graph_core.screenTextMeasuredScale
import uniffi.nav_graph_core.screenTextOverlapShare
import uniffi.nav_graph_core.screenTextPlan
import uniffi.nav_graph_core.screenTextTextRows
import uniffi.nav_graph_core.screenTextVisiblePrefix
import uniffi.nav_graph_core.screenTextVisualRows
import uniffi.nav_graph_core.screenTextWellFormed

data class ScreenTextNode(
    val text: String,
    val rect: JpDictRect,
)

data class ScreenTextRouting(
    val nodePaid: Map<Int, Int>,
    val recovered: List<Int>,
    val recognise: List<Int>,
)

/** Shared-core bridge for the Android [ScreenTextMeasurer] callback. */
internal class ClosureScreenTextMeasurer(
    private val advanceOf: (Char) -> Float,
    private val inkHeightOf: ((String) -> Float)? = null,
) : ScreenTextMeasurer {
    override fun advanceOf(ch: Int): Float = advanceOf(Char(ch))
    override fun inkHeightOf(text: String): Float = inkHeightOf?.invoke(text) ?: 0f
}

internal fun JpDictRect.toBoundingBox(): BoundingBox =
    BoundingBox(left, top, width(), height())

internal fun BoundingBox.toJpDictRect(): JpDictRect =
    JpDictRect(x, y, x + w, y + h)

internal fun IntRange?.toScreenTextRangeRecord(): ScreenTextLineRangeRecord? =
    this?.let { ScreenTextLineRangeRecord(it.first.toLong(), (it.last + 1).toLong()) }

/**
 * Thin facade over the shared `jpdict_core::screen_text` pure layout, exposed
 * through the UniFFI `screen_text_*` functions. No layout algorithm lives in
 * Kotlin any more; this file only converts `JpDictRect`/callbacks to the shared
 * records and back so the existing Android call sites and tests keep one API.
 */
object ScreenTextPlan {
    const val FULLWIDTH_EXTENT = 1.0f
    const val HALFWIDTH_EXTENT = 0.5f
    const val ASCII_LAST = 0x7F
    const val HALFWIDTH_KANA_FIRST = 0xFF61
    const val HALFWIDTH_KANA_LAST = 0xFF9F
    const val MIN_TEXT_ROW_ASPECT = 1.4f
    const val MIN_EM_RATIO = 0.85f
    const val FIT_SLACK = 1.05f

    fun isFullWidth(ch: Char): Boolean = screenTextIsFullWidth(ch.code)

    fun plan(
        boxes: List<JpDictRect>,
        nodes: List<ScreenTextNode>,
        window: JpDictRect,
    ): ScreenTextRouting {
        val routing = screenTextPlan(
            boxes.map { it.toBoundingBox() },
            nodes.map { ScreenTextNodeRecord(it.text, it.rect.toBoundingBox()) },
            window.toBoundingBox(),
        )
        val nodePaid = LinkedHashMap<Int, Int>()
        for (pair in routing.nodePaid) {
            nodePaid[pair.first.toInt()] = pair.second.toInt()
        }
        return ScreenTextRouting(
            nodePaid = nodePaid,
            recovered = routing.recovered.map { it.toInt() },
            recognise = routing.recognise.map { it.toInt() },
        )
    }

    fun visualRows(nodeRect: JpDictRect, lineBoxes: List<JpDictRect>): List<JpDictRect> =
        screenTextVisualRows(
            nodeRect.toBoundingBox(),
            lineBoxes.map { it.toBoundingBox() },
        ).map { it.toJpDictRect() }

    fun textRows(nodeRect: JpDictRect, lineBoxes: List<JpDictRect>): List<JpDictRect> =
        screenTextTextRows(
            nodeRect.toBoundingBox(),
            lineBoxes.map { it.toBoundingBox() },
        ).map { it.toJpDictRect() }

    fun charBoxes(
        text: String,
        nodeRect: JpDictRect,
        lineBoxes: List<JpDictRect> = emptyList(),
        isFullWidth: (Char) -> Boolean = ::isFullWidth,
    ): List<JpDictRect> = charBoxesAt(text, nodeRect, lineBoxes, isFullWidth).filterNotNull()

    fun charBoxesAt(
        text: String,
        nodeRect: JpDictRect,
        lineBoxes: List<JpDictRect> = emptyList(),
        isFullWidth: (Char) -> Boolean = ::isFullWidth,
        advanceOf: ((Char) -> Float)? = null,
        lineRanges: List<IntRange>? = null,
        inkHeightOf: ((String) -> Float)? = null,
        charScales: FloatArray? = null,
    ): List<JpDictRect?> {
        if (text.isEmpty()) return emptyList()
        val measurer = advanceOf?.let { ClosureScreenTextMeasurer(it, inkHeightOf) }
        val ranges = lineRanges?.mapNotNull { it.toScreenTextRangeRecord() }
        return screenTextCharBoxesAt(
            text,
            nodeRect.toBoundingBox(),
            lineBoxes.map { it.toBoundingBox() },
            measurer,
            ranges,
            charScales?.toList(),
        ).map { it?.toJpDictRect() }
    }

    fun measuredScale(
        text: String,
        rows: List<JpDictRect>,
        advanceOf: (Char) -> Float,
        lineRanges: List<IntRange>? = null,
        inkHeightOf: ((String) -> Float)? = null,
    ): Float {
        val measurer = ClosureScreenTextMeasurer(advanceOf, inkHeightOf)
        val ranges = lineRanges?.mapNotNull { it.toScreenTextRangeRecord() }
        return screenTextMeasuredScale(
            text,
            rows.map { it.toBoundingBox() },
            measurer,
            ranges,
        )
    }

    fun inkHeightFit(
        text: String,
        rows: List<JpDictRect>,
        inkHeightOf: (String) -> Float,
    ): Float = screenTextInkHeightFit(
        text,
        rows.map { it.toBoundingBox() },
        ClosureScreenTextMeasurer({ 0f }, inkHeightOf),
    )

    fun wellFormed(text: String): String = screenTextWellFormed(text)

    fun overlapShare(box: JpDictRect, rect: JpDictRect): Float =
        screenTextOverlapShare(box.toBoundingBox(), rect.toBoundingBox())

    fun visiblePrefix(
        text: String,
        nodeRect: JpDictRect,
        lineBoxes: List<JpDictRect>,
        isFullWidth: (Char) -> Boolean = ::isFullWidth,
    ): String = screenTextVisiblePrefix(
        text,
        nodeRect.toBoundingBox(),
        lineBoxes.map { it.toBoundingBox() },
    )

    fun fits(
        text: String,
        nodeRect: JpDictRect,
        lineBoxes: List<JpDictRect>,
        isFullWidth: (Char) -> Boolean = ::isFullWidth,
    ): Boolean = screenTextFits(
        text,
        nodeRect.toBoundingBox(),
        lineBoxes.map { it.toBoundingBox() },
    )
}
