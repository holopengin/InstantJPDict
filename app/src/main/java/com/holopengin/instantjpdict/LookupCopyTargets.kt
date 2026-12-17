package com.holopengin.instantjpdict

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import uniffi.nav_graph_core.CopyTargetRecord
import uniffi.nav_graph_core.copyConfirmation
import uniffi.nav_graph_core.copyTargetsForEntries
import uniffi.nav_graph_core.headwordTargetForEntries
import uniffi.nav_graph_core.neighbourCopyMenuForEntries

data class CopyTarget(
    val label: String,
    val clipLabel: String,
    val value: String,
)

/**
 * #66 copy-target facade over the shared `jpdict_core::overlay::copy_targets`
 * rules (via the UniFFI `copy_targets_for_entries` / `headword_target_for_entries`
 * / `neighbour_copy_menu_for_entries` exports). The overlay path uses the
 * session's own `copy_targets` / `neighbour_copy_menu`; this facade keeps the
 * legacy entry-view call sites on the same shared rules.
 */
object LookupCopyTargets {
    const val HIGHLIGHT_CLIP_LABEL = "lookup-highlight"
    const val HEADWORD_CLIP_LABEL = "lookup-headword"
    const val CHARACTER_CLIP_LABEL = "lookup-character"

    private fun CopyTargetRecord.toTarget(): CopyTarget =
        CopyTarget(label, clipLabel, value)

    private fun entriesJson(entries: List<FormattedEntry>): String {
        val array = JsonArray()
        for (entry in entries) {
            val obj = JsonObject()
            obj.addProperty("term", entry.term)
            obj.add("reading_groups", JsonArray())
            obj.add("deinflection", JsonNull.INSTANCE)
            if (entry.dictionaryName != null) {
                obj.addProperty("dictionary_name", entry.dictionaryName)
            } else {
                obj.add("dictionary_name", JsonNull.INSTANCE)
            }
            obj.add("bookmark", JsonNull.INSTANCE)
            obj.addProperty("bookmark_saved", entry.bookmarkSaved)
            array.add(obj)
        }
        return array.toString()
    }

    fun targets(
        surfaceRun: String,
        maxLen: Int,
        entries: List<FormattedEntry>,
    ): List<CopyTarget> = copyTargetsForEntries(
        surfaceRun,
        maxLen.coerceAtLeast(0).toLong(),
        entriesJson(entries),
    ).map { it.toTarget() }

    fun headword(entries: List<FormattedEntry>): String? =
        headwordTargetForEntries(entriesJson(entries))?.value

    fun copiedConfirmation(value: String): String = copyConfirmation(value)

    fun headwordTarget(entries: List<FormattedEntry>): CopyTarget? =
        headwordTargetForEntries(entriesJson(entries))?.toTarget()

    fun neighbourMenu(
        surfaceRun: String,
        maxLen: Int,
        character: String,
        entries: List<FormattedEntry>,
    ): List<CopyTarget> = neighbourCopyMenuForEntries(
        surfaceRun,
        maxLen.coerceAtLeast(0).toLong(),
        character,
        entriesJson(entries),
    ).map { it.toTarget() }
}
