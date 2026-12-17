package com.holopengin.instantjpdict

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.holopengin.instantjpdict.util.CharLm
import com.holopengin.instantjpdict.util.Deinflector
import kotlinx.coroutines.runBlocking
import com.holopengin.instantjpdict.util.GapCandidates
import com.holopengin.instantjpdict.util.GapDetector
import com.holopengin.instantjpdict.util.JapaneseUtil
import uniffi.nav_graph_core.KanaSizeScorer
import uniffi.nav_graph_core.kanaSizeCorrectLines
import uniffi.nav_graph_core.kanaSizeWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import kotlin.math.cos
import kotlin.math.sin

/**
 * The Android side of the shared cross-platform conformance corpus
 * (ticket `pipeline-sharing/01`).
 *
 * The cases live as plain-data JSON under `app/src/test/resources/conformance/`
 * (byte-identical copies of the PC `tests/conformance/`
 * corpus — see `README.md` there for provenance and the re-sync procedure) and
 * are parsed with Gson, already a project dependency: no new test dependency
 * was added for this runner. Every pure-module stage runs 1:1 against the
 * current Kotlin (FuriganaRule, rotated geometry, the real read-order sort,
 * GapCandidates/CharLm, the KanaSize window + epsilon policy, and
 * Definitions/format); `detection` image cases use the case's explicit
 * `det_thresh`/`det_unclip` on the PC side and stay Android-manual here (see
 * [ANDROID_MANUAL]), as does the PC-hosted `recognition` kind.
 *
 * A case file with no coverage — an unknown `kind`, or a file whose stem does
 * not match its `id` — fails [everyCaseFileHasCoverage] loudly, so a case can
 * never silently stop running.
 */
class ConformanceCorpusTest {

    private val gson = Gson()

    // ── corpus loading ──────────────────────────────────────────────────

    private data class Case(val file: String, val root: JsonObject) {
        val id: String get() = root.get("id").asString
        val kind: String get() = root.get("kind").asString
    }

    /** Every case file, sorted by file name. Filesystem (not classpath), like
     *  [TestAssets] file lookups: the classloader cannot list a directory. */
    private fun allCases(): List<Case> {
        val candidates = listOf(
            File("app/src/test/resources/conformance/cases"),
            File("src/test/resources/conformance/cases"),
        )
        val dir = candidates.firstOrNull { it.isDirectory }
            ?: error("conformance cases not found; tried ${candidates.joinToString { it.path }}")
        return dir.listFiles { f -> f.extension == "json" }!!.sortedBy { it.name }.map { f ->
            Case(f.name, JsonParser.parseString(f.readText(Charsets.UTF_8)).asJsonObject)
        }
    }

    private fun kindCases(kind: String): List<Case> = allCases().filter { it.kind == kind }

    private fun JsonObject.doubleField(name: String): Double =
        get(name)?.takeIf { !it.isJsonNull }?.asDouble
            ?: error("missing case field $name")

    private fun JsonObject.intField(name: String): Int = doubleField(name).toInt()

    private fun JsonObject.stringField(name: String): String =
        get(name)?.takeIf { !it.isJsonNull }?.asString
            ?: error("missing case field $name")

    private fun JsonArray.floats(): List<Float> = map { it.asDouble.toFloat() }

    private fun angleTol(root: JsonObject): Float =
        root.getAsJsonObject("tolerances")?.get("angle_deg")?.asDouble?.toFloat() ?: 1.0f

    private fun rectOf(a: JsonArray): JpDictRect {
        val v = a.map { it.asInt }
        require(v.size == 4) { "rects are [left, top, right, bottom]" }
        return JpDictRect(v[0], v[1], v[2], v[3])
    }

    // ── the orphan guard ────────────────────────────────────────────────

    /** Kinds executed by a runner below. */
    private val EXECUTED_KINDS = setOf(
        "furigana", "geometry", "reading_order", "gap", "char_lm", "kana", "dictionary",
        "deinflection", "ruby_style", "normalize", "gap_detection",
    )

    /**
     * Kinds with no JVM runner, each explicitly Android-manual with its reason
     * (per the ticket: a manual case records the reason, it never silently
     * passes). A new case of one of these kinds still has to be listed in
     * [MANUAL_IDS], or [androidManualCasesAreExplicit] fails.
     */
    private val ANDROID_MANUAL = mapOf(
        // Bitmap input + the full Rust page detect chain: android.graphics is
        // stubbed in JVM unit tests and
        // Robolectric is deliberately not added as a dependency. The PC
        // harness pins these from image bytes with the case's explicit
        // det_thresh/det_unclip; the pure-module stages they cover
        // (furigana rules, read-order sort) run here from recorded inputs.
        "detection" to "needs Bitmap decode + native det mask; no JVM runner without Robolectric",
        // PC-hosted full inference (detect_lines + recognize_boxes_collect over
        // vendored photos, ~36 s in the PC suite); Android hosts inference only
        // behind an instrumented benchmark, and char boxes from real inference
        // are an accepted platform substitution (TOLERANCES.md §2/§5).
        "recognition" to "needs hosted ncnn inference; PC-only until Android tests can host it",
        // The six Tier-1 vectors are pinned by CharPlacementTest against the
        // same Python reference; there is no JVM runner for this kind yet.
        "char_placement" to "covered by CharPlacementTest; no JVM conformance runner",
    )

    /** Case ids covered by reason rather than by a runner. */
    private val MANUAL_IDS = setOf(
        "detection-01-h-bars", "detection-02-v-columns", "detection-03-ruby-strip",
        "recognition-01-tategaki-fonts", "recognition-02-newspaper-ruby",
        "recognition-03-phone-photo", "recognition-04-ruby-test",
        "recognition-05-phone-ui-1", "recognition-06-phone-ui-2",
        "recognition-07-phone-ui-3", "recognition-08-phone-ui-4",
        "recognition-09-phone-ui-5",
        "char-placement-01-synth-core-h", "char-placement-02-synth-core-v",
        "char-placement-03-synth-rotated-h", "char-placement-04-synth-degraded-h",
        "char-placement-05-synth-ruby-v", "char-placement-06-synth-spacing-h",
    )

    @Test
    fun everyCaseFileHasCoverage() {
        val cases = allCases()
        assertTrue("corpus is empty — re-sync did not run?", cases.isNotEmpty())
        for (c in cases) {
            assertEquals(
                "${c.file}: file stem must match the case id",
                c.file.removeSuffix(".json"), c.id,
            )
            if (c.kind !in EXECUTED_KINDS && c.kind !in ANDROID_MANUAL) {
                fail("${c.id}: unknown kind ${c.kind} — add a runner or fix the case")
            }
        }
        for (kind in EXECUTED_KINDS) {
            assertTrue(
                "kind $kind has a runner but no case files — a deletion must fail loudly",
                cases.any { it.kind == kind },
            )
        }
    }

    @Test
    fun androidManualCasesAreExplicit() {
        val cases = allCases()
        val manual = cases.filter { it.kind in ANDROID_MANUAL }
        assertEquals(
            "a manual case was added/removed without triage — update MANUAL_IDS + reason",
            MANUAL_IDS.sorted(), manual.map { it.id }.sorted(),
        )
        for (c in manual) {
            val body = c.root.getAsJsonObject("case")
            // Even manual, the rule holds: explicit case values, never platform
            // defaults (TOLERANCES.md §3). Detection-backed kinds carry the
            // detector tunables; char-placement vectors carry their own crop,
            // steps and expected boxes instead.
            if (c.kind == "detection" || c.kind == "recognition") {
                body.doubleField("det_thresh")
                body.doubleField("det_unclip")
            }
            if (c.kind == "char_placement") {
                assertTrue(
                    "${c.id}: char-placement needs explicit expected boxes",
                    body.getAsJsonArray("expect_boxes").size() > 0,
                )
                assertTrue(
                    "${c.id}: char-placement needs explicit text",
                    body.get("text").asString.isNotEmpty(),
                )
            }
            if (c.kind == "recognition") {
                assertEquals("$c.id: recognition runs in mode both", "both", body.stringField("recognition_mode"))
                assertTrue(
                    "$c.id: recognition stays PC-hosted-only",
                    c.root.get("mobile_mirror").isJsonNull,
                )
            }
        }
    }

    // ── furigana ────────────────────────────────────────────────────────

    @Test
    fun furiganaCases() {
        for (c in kindCases("furigana")) {
            val body = c.root.getAsJsonObject("case")
            val img = body.getAsJsonArray("img").floats()
            for (p in body.getAsJsonArray("pairs")) {
                val o = p.asJsonObject
                val get = { k: String -> rectOf(o.getAsJsonArray(k)) }
                val got = when (o.stringField("orientation")) {
                    "horizontal" -> FuriganaRule.isRubyHorizontal(
                        get("small_raw"), get("big_raw"),
                        get("small_un"), get("big_un"),
                        img[0].toInt(), img[1].toInt(),
                    )
                    "vertical" -> FuriganaRule.isRubyVertical(
                        get("small_raw"), get("big_raw"),
                        get("small_un"), get("big_un"), img[1].toInt(),
                    )
                    else -> error("${c.id}: bad orientation")
                }
                assertEquals(
                    "${c.id} pair '${o.stringField("name")}': ruby verdict drifted",
                    o.get("expect_ruby").asBoolean, got,
                )
            }
        }
    }

    // ── geometry ────────────────────────────────────────────────────────

    /**
     * The PC frame definition (centre + local sizes + local-x angle, y-down,
     * clockwise-positive) as the quad the Android pipeline would hold: local
     * sizes stay fixed like PC `RotatedBox::new`, and the axes take the
     * orientation the fit guarantees ("the chosen axes point right/down so the
     * frame is never mirrored", RotatedGeometry) — local x to the right half
     * plane for horizontal frames, the reading axis down for vertical ones,
     * which is exactly PC's `[-90°, 90°)` normalization. The assertions then
     * run the production predicates ([RotatedGeometry.isVertical],
     * [JpDictQuad.isAxisAligned], [JpDictQuad.tiltDeg]) against corpus values.
     */
    private fun frameQuad(cx: Double, cy: Double, w: Double, h: Double, angleDeg: Double): JpDictQuad {
        val t = Math.toRadians(angleDeg)
        var xa = QuadPoint(cos(t).toFloat(), sin(t).toFloat())
        var ya = QuadPoint(-xa.y, xa.x)
        if (w >= h) {
            if (xa.x < 0f) {
                xa = QuadPoint(-xa.x, -xa.y)
                ya = QuadPoint(-ya.x, -ya.y)
            }
        } else {
            if (ya.y < 0f) {
                xa = QuadPoint(-xa.x, -xa.y)
                ya = QuadPoint(-ya.x, -ya.y)
            }
        }
        val hw = (w / 2).toFloat()
        val hh = (h / 2).toFloat()
        val ox = (cx - hw * xa.x - hh * ya.x).toFloat()
        val oy = (cy - hw * xa.y - hh * ya.y).toFloat()
        fun px(lx: Float, ly: Float) = QuadPoint(ox + lx * xa.x + ly * ya.x, oy + lx * xa.y + ly * ya.y)
        return JpDictQuad(px(0f, 0f), px(2 * hw, 0f), px(2 * hw, 2 * hh), px(0f, 2 * hh))
    }

    @Test
    fun geometryCases() {
        for (c in kindCases("geometry")) {
            val tol = angleTol(c.root)
            for (f in c.root.getAsJsonObject("case").getAsJsonArray("frames")) {
                val o = f.asJsonObject
                val q = frameQuad(
                    o.get("cx")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0,
                    o.get("cy")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0,
                    o.doubleField("w"), o.doubleField("h"), o.doubleField("angle_deg"),
                )
                val exp = o.getAsJsonObject("expect")
                assertEquals("${c.id}: isVertical drifted for $o", exp.get("vertical").asBoolean, RotatedGeometry.isVertical(q))
                assertEquals("${c.id}: isAxisAligned drifted for $o", exp.get("axis_aligned").asBoolean, q.isAxisAligned())
                exp.get("norm_angle_deg")?.takeIf { !it.isJsonNull }?.asDouble?.let { n ->
                    assertEquals("${c.id}: angle normalization drifted for $o", n.toFloat(), q.tiltDeg, tol)
                }
            }
        }
    }

    // ── reading order ───────────────────────────────────────────────────

    @Test
    fun readingOrderCases() {
        for (c in kindCases("reading_order")) {
            val body = c.root.getAsJsonObject("case")
            val rects = body.getAsJsonArray("boxes").map { b ->
                val o = b.asJsonObject
                val e = o.getAsJsonArray("box").map { it.asInt }
                // The Android rect sort decides orientation from the box's own
                // sizes (the axis-aligned path has no separate frame): a case
                // whose frame sizes ever differ from the box sizes cannot run
                // here and must fail loudly instead of sorting something else.
                assertEquals(
                    "${c.id}: w_local diverged from the box — needs the LineBox sort",
                    e[2], o.doubleField("w_local").toInt(),
                )
                assertEquals(
                    "${c.id}: h_local diverged from the box — needs the LineBox sort",
                    e[3], o.doubleField("h_local").toInt(),
                )
                JpDictRect(e[0], e[1], e[0] + e[2], e[1] + e[3])
            }
            val got = OcrEngine.sortDetectedBoxes(rects)
                .map { r -> rects.indexOfFirst { it === r } }
            val expect = body.getAsJsonArray("expect_order").map { it.asInt }
            assertEquals("${c.id}: reading order drifted", expect, got)
        }
    }

    // ── gap + char LM ───────────────────────────────────────────────────

    /** A toy CharLm table in the shipped packed format, like the PC harness
     *  `pack_lm` (and GapCandidatesTest.packed) — but with the case's own
     *  unigram mass, which the cases pin independently of the entries. */
    private fun packLm(entries: List<Pair<String, Int>>, mass: Int): ByteArray {
        val records = entries.map { (ngram, count) ->
            val units = IntArray(CharLm.MAX_ORDER)
            ngram.forEachIndexed { i, ch -> units[i] = ch.code }
            units to count
        }.sortedWith(compareBy({ it.first[0] }, { it.first[1] }, { it.first[2] }, { it.first[3] }))
        val head = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        head.put("CLM1".toByteArray()).putInt(records.size).putInt(CharLm.MAX_ORDER).putInt(mass)
        val out = java.io.ByteArrayOutputStream()
        out.write(head.array())
        for ((units, count) in records) {
            val rec = java.nio.ByteBuffer.allocate(10).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            units.forEach { rec.putShort(it.toShort()) }
            rec.putShort(count.toShort())
            out.write(rec.array())
        }
        return out.toByteArray()
    }

    private fun lmOf(body: JsonObject): CharLm? {
        val lm = body.get("lm") ?: return null
        if (lm.isJsonNull) return null
        val o = lm.asJsonObject
        val entries = o.getAsJsonArray("entries").map {
            it.asJsonArray.let { e -> e[0].asString to e[1].asInt }
        }
        return CharLm.fromBytes(packLm(entries, o.intField("mass")))
            ?: error("toy table does not pack")
    }

    /** One corpus character: every corpus string at these positions is a
     *  single BMP char, so this fails loudly on anything else. */
    private fun singleChar(s: String): Char =
        if (s.length == 1) s[0] else error("expected one char, got $s")

    @Test
    fun gapCases() {
        for (c in kindCases("gap")) {
            val body = c.root.getAsJsonObject("case")
            val text = body.stringField("text")
            val gapIndex = body.intField("gap_index")
            assertEquals("${c.id}: gap_index must point at the ◌ placeholder", OcrEngine.GAP_CHAR, text[gapIndex])
            body.get("expect_context")?.takeIf { !it.isJsonNull }?.asJsonArray?.let { exp ->
                assertEquals(
                    "${c.id}: context derivation drifted",
                    exp.map { singleChar(it.asString) },
                    GapCandidates.contextBefore(text, gapIndex).toString().toList(),
                )
            }
            val alts = body.getAsJsonArray("alternatives").map { step ->
                step.asJsonArray.map { e ->
                    e.asJsonArray.let { singleChar(it[0].asString) to it[1].asDouble.toFloat() }
                }
            }
            val lm = lmOf(body)
            val limit = body.get("limit")?.asInt ?: GapCandidates.MAX
            val got = GapCandidates.generate(text, alts, gapIndex, lm, limit)
            assertEquals(
                "${c.id}: candidate list drifted",
                body.getAsJsonArray("expect").map { singleChar(it.asString) }, got,
            )
            body.get("expect_fallback_first")?.takeIf { !it.isJsonNull }?.asString?.let { first ->
                val fb = GapCandidates.fallback(text, gapIndex, lm, limit)
                assertTrue("${c.id}: fallback must never be empty", fb.isNotEmpty())
                assertEquals("${c.id}: fallback class order drifted: $fb", singleChar(first), fb[0])
            }
        }
    }

    // ── gap detection ──────────────────────────────────────────────────

    /**
     * Spacing-ratio gap detection over recorded line geometry. `char_boxes`,
     * `char_cols` and `raw_alternatives` are the three geometry sources in
     * priority order and are optional, so a probe exercises one in isolation.
     * The expectations are the canonical Android behaviour (`GapDetectorTest`),
     * so this runner works before and after the WP-13 swap.
     */
    @Test
    fun gapDetectionCases() {
        for (c in kindCases("gap_detection")) {
            val lines = c.root.getAsJsonObject("case").getAsJsonArray("lines")
            lines.forEachIndexed { i, probe ->
                val o = probe.asJsonObject
                val text = o.stringField("text")
                val boxes = o.getAsJsonArray("char_boxes")?.map { b ->
                    val r = b.asJsonArray
                    JpDictRect(
                        left = r[0].asInt,
                        top = r[1].asInt,
                        right = r[0].asInt + r[2].asInt,
                        bottom = r[1].asInt + r[3].asInt,
                    )
                } ?: emptyList()
                val cols = o.getAsJsonArray("char_cols")?.map { it.asFloat }?.toFloatArray() ?: floatArrayOf()
                val raw = o.getAsJsonArray("raw_alternatives")?.map { step ->
                    step.asJsonArray.map { e ->
                        singleChar(e.asJsonArray[0].asString) to e.asJsonArray[1].asFloat
                    }
                } ?: emptyList()
                val line = LineResult(
                    text = text,
                    charBoxes = boxes,
                    alternatives = MutableList(text.length) { mutableListOf(text[it] to 1f) },
                    isVertical = o.get("is_vertical")?.asBoolean ?: false,
                    rawAlternatives = raw,
                    seqLenTotal = o.get("seq_len_total")?.asInt ?: 0,
                    cropW = o.get("crop_w")?.asInt ?: 0,
                    cropH = o.get("crop_h")?.asInt ?: 0,
                    charCols = cols,
                )
                val detector = GapDetector()
                val got = o.get("threshold")?.asFloat?.let { detector.detect(line, it) }
                    ?: detector.detect(line)
                val expect = o.getAsJsonArray("expect")
                assertEquals("${c.id} line $i: gap count drifted: $got", expect.size(), got.size)
                expect.forEachIndexed { k, e ->
                    val exp = e.asJsonObject
                    assertEquals(
                        "${c.id} line $i gap $k: insert_at drifted",
                        exp.intField("insert_at"), got[k].insertAt,
                    )
                    for ((field, value) in listOf("ratio" to got[k].ratio, "span_px" to got[k].spanPx)) {
                        val want = exp.doubleField(field).toFloat()
                        val tol = kotlin.math.abs(want) * 1e-4f + 1e-6f
                        assertTrue(
                            "${c.id} line $i gap $k: $field drifted: got $value, want $want",
                            kotlin.math.abs(value - want) <= tol,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun charLmCases() {
        for (c in kindCases("char_lm")) {            val body = c.root.getAsJsonObject("case")
            val lm = CharLm.fromBytes(
                packLm(
                    body.getAsJsonArray("entries").map {
                        it.asJsonArray.let { e -> e[0].asString to e[1].asInt }
                    },
                    body.intField("mass"),
                ),
            ) ?: error("${c.id}: toy table does not pack")
            for (q in body.getAsJsonArray("counts")) {
                val o = q.asJsonObject
                val ngram = o.getAsJsonArray("ngram").map { it.asString }.joinToString("")
                assertEquals("${c.id}: count drifted for $ngram", o.intField("expect"), lm.count(ngram))
            }
            for (q in body.getAsJsonArray("ranks")) {
                val o = q.asJsonObject
                val ctx = o.getAsJsonArray("context").map { it.asString }.joinToString("")
                val pool = o.getAsJsonArray("pool").map { singleChar(it.asString) }
                assertEquals(
                    "${c.id}: rank drifted",
                    o.getAsJsonArray("expect").map { singleChar(it.asString) },
                    lm.rank(ctx, pool),
                )
            }
        }
    }

    // ── kana ────────────────────────────────────────────────────────────

    @Test
    fun kanaCases() {
        for (c in kindCases("kana")) {
            val body = c.root.getAsJsonObject("case")
            body.getAsJsonArray("encoder")?.let { enc ->
                for (e in enc) {
                    val o = e.asJsonObject
                    val text = o.stringField("text")
                    val index = o.intField("index")
                    val got = kanaSizeWindow(text, index.toLong())
                    val want = o.getAsJsonArray("expect_window_head").map { it.asInt }
                    assertEquals("${c.id}: window is ${got.size} bytes, expected ${want.size}", want.size, got.size)
                    for (i in want.indices) {
                        assertEquals("${c.id}: window byte $i drifted for $text@$index", want[i], got[i])
                    }
                }
            }
            body.get("policy")?.takeIf { !it.isJsonNull }?.asJsonObject?.let { p ->
                val texts = p.getAsJsonArray("lines").map { it.asString }
                val logits = p.getAsJsonArray("logits").floats().toFloatArray()
                val epsilon = p.doubleField("epsilon").toFloat()
                val scorer = object : KanaSizeScorer {
                    override fun score(
                        windows: List<Int>,
                        bases: List<Int>,
                    ): List<Float> = logits.toList()
                }
                val out = kanaSizeCorrectLines(texts, scorer, epsilon)
                assertEquals(
                    "${c.id}: corrected text drifted",
                    p.getAsJsonArray("expect_text").map { it.asString }, out.texts,
                )
                val expectFlips = p.getAsJsonArray("expect_flips")
                val gotFlips = out.flips.map { Triple(it.line, it.index, it.to.toChar()) }
                assertEquals("${c.id}: flip count drifted: $gotFlips", expectFlips.size(), gotFlips.size)
                for ((got, exp) in gotFlips.zip(expectFlips.map { it.asJsonObject })) {
                    assertEquals(exp.intField("line"), got.first)
                    assertEquals(exp.intField("index"), got.second)
                    assertEquals("${c.id}: flip source drifted", singleChar(exp.stringField("from")), texts[got.first][got.second])
                    assertEquals("${c.id}: flip target drifted", singleChar(exp.stringField("to")), got.third)
                }
            }
        }
    }

    // ── dictionary ──────────────────────────────────────────────────────

    /** All descendant nodes, depth-first (same walk as
     *  JitendexStructuredContentTest, kept in sync by review). */
    private fun flattenNodes(nodes: List<DefinitionNode>): List<DefinitionNode> =
        nodes + nodes.flatMap { flattenNodes(childrenOf(it)) }

    private fun childrenOf(node: DefinitionNode): List<DefinitionNode> = when (node) {
        is DefinitionNode.Text, is DefinitionNode.Ruby, is DefinitionNode.Tag,
        is DefinitionNode.Citation -> emptyList()
        is DefinitionNode.Group -> node.nodes
        is DefinitionNode.ListBlock -> node.items.flatten()
        is DefinitionNode.Example -> (node.content ?: emptyList()) + node.parts.flatten()
        is DefinitionNode.Table -> node.rows.flatten().flatten()
    }

    @Test
    fun dictionaryCases() = runBlocking {
        val root = JsonParser.parseString(TestAssets.resourceText("jitendex/entries.json")).asJsonObject
        for (c in kindCases("dictionary")) {
            val body = c.root.getAsJsonObject("case")
            val term = body.stringField("term")
            val reading = body.stringField("reading")
            // Payload by reference or inline, exactly like the PC harness.
            val inlineDefs = body.get("definitions")
            val refDefs = body.get("definitions_ref")
            check(!(inlineDefs != null && refDefs != null)) {
                "${c.id}: set definitions or definitions_ref, not both"
            }
            val definitions = inlineDefs ?: run {
                val row = root.getAsJsonArray("entries").firstOrNull {
                    val o = it.asJsonObject
                    o.get("term").asString == term && o.get("reading").asString == reading
                } ?: error("${c.id}: no jitendex fixture for $term ($reading)")
                row.asJsonObject.get("definitions")
            }
            val rules = body.get("rules")?.takeUnless { it.isJsonNull }?.asString ?: ""
            val ruleParts = rules.split(" | ")
            val core = CoreTestSupport.inMemory()
            CoreTestSupport.importDictionary(
                core, "Jitendex",
                terms = listOf(
                    CoreTestSupport.TermRow(
                        kanji = term,
                        reading = reading,
                        definitions = Gson().toJson(definitions),
                        tags1 = ruleParts.getOrElse(0) { "" },
                        rules = ruleParts.getOrElse(1) { "" },
                        tags2 = ruleParts.getOrElse(2) { "" },
                    )
                ),
            )
            val out = OcrOverlayStateController().apply {
                this.core = core
                deinflector = Deinflector("{}".reader())
            }.lookupText(term)
            assertEquals("${c.id}: expected one formatted entry", 1, out.size)
            val exp = body.getAsJsonObject("expect")
            val groups = out[0].readingGroups
            assertEquals(
                "${c.id}: reading groups drifted",
                exp.getAsJsonArray("readings").map { it.asString }, groups.map { it.reading },
            )
            assertEquals(
                "${c.id}: headwords drifted",
                exp.getAsJsonArray("headwords").map { it.asString },
                groups.flatMap { g -> g.headwords.map { it.kanji } },
            )
            val totalGroups = groups.sumOf { it.senseGroups.size }
            assertTrue(
                "${c.id}: sense groups shrank to $totalGroups",
                totalGroups >= exp.intField("min_sense_groups"),
            )
            val blob = groups.flatMap { g -> g.senseGroups }
                .flatMap { sg -> sg.senses }
                .flatMap { s -> flattenNodes(s.nodes) }
                .filterIsInstance<DefinitionNode.Text>()
                .joinToString("\n") { it.text }
            for (key in listOf("example_ja", "example_en")) {
                exp.get(key)?.takeIf { !it.isJsonNull }?.asString?.let { want ->
                    assertTrue("${c.id}: $key $want missing from formatted senses:\n$blob", blob.contains(want))
                }
            }
            exp.getAsJsonArray("forbid_text")?.forEach { forbidden ->
                assertTrue(
                    "${c.id}: forbidden text '${forbidden.asString}' leaked into formatted senses",
                    !blob.contains(forbidden.asString),
                )
            }
        }
    }

    // ── deinflection ────────────────────────────────────────────────

    /**
     * The shipped rules file both sides pin behavior against
     * (`app/src/main/assets/deinflect.json`, verified byte-identical with the
     * PC `assets/deinflect.json` at copy time — see the
     * corpus `README.md`). Filesystem lookup like [allCases]: the classloader
     * cannot list directories, and main assets are not on the unit-test
     * classpath.
     */
    private fun deinflectorAsset(): Deinflector {
        val candidates = listOf(
            File("app/src/main/assets/deinflect.json"),
            File("src/main/assets/deinflect.json"),
        )
        val f = candidates.firstOrNull { it.isFile }
            ?: error("deinflect.json not found; tried ${candidates.joinToString { it.path }}")
        return Deinflector(f.reader())
    }

    @Test
    fun deinflectionCases() {
        val deinflector = deinflectorAsset()
        for (c in kindCases("deinflection")) {
            val body = c.root.getAsJsonObject("case")
            val surface = body.stringField("surface")
            val expectTerm = body.stringField("expect_term")
            val expectReasons = body.getAsJsonArray("expect_reasons").map { it.asString }
            // Terms are unique per surface (first derivation wins, both
            // sides), so find-by-term plus an exact reason match is complete.
            val derivations = deinflector.deinflect(surface)
            val hit = derivations.firstOrNull { it.term == expectTerm }
                ?: error("${c.id}: no derivation of $surface reaches $expectTerm")
            assertEquals(
                "${c.id}: reason labels drifted for $surface → $expectTerm",
                expectReasons, hit.reasons,
            )
            // Optional negative pin: derivations that must not exist (a guard a
            // find-by-term assertion cannot see, e.g. single-character terms).
            body.getAsJsonArray("expect_absent")?.forEach { term ->
                val absent = term.asString
                check(derivations.none { it.term == absent }) {
                    "${c.id}: $surface must not derive $absent"
                }
            }
        }
    }

    // ── ruby_style ────────────────────────────────────────────────────

    /**
     * Color labels for the corpus (literals: `android.graphics.Color` is a
     * stub on the JVM unit-test classpath). Anything unmapped fails loudly
     * instead of drifting — extend the map, never widen a tolerance.
     */
    private fun rubyBaseLabel(color: Int): String = when (color) {
        0xFFFFFFFF.toInt() -> "white"
        0xFF00FFFF.toInt() -> "cyan"
        else -> error("unmapped ruby base color ${color.toUInt().toString(16)}")
    }

    @Test
    fun rubyStyleCases() {
        for (c in kindCases("ruby_style")) {
            for (m in c.root.getAsJsonObject("case").getAsJsonArray("modes")) {
                val o = m.asJsonObject
                val mode = o.stringField("mode")
                // Same seam as the PC harness: body is the isMini renderer
                // input every definition ruby takes, term the headword path.
                val style = when (mode) {
                    "body" -> RubyBaseStyle.forMini(true)
                    "term" -> RubyBaseStyle.forMini(false)
                    else -> error("${c.id}: bad mode $mode (body = isMini, term = full-size display)")
                }
                assertEquals(
                    "${c.id} $mode: base treatment drifted",
                    o.stringField("base"), rubyBaseLabel(style.baseColor),
                )
                assertEquals("${c.id} $mode: weight drifted", o.get("bold").asBoolean, style.bold)
            }
        }
    }

    // ── normalize ─────────────────────────────────────────────────────

    /**
     * The lookup-normalization pipeline, composed: width conversion, variant
     * fold, combining-character normalization. One case file carries many
     * input/expect pairs; expectations are the Android behaviour the Kotlin
     * test pins, so the runner works before and after the WP-11 swap.
     */
    @Test
    fun normalizeCases() {
        for (c in kindCases("normalize")) {
            for (pair in c.root.getAsJsonObject("case").getAsJsonArray("cases")) {
                val o = pair.asJsonObject
                val input = o.stringField("input")
                assertEquals(
                    "${c.id}: normalize drifted for ${input.take(20)}",
                    o.stringField("expect"),
                    JapaneseUtil.normalize(input),
                )
            }
        }
    }
}
