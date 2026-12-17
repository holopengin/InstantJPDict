package com.holopengin.instantjpdict.data

import com.holopengin.instantjpdict.util.BookmarkKey

/**
 * One saved headword as returned by the shared core's bookmark table.
 * Identity is `(kanji, reading, dictionaryName)`; the definition text is a
 * snapshot so the viewer/CSV stays valid after the source dictionary changes.
 */
data class Bookmark(
    val id: Long = 0,
    val kanji: String,
    val reading: String,
    val dictionaryName: String,
    val definitionsText: String,
    val createdAt: Long,
) {
    val key: BookmarkKey get() = BookmarkKey(kanji, reading, dictionaryName)
}
