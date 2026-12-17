package com.holopengin.instantjpdict.data

/**
 * One dictionary entry row mirrored from the shared core's `DictionaryEntryRow`.
 * No Room annotation or persistence logic lives here; storage is the Rust
 * `DictionaryHandle` facade.
 */
data class DictionaryEntry(
    val id: Int = 0,
    val kanji: String,
    val reading: String,
    val definitions: String,
    val rules: String,
    val popularity: Int,
    val dictionaryId: Int,
    val onyomi: String? = null,
    val kunyomi: String? = null,
    val jlpt: String? = null,
)
