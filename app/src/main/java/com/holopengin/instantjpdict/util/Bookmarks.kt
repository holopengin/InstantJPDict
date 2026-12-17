package com.holopengin.instantjpdict.util

import com.holopengin.instantjpdict.data.Bookmark
import uniffi.nav_graph_core.BookmarkRow
import uniffi.nav_graph_core.bookmarkCsvEscape
import uniffi.nav_graph_core.bookmarkCsvFileName
import uniffi.nav_graph_core.bookmarkCsvRender
import uniffi.nav_graph_core.bookmarkCsvTimestamp
import uniffi.nav_graph_core.definitionFormatPlain
import uniffi.nav_graph_core.definitionFormatPlainAll
import uniffi.nav_graph_core.definitionFormatPlainRows

/**
 * #67: the stable identity of a bookmarked headword — glyph, reading, and the
 * dictionary it came from. Storage and uniqueness live in the shared core's
 * bookmark table; this is the Kotlin key vocabulary.
 */
data class BookmarkKey(
    val kanji: String,
    val reading: String,
    val dictionaryName: String,
)

/**
 * Everything the popup needs to save a headword with no second database read:
 * the identity plus the snapshotted definition text.
 */
data class BookmarkCandidate(
    val kanji: String,
    val reading: String,
    val dictionaryName: String,
    val definitionsText: String,
) {
    val key: BookmarkKey get() = BookmarkKey(kanji, reading, dictionaryName)
}

internal fun Bookmark.toRow(): BookmarkRow = BookmarkRow(
    id = id,
    kanji = kanji,
    reading = reading,
    dictionaryName = dictionaryName,
    definitionsText = definitionsText,
    createdAt = createdAt,
)

/**
 * Thin facade over the shared `jpdict_core::definition_format` plain-text
 * walker (bookmark snapshots / CSV export).
 */
object Definitions {
    fun plain(definitionsJson: String): String =
        definitionFormatPlain(definitionsJson)

    fun plainAll(definitionsJsonRows: List<String>): String =
        definitionFormatPlainAll(definitionsJsonRows)

    fun plainRows(definitionsJsonRows: List<String>): List<String> =
        definitionFormatPlainRows(definitionsJsonRows)
}

/**
 * Thin facade over the shared Rust bookmark CSV implementation. Cleanup and
 * escaping are pure in `jpdict_core::data::bookmarks`; Android only writes the
 * returned string to a cache file and shares it.
 */
object BookmarkCsv {
    val HEADER: String = "kanji,reading,dictionary,definitions,added_at"

    fun escape(field: String): String = bookmarkCsvEscape(field)

    fun render(rows: List<Bookmark>): String = bookmarkCsvRender(rows.map { it.toRow() })

    fun timestamp(epochMillis: Long): String = bookmarkCsvTimestamp(epochMillis)

    fun fileName(epochMillis: Long): String = bookmarkCsvFileName(epochMillis)
}
