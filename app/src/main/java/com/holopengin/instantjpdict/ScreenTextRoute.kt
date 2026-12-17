package com.holopengin.instantjpdict

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import kotlin.math.roundToInt
import uniffi.nav_graph_core.BoundingBox
import uniffi.nav_graph_core.RotatedGeometryPoint
import uniffi.nav_graph_core.RotatedGeometryQuad
import uniffi.nav_graph_core.ScreenTextBoxRecord
import uniffi.nav_graph_core.ScreenTextInkSampler
import uniffi.nav_graph_core.ScreenTextNodeRecord
import uniffi.nav_graph_core.screenTextRoute
import uniffi.nav_graph_core.screenTextRouteCharBoxes
import uniffi.nav_graph_core.screenTextVisualRows

internal fun JpDictQuad.toRustQuad(): RotatedGeometryQuad = RotatedGeometryQuad(
    c0 = RotatedGeometryPoint(c0.x, c0.y),
    c1 = RotatedGeometryPoint(c1.x, c1.y),
    c2 = RotatedGeometryPoint(c2.x, c2.y),
    c3 = RotatedGeometryPoint(c3.x, c3.y),
)

internal fun RotatedGeometryQuad.toJpDictQuad(): JpDictQuad = JpDictQuad(
    c0 = QuadPoint(c0.x, c0.y),
    c1 = QuadPoint(c1.x, c1.y),
    c2 = QuadPoint(c2.x, c2.y),
    c3 = QuadPoint(c3.x, c3.y),
)

/**
 * #106 host adapter for the shared `screen_text_route` / `screen_text_route_char_boxes`
 * exports and the node-backed line builder. All pure routing/layout logic is in
 * the shared core; the host supplies bitmap ink samples and font measurements.
 */
object ScreenTextRoute {

    data class Routing(
        val boxes: List<LineBox>,
        val recognise: List<Int>,
        val nodeAt: Map<Int, Int>,
        val detected: Int,
        val nodePaid: Int,
        val recovered: Int,
        val rowsByNode: Map<Int, List<Int>>,
        val elided: Int,
    )

    fun route(
        boxes: List<LineBox>,
        nodes: List<ScreenTextNode>,
        window: JpDictRect,
        recogniseBoxes: Boolean,
        isVertical: (JpDictRect) -> Boolean,
        inkOk: (ScreenTextNode) -> Boolean,
        isFullWidth: (Char) -> Boolean = ScreenTextPlan::isFullWidth,
    ): Routing {
        val recordedBoxes = boxes.map { box ->
            ScreenTextBoxRecord(
                rect = box.rect.toBoundingBox(),
                quad = box.quad?.toRustQuad(),
            )
        }
        val recordedNodes = nodes.map { node ->
            ScreenTextNodeRecord(node.text, node.rect.toBoundingBox())
        }
        val sampler = object : ScreenTextInkSampler {
            override fun hasInk(nodeRect: BoundingBox): Boolean {
                val rect = nodeRect.toJpDictRect()
                val sourceNode = nodes.firstOrNull { it.rect == rect }
                    ?: ScreenTextNode("", rect)
                return inkOk(sourceNode)
            }
        }
        val result = screenTextRoute(
            recordedBoxes,
            recordedNodes,
            window.toBoundingBox(),
            recogniseBoxes,
            sampler,
        )
        val routedBoxes = result.boxes.map { box ->
            LineBox(
                rect = box.rect.toJpDictRect(),
                quad = box.quad?.toJpDictQuad(),
            )
        }
        val nodeAt = LinkedHashMap<Int, Int>()
        for (pair in result.nodeAt) {
            nodeAt[pair.first.toInt()] = pair.second.toInt()
        }
        val rowsByNode = LinkedHashMap<Int, List<Int>>()
        for (rows in result.rowsByNode) {
            rowsByNode[rows.nodeIdx.toInt()] = rows.boxIndices.map { it.toInt() }
        }
        return Routing(
            boxes = routedBoxes,
            recognise = result.recognise.map { it.toInt() },
            nodeAt = nodeAt,
            detected = result.detected.toInt(),
            nodePaid = result.nodePaid.toInt(),
            recovered = result.recovered.toInt(),
            rowsByNode = rowsByNode,
            elided = result.elided.toInt(),
        )
    }

    fun answeringIndices(
        nodes: List<ScreenTextNode>,
        boxes: List<JpDictRect>,
        isVertical: (JpDictRect) -> Boolean,
        isFullWidth: (Char) -> Boolean = ScreenTextPlan::isFullWidth,
    ): List<Int> {
        if (nodes.isEmpty()) return emptyList()
        val boxRecords = boxes.map { it.toBoundingBox() }
        return nodes.indices.filter { i ->
            val node = nodes[i]
            val rows = screenTextVisualRows(node.rect.toBoundingBox(), boxRecords)
                .map { it.toJpDictRect() }
            !isVertical(node.rect) &&
                rows.none { isVertical(it) } &&
                (ScreenTextPlan.fits(node.text, node.rect, boxes, isFullWidth) || rows.isEmpty())
        }
    }

    fun charBoxes(
        text: String,
        nodeRect: JpDictRect,
        boxes: List<JpDictRect> = emptyList(),
        isFullWidth: (Char) -> Boolean = ScreenTextPlan::isFullWidth,
        advanceOf: ((Char) -> Float)? = null,
        lineRanges: List<IntRange>? = null,
        inkHeightOf: ((String) -> Float)? = null,
        charScales: FloatArray? = null,
    ): List<JpDictRect> {
        val measurer = advanceOf?.let { ClosureScreenTextMeasurer(it, inkHeightOf) }
        val ranges = lineRanges?.mapNotNull { it.toScreenTextRangeRecord() }
        return screenTextRouteCharBoxes(
            text,
            nodeRect.toBoundingBox(),
            boxes.map { it.toBoundingBox() },
            measurer,
            ranges,
            charScales?.toList(),
        ).map { it.toJpDictRect() }
    }

    // ── #106 node-backed line construction (host measurement seam) ─────────

    private fun advanceMeasurer(textSize: Float, typeface: Typeface): (Char) -> Float {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = typeface
            this.textSize = textSize.coerceAtLeast(1f)
        }
        val cache = HashMap<Char, Float>()
        val one = CharArray(1)
        return { ch ->
            cache.getOrPut(ch) {
                one[0] = ch
                paint.measureText(one, 0, 1)
            }
        }
    }

    private fun inkHeightMeasurer(textSize: Float, typeface: Typeface): (String) -> Float {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = typeface
            this.textSize = textSize.coerceAtLeast(1f)
        }
        val bounds = Rect()
        val cache = HashMap<String, Float>()
        return { s ->
            cache.getOrPut(s) {
                var maxHeight = 0f
                for (segment in s.split('\n')) {
                    if (segment.isEmpty()) continue
                    paint.getTextBounds(segment, 0, segment.length, bounds)
                    val height = bounds.height().toFloat()
                    if (height > maxHeight) maxHeight = height
                }
                maxHeight
            }
        }
    }

    private fun perCharScales(
        bitmap: Bitmap?,
        text: String,
        rows: List<JpDictRect>,
        advanceOf: (Char) -> Float,
    ): FloatArray? {
        if (bitmap == null || bitmap.isRecycled || text.isEmpty() || rows.size != 1) return null
        val row = rows[0]
        if (row.width() <= 0 || row.height() <= 0) return null
        val profile = ScreenTextInk.sampleInkProfile(bitmap, row) ?: return null
        val raw = ScreenTextInkProfile.scales(profile, text, advanceOf, row.height())
        var largest = 1f
        for (s in raw) if (s > largest) largest = s
        if (largest <= 1f) return null
        for (i in raw.indices) raw[i] /= largest
        return raw
    }

    private fun nativeLineRanges(
        text: String,
        width: Int,
        textSize: Float,
        typeface: Typeface,
    ): List<IntRange> {
        if (text.isEmpty() || width <= 0 || textSize <= 0f) return emptyList()
        return try {
            val paint = TextPaint(Paint(Paint.ANTI_ALIAS_FLAG)).apply {
                this.typeface = typeface
                this.textSize = textSize
            }
            val layout = StaticLayout.Builder
                .obtain(text, 0, text.length, paint, width)
                .setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY)
                .setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_NONE)
                .setIncludePad(false)
                .build()
            (0 until layout.lineCount).map { layout.getLineStart(it) until layout.getLineEnd(it) }
        } catch (e: Exception) {
            Log.w("ScreenTextRoute", "native line breaking failed; using the shared wrap", e)
            emptyList()
        }
    }

    fun nodeLine(
        node: ScreenTextNode,
        rows: List<JpDictRect>,
        bitmap: Bitmap?,
        typeface: Typeface,
    ): LineResult {
        val shown = ScreenTextPlan.visiblePrefix(node.text, node.rect, rows)
            .let { ScreenTextPlan.wellFormed(it) }
        val layoutRows = ScreenTextPlan.textRows(node.rect, rows).ifEmpty { listOf(node.rect) }
        val baseSize = layoutRows.maxOf { it.height() } * 0.90f
        val advance = advanceMeasurer(baseSize, typeface)
        val ink = inkHeightMeasurer(baseSize, typeface)
        val charScales = perCharScales(bitmap, shown, layoutRows, advance)
        val breakWidth = (layoutRows.maxOf { it.width() } * 1.03f).roundToInt()
        val breakSize = baseSize * ScreenTextPlan.inkHeightFit(shown, layoutRows, ink)
        val lines = nativeLineRanges(shown, breakWidth, breakSize, typeface)
        val boxes = ScreenTextRoute.charBoxes(
            text = shown,
            nodeRect = node.rect,
            boxes = layoutRows,
            isFullWidth = { !OcrEngine.isHalfWidth(it) },
            advanceOf = advance,
            lineRanges = lines,
            inkHeightOf = ink,
            charScales = charScales,
        )
        val glyphScale = ScreenTextPlan.measuredScale(
            shown,
            layoutRows,
            advance,
            lines,
            ink,
        )
        return LineResult(
            text = shown,
            charBoxes = boxes,
            alternatives = shown.map { mutableListOf(it to 1f) },
            isVertical = false,
            cropW = node.rect.width(),
            cropH = node.rect.height(),
            cropX = node.rect.left,
            cropY = node.rect.top,
            fromScreenText = true,
            glyphScale = glyphScale,
            charScales = charScales,
        )
    }
}
