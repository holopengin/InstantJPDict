package com.holopengin.instantjpdict

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.holopengin.instantjpdict.util.DeinflectionChain

/**
 * Decode the shared core's `FormattedEntry` JSON (serde snake_case shape,
 * externally tagged `DefinitionNode` variants) into the Kotlin presentation
 * model. The formatting algorithm lives in `jpdict_core`; this is only the
 * boundary mapping the Rune views and existing model classes consume.
 */
internal object FormattedEntryJson {

    fun decodeEntries(json: String): List<FormattedEntry> {
        val root = parse(json) ?: return emptyList()
        if (!root.isJsonArray) return emptyList()
        return root.asJsonArray.mapNotNull { el ->
            (el as? JsonObject)?.let { decodeEntry(it) }
        }
    }

    fun decodeEntry(json: JsonObject): FormattedEntry = FormattedEntry(
        term = json.str("term").orEmpty(),
        readingGroups = json.objArray("reading_groups").mapNotNull { group ->
            (group as? JsonObject)?.let { decodeReadingGroup(it) }
        },
        deinflection = json.obj("deinflection")?.let { chain ->
            DeinflectionChain(
                surface = chain.str("surface").orEmpty(),
                steps = chain.stringArray("steps"),
            )
        },
        dictionaryName = json.str("dictionary_name"),
        bookmark = json.obj("bookmark")?.let { candidate ->
            com.holopengin.instantjpdict.util.BookmarkCandidate(
                kanji = candidate.str("kanji").orEmpty(),
                reading = candidate.str("reading").orEmpty(),
                dictionaryName = candidate.str("dictionary_name").orEmpty(),
                definitionsText = candidate.str("definitions_text").orEmpty(),
            )
        },
        bookmarkSaved = json.bool("bookmark_saved") ?: false,
    )

    private fun decodeReadingGroup(obj: JsonObject): FormattedReadingGroup =
        FormattedReadingGroup(
            reading = obj.str("reading").orEmpty(),
            headwords = obj.objArray("headwords").mapNotNull { el ->
                (el as? JsonObject)?.let { hw ->
                    FormattedHeadword(
                        kanji = hw.str("kanji").orEmpty(),
                        onyomi = hw.str("onyomi"),
                        kunyomi = hw.str("kunyomi"),
                    )
                }
            },
            senseGroups = obj.objArray("sense_groups").mapNotNull { el ->
                (el as? JsonObject)?.let { group -> decodeSenseGroup(group) }
            },
            isKanjiEntry = obj.bool("is_kanji_entry") ?: false,
            pitchPositions = obj.intArray("pitch_positions"),
            renderSenses = obj.bool("render_senses") ?: true,
        )

    private fun decodeSenseGroup(obj: JsonObject): FormattedSenseGroup =
        FormattedSenseGroup(
            tags = obj.stringArray("tags"),
            senses = obj.objArray("senses").mapNotNull { el ->
                (el as? JsonObject)?.let { sense ->
                    FormattedSense(
                        index = sense.int("index") ?: 0,
                        nodes = sense.nodeArray("nodes"),
                    )
                }
            },
            isForms = obj.bool("is_forms") ?: false,
            header = obj.nodeArray("header"),
            trailing = obj.nodeArray("trailing"),
        )

    private fun decodeNode(el: JsonElement): DefinitionNode? {
        val obj = el as? JsonObject ?: return null
        val entry = obj.entrySet().firstOrNull() ?: return null
        val tag = entry.key
        val value = entry.value
        return when (tag) {
            "Text" -> DefinitionNode.Text(value.asStringOrEmpty())
            "Ruby" -> {
                val o = value as? JsonObject ?: return DefinitionNode.Text("")
                DefinitionNode.Ruby(
                    term = o.str("term").orEmpty(),
                    reading = o.str("reading").orEmpty(),
                    isMini = true,
                )
            }
            "Tag" -> {
                val o = value as? JsonObject ?: return DefinitionNode.Tag("")
                DefinitionNode.Tag(o.str("text").orEmpty())
            }
            "Citation" -> DefinitionNode.Citation(value.asStringOrEmpty())
            "Example" -> {
                val o = value as? JsonObject ?: return DefinitionNode.Example(null, null, null)
                val content = o.get("content")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.mapNotNull { decodeNode(it) }
                val parts = o.objArray("parts").mapNotNull { part ->
                    (part as? JsonArray)?.mapNotNull { decodeNode(it) }
                }
                val partsValue: List<List<DefinitionNode>>? =
                    if (o.has("parts")) parts else null
                DefinitionNode.Example(
                    japanese = o.str("japanese"),
                    english = o.str("english"),
                    content = content,
                    parts = partsValue ?: emptyList(),
                )
            }
            "ListBlock" -> {
                val o = value as? JsonObject ?: return DefinitionNode.ListBlock(emptyList(), null)
                val items = o.objArray("items").mapNotNull { item ->
                    (item as? JsonArray)?.mapNotNull { decodeNode(it) }
                }
                DefinitionNode.ListBlock(items, o.str("list_type"))
            }
            "Table" -> {
                val o = value as? JsonObject ?: return DefinitionNode.Table(emptyList())
                val rows = o.objArray("rows").mapNotNull { rowEl ->
                    (rowEl as? JsonArray)?.mapNotNull { cellEl ->
                        (cellEl as? JsonArray)?.mapNotNull { decodeNode(it) }
                    }
                }
                DefinitionNode.Table(rows)
            }
            "Group" -> {
                val o = value as? JsonObject ?: return DefinitionNode.Group(emptyList(), false)
                DefinitionNode.Group(
                    nodes = o.nodeArray("nodes"),
                    isInline = o.bool("is_inline") ?: false,
                )
            }
            else -> DefinitionNode.Text(value.asStringOrEmpty())
        }
    }

    private fun parse(json: String): JsonElement? = try {
        if (json.isBlank()) null else JsonParser.parseString(json)
    } catch (_: Throwable) {
        null
    }

    private fun JsonElement.asStringOrEmpty(): String =
        if (isJsonPrimitive && asJsonPrimitive.isString) asString else ""

    private fun JsonObject.str(name: String): String? =
        get(name)?.takeUnless { it.isJsonNull }?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.bool(name: String): Boolean? =
        get(name)?.takeUnless { it.isJsonNull }?.takeIf { it.isJsonPrimitive }?.asBoolean

    private fun JsonObject.int(name: String): Int? =
        get(name)?.takeUnless { it.isJsonNull }?.takeIf { it.isJsonPrimitive }?.asInt

    private fun JsonObject.obj(name: String): JsonObject? =
        get(name)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.objArray(name: String): List<JsonElement> =
        get(name)?.takeIf { it.isJsonArray }?.asJsonArray?.toList().orEmpty()

    private fun JsonObject.stringArray(name: String): List<String> =
        get(name)?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { it.takeIf { v -> v.isJsonPrimitive }?.asString }
            .orEmpty()

    private fun JsonObject.intArray(name: String): List<Int> =
        get(name)?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { it.takeIf { v -> v.isJsonPrimitive }?.asInt }
            .orEmpty()

    private fun JsonObject.nodeArray(name: String): List<DefinitionNode> =
        get(name)?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { decodeNode(it) }
            .orEmpty()
}
