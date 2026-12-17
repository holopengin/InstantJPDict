package com.holopengin.instantjpdict

import com.holopengin.instantjpdict.data.DictionaryMeta
import com.holopengin.instantjpdict.util.CatalogEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure app-screen node trees: catalog and manager states without Android. */
class RuneAppScreensTest {

    private fun entry(
        id: String,
        name: String = "JMdict",
        recommended: Boolean = false,
    ) = CatalogEntry(
        id = id,
        name = name,
        description = "$name description",
        license = "CC BY-SA 4.0",
        source = "upstream @ 2026-09-15",
        title = name,
        bytes = 16_000_000,
        sha256 = "0".repeat(64),
        recommended = recommended,
        url = "https://example.test/$id.zip",
    )

    private fun allNodes(node: RuneAppNode): List<RuneAppNode> =
        listOf(node) + node.children.flatMap(::allNodes)

    private fun find(nodes: List<RuneAppNode>, id: String): RuneAppNode? =
        nodes.flatMap(::allNodes).firstOrNull { it.id == id }

    @Test
    fun catalogCardsShowInstallStateProgressCancelAndRetry() {
        val jm = entry("jmdict-english", recommended = true)
        val jit = entry("jitendex", name = "Jitendex")
        val nodes = runeCatalogNodes(
            entries = listOf(jm, jit),
            installed = setOf("jmdict-english"),
            busy = setOf("jitendex"),
            cancellable = setOf("jitendex"),
            phases = mapOf(
                "jmdict-english" to "Installed",
                "jitendex" to "Downloading Jitendex.zip — 1.0 MB / 2.0 MB (50%)",
            ),
            progress = mapOf("jitendex" to 0.5f),
            banner = "Download unavailable — no connection",
        )
        // intro + banner + two entry sections
        assertEquals(4, nodes.size)
        val banner = nodes.filter { it.type == "text" && it.style == "error" }
        assertEquals(1, banner.size)
        assertTrue(banner.single().value.contains("Download unavailable"))

        val jmSection = find(nodes, "catalog:entry:jmdict-english")!!
        val jmNodes = allNodes(jmSection)
        assertTrue(jmNodes.any { it.type == "chip" && it.value == "Installed" && it.selected })
        assertFalse(jmNodes.any { it.id == "recommended:jmdict-english" })
        val remove = find(jmNodes, "catalog:remove:jmdict-english")!!
        assertFalse(remove.disabled)
        assertEquals("filled", remove.style)

        val jitSection = find(nodes, "catalog:entry:jitendex")!!
        val jitNodes = allNodes(jitSection)
        val progress = find(jitNodes, "progress:jitendex")!!
        assertEquals("progress", progress.type)
        assertEquals(0.5f, progress.progress, 0.0001f)
        assertTrue(progress.title.contains("Downloading"))
        val install = find(jitNodes, "catalog:install:jitendex")!!
        assertTrue(install.disabled)
        assertNotNull(find(jitNodes, "catalog:cancel:jitendex"))
    }

    @Test
    fun catalogShowsRecommendedAndRetryAfterAnOfflineFailure() {
        val nodes = runeCatalogNodes(
            entries = listOf(entry("jitendex", name = "Jitendex", recommended = true)),
            installed = emptySet(),
            busy = emptySet(),
            cancellable = emptySet(),
            phases = mapOf("jitendex" to "Download unavailable — no connection"),
            progress = emptyMap(),
        )
        val section = find(nodes, "catalog:entry:jitendex")!!
        val card = allNodes(section)
        assertTrue(card.any { it.id == "recommended:jitendex" && it.type == "chip" })
        val retry = find(card, "catalog:install:jitendex")!!
        assertEquals("Retry", retry.title)
        assertEquals("tonal", retry.style)
        assertFalse(retry.disabled)
    }

    @Test
    fun managerCardExposesEnableRenameDeletePriorityAndGlossProgress() {
        val user = DictionaryMeta(
            id = 1, name = "JMdict", priority = 0, enabled = true,
            builtIn = false, catalogId = "jmdict-english", glossIndexed = true,
        )
        val bundled = DictionaryMeta(
            id = 2, name = "Kanjium Pitch Accents", priority = 1, enabled = false,
            builtIn = true, catalogId = null, glossIndexed = true,
        )
        val card = runeManagerCard(
            dictionaries = listOf(user, bundled),
            pendingDelete = null,
            loading = false,
            busyLabel = "Rebuilding English gloss index…",
            status = "2 dictionaries",
        )
        assertEquals("Dictionary Manager", card.title)
        val all = allNodes(card)
        assertTrue(all.any { it.id == "manager:gloss" })
        assertTrue(all.any { it.id == "manager:progress" && it.type == "progress" })
        val jmEnabled = find(all, "manager:enabled:1")!!
        assertTrue(jmEnabled.checked)
        assertTrue(jmEnabled.disabled) // busy disables controls
        val bundledSection = find(all, "manager:entry:2")!!
        assertEquals("Kanjium Pitch Accents (bundled)", bundledSection.title)
        val bundledRename = find(all, "manager:rename:2")!!
        val bundledDelete = find(all, "manager:delete:2")!!
        assertTrue(bundledRename.disabled)
        assertTrue(bundledDelete.disabled)

        val idle = runeManagerCard(listOf(user, bundled), null, false, "", "")
        val idleAll = allNodes(idle)
        val upFirst = find(idleAll, "manager:up:1")!!
        val downFirst = find(idleAll, "manager:down:1")!!
        assertTrue(upFirst.disabled)
        assertFalse(downFirst.disabled)
        val renameUser = find(idleAll, "manager:rename:1")!!
        val deleteUser = find(idleAll, "manager:delete:1")!!
        assertFalse(renameUser.disabled)
        assertFalse(deleteUser.disabled)
        assertFalse(find(idleAll, "manager:enabled:2")!!.checked)
    }

    @Test
    fun managerConfirmationCardReplacesTheList() {
        val dict = DictionaryMeta(id = 4, name = "Jitendex", priority = 1, enabled = true)
        val card = runeManagerCard(listOf(dict), dict, false, "", "")
        assertEquals("Remove Dictionary", card.title)
        assertEquals("manager:cancel", card.id)
        assertNull(find(allNodes(card), "manager:installZip"))
        val text = allNodes(card).first { it.type == "text" }
        assertTrue(text.value.contains("Jitendex"))
    }
}
