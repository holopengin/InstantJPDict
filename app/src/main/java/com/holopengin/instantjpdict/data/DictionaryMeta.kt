package com.holopengin.instantjpdict.data

/**
 * One imported dictionary's metadata mirrored from the shared core's
 * `DictionaryMetaRow`. `builtIn` dictionaries (the bundled pitch zip) are app
 * data hidden from the user manager; `enabled` controls lookup participation.
 */
data class DictionaryMeta(
    val id: Int = 0,
    val name: String,
    val priority: Int,
    val enabled: Boolean = true,
    val builtIn: Boolean = false,
    val catalogId: String? = null,
    val glossIndexed: Boolean = false,
)
