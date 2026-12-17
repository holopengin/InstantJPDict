package com.holopengin.instantjpdict

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.holopengin.instantjpdict.data.CatalogDownloads
import com.holopengin.instantjpdict.data.CoreDatabase
import com.holopengin.instantjpdict.data.DictionaryMeta
import com.holopengin.instantjpdict.util.CatalogEntry
import com.holopengin.instantjpdict.util.DictionaryCatalog
import com.holopengin.instantjpdict.util.ImportProgress
import com.holopengin.instantjpdict.util.InstalledDictionary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Pure builder for the catalog's section list. Kept free of Android types so
 * the modal states (installed/recommended chips, busy disable, progress phase,
 * cancel/retry) are unit-testable on the JVM.
 */
internal fun runeCatalogNodes(
    entries: List<CatalogEntry>,
    installed: Set<String>,
    busy: Set<String>,
    cancellable: Set<String>,
    phases: Map<String, String>,
    progress: Map<String, Float>,
    banner: String = "",
): List<RuneAppNode> {
    val children = mutableListOf<RuneAppNode>()
    children += RuneAppNode.text(
        "Single-click download and install for popular Yomitan format dictionaries."
    )
    if (banner.isNotEmpty()) {
        children += RuneAppNode.text(banner, style = "error")
    }
    for (entry in entries) {
        val isInstalled = entry.id in installed
        val isBusy = entry.id in busy
        val cardChildren = mutableListOf(
            RuneAppNode.text(entry.description),
            RuneAppNode.text(
                "${entry.sizeLabel()} · ${entry.license} · ${entry.source}", style = "caption"
            ),
        )
        when {
            isInstalled -> cardChildren += RuneAppNode(
                type = "chip", value = "Installed", selected = true, id = "installed:${entry.id}"
            )
            entry.recommended -> cardChildren += RuneAppNode(
                type = "chip", value = "Recommended", id = "recommended:${entry.id}"
            )
        }
        phases[entry.id]?.let { phase ->
            cardChildren += RuneAppNode(
                id = "progress:${entry.id}", type = "progress", title = phase,
                progress = progress[entry.id] ?: -1f,
            )
        }
        if (isBusy) {
            cardChildren += RuneAppNode.button(
                if (isInstalled) "catalog:remove:${entry.id}" else "catalog:install:${entry.id}",
                if (isInstalled) "Remove" else "Install",
                "filled",
            ).copy(disabled = true)
            if (entry.id in cancellable) {
                cardChildren += RuneAppNode.button(
                    "catalog:cancel:${entry.id}", "Cancel", "text"
                )
            }
        } else if (phases[entry.id]?.startsWith("Download unavailable") == true) {
            cardChildren += RuneAppNode.button(
                "catalog:install:${entry.id}", "Retry", "tonal"
            )
        } else if (isInstalled) {
            // A remove is destructive; the id opens the confirm card.
            cardChildren += RuneAppNode.button(
                "catalog:remove:${entry.id}", "Remove", "filled"
            )
        } else {
            cardChildren += RuneAppNode.button(
                "catalog:install:${entry.id}", "Install", "tonal"
            )
        }
        children += RuneAppNode.section(entry.name, "catalog:entry:${entry.id}", cardChildren)
    }
    return children
}

/**
 * The dictionary catalog, rendered as a Rune modal instead of a Material
 * dialog. Network fetch stays Kotlin (`HttpURLConnection`); database access,
 * verification and import go through the shared core facade.
 */
internal class RuneCatalogScreen(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onModal: (RuneAppNode?) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    private var entries: List<CatalogEntry> = emptyList()
    private var installed: Set<String> = emptySet()
    private val jobs = mutableMapOf<String, Job>()
    private val phases = mutableMapOf<String, String>()
    private val progress = mutableMapOf<String, Float>()
    private val busy = mutableSetOf<String>()
    private val cancellable = mutableSetOf<String>()
    private var banner = ""
    private var pendingRemove: CatalogEntry? = null
    private var active = false
    @Volatile private var lastDownloadUiAt = 0L
    @Volatile private var lastImportUiAt = 0L

    fun open() {
        active = true
        try {
            val json = BufferedInputStream(context.assets.open(DictionaryCatalog.ASSET))
                .use { it.readBytes().toString(Charsets.UTF_8) }
            entries = DictionaryCatalog.parse(json)
        } catch (t: Throwable) {
            active = false
            onStatus("Could not read the dictionary catalog: ${t.message}")
            return
        }
        scope.launch {
            try {
                refreshInstalled()
            } catch (t: Throwable) {
                Log.w(TAG, "catalog installed refresh failed", t)
                banner = "Could not read installed dictionaries: ${t.message}"
            }
            build()
        }
    }

    fun close() {
        if (!active) return
        active = false
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        phases.clear()
        progress.clear()
        busy.clear()
        cancellable.clear()
        pendingRemove = null
        onModal(null)
    }

    /** @return true when the id belongs to this screen. */
    fun handle(id: String): Boolean {
        when {
            id == "catalog:close" -> close()
            id == "catalog:confirmRemove" -> {
                val entry = pendingRemove
                pendingRemove = null
                if (entry != null) remove(entry)
            }
            id == "catalog:cancelRemove" -> {
                pendingRemove = null
                build()
            }
            id.startsWith("catalog:install:") -> {
                val entryId = id.removePrefix("catalog:install:")
                entries.firstOrNull { it.id == entryId }?.let { install(it) }
            }
            id.startsWith("catalog:remove:") -> {
                val entryId = id.removePrefix("catalog:remove:")
                entries.firstOrNull { it.id == entryId }?.let {
                    // Destructive, so confirm first, exactly like the old
                    // Material dialog did before it called remove().
                    pendingRemove = it
                    build()
                }
            }
            id.startsWith("catalog:cancel:") -> {
                jobs[id.removePrefix("catalog:cancel:")]?.cancel()
            }
            else -> return false
        }
        return true
    }

    private suspend fun refreshInstalled() {
        val installedRows = CoreDatabase.get(context).dictionaries()
            .map { InstalledDictionary(it.name, it.catalogId) }
        installed = DictionaryCatalog.installedIds(entries, installedRows)
    }

    private fun build() {
        // A cancelled download's `finally` still runs after the modal closes;
        // without this it would pop the catalog back onto the home screen.
        if (!active) return
        pendingRemove?.let { entry ->
            onModal(confirmRemove(entry))
            return
        }
        val children = runeCatalogNodes(
            entries = entries,
            installed = installed,
            busy = busy,
            cancellable = cancellable,
            phases = phases,
            progress = progress,
            banner = banner,
        )
        onModal(
            RuneAppNode(
                id = "catalog:close", type = "card", title = "Dictionary Catalog",
                children = listOf(
                    RuneAppNode.button("modal:close", "Close", "outlined"),
                    *children.toTypedArray(),
                ),
            )
        )
    }

    /** The confirmation the old Material dialog showed, as a Rune card. */
    private fun confirmRemove(entry: CatalogEntry): RuneAppNode =
        RuneAppNode(
            id = "catalog:cancelRemove", type = "card", title = "Remove Dictionary",
            compact = true,
            children = listOf(
                RuneAppNode.text(
                    "Delete '${entry.name}'? All of its entries and tags will be removed."
                ),
                RuneAppNode.button("catalog:confirmRemove", "Remove"),
                RuneAppNode.button("catalog:cancelRemove", "Cancel", "outlined"),
            ),
        )

    private fun install(entry: CatalogEntry) {
        if (jobs[entry.id]?.isActive == true) return
        busy += entry.id
        cancellable += entry.id
        lastDownloadUiAt = 0L
        lastImportUiAt = 0L
        phases[entry.id] = ImportProgress.download(0, entry.bytes, entry.fileName())
        progress[entry.id] = 0f
        build()
        jobs[entry.id] = scope.launch {
            val file: File?
            try {
                file = CatalogDownloads.download(context, entry) { written ->
                    postDownloadProgress(entry, written)
                }
                try {
                    cancellable -= entry.id
                    phases[entry.id] = ImportProgress.verify(entry.bytes, entry.fileName())
                    build()
                    val imported = withContext(NonCancellable) {
                        CoreDatabase.get(context).importZipFile(
                            file, builtIn = false, catalogId = entry.id
                        ) { n ->
                            postImportProgress(entry, n)
                        }
                    }
                    imported.getOrThrow()
                } finally {
                    file.delete()
                }
                banner = ""
                phases.remove(entry.id)
                progress.remove(entry.id)
                refreshInstalled()
            } catch (e: CancellationException) {
                phases.remove(entry.id)
                progress.remove(entry.id)
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Catalog import failed for ${entry.id}", e)
                phases[entry.id] = if (e.isConnectionFailure()) {
                    banner = "Download unavailable — no connection. Connect and tap Retry."
                    "Download unavailable — no connection"
                } else {
                    ImportProgress.failure(e.message)
                }
            } finally {
                busy -= entry.id
                cancellable -= entry.id
                jobs.remove(entry.id)
                build()
            }
        }
    }

    /**
     * Download progress arrives on the downloader's IO thread. Post it to the
     * activity scope so the model, Gson and RuneView are always touched on the
     * main thread, and throttle it: a 36 MB download otherwise queues hundreds
     * of full catalog rebuilds and janks the modal.
     */
    private fun postDownloadProgress(entry: CatalogEntry, written: Long) {
        val now = SystemClock.elapsedRealtime()
        val complete = entry.bytes > 0 && written >= entry.bytes
        if (!complete && now - lastDownloadUiAt < 100L) return
        lastDownloadUiAt = now
        scope.launch {
            if (entry.id !in cancellable) return@launch
            phases[entry.id] = ImportProgress.download(written, entry.bytes, entry.fileName())
            progress[entry.id] = if (entry.bytes > 0) {
                written.toFloat() / entry.bytes.toFloat()
            } else {
                -1f
            }
            build()
        }
    }

    /** Same main-thread/throttle rule for the importer's row-count callback. */
    private fun postImportProgress(entry: CatalogEntry, processed: Int) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastImportUiAt < 100L) return
        lastImportUiAt = now
        scope.launch {
            if (entry.id !in busy || entry.id in cancellable) return@launch
            phases[entry.id] = ImportProgress.importing(
                processed = processed, total = null, name = entry.name,
                indeterminate = true,
            )
            progress[entry.id] = -1f
            build()
        }
    }

    private fun remove(entry: CatalogEntry) {
        if (jobs[entry.id]?.isActive == true) return
        busy += entry.id
        phases[entry.id] = "Removing…"
        build()
        jobs[entry.id] = scope.launch {
            try {
                val removed = withContext(Dispatchers.IO) {
                    val db = CoreDatabase.get(context)
                    val metas = db.dictionaries()
                    val meta = metas.firstOrNull { it.catalogId == entry.id }
                        ?: metas.firstOrNull {
                            it.catalogId == null &&
                                DictionaryCatalog.baseTitle(it.name) == entry.title
                        }
                    if (meta == null) {
                        false
                    } else {
                        db.deleteDictionary(meta.id)
                        true
                    }
                }
                banner = ""
                if (removed) {
                    phases.remove(entry.id)
                    progress.remove(entry.id)
                    refreshInstalled()
                } else {
                    phases.remove(entry.id)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Catalog remove failed for ${entry.id}", e)
                phases[entry.id] = "Could not remove the dictionary."
            } finally {
                busy -= entry.id
                jobs.remove(entry.id)
                build()
            }
        }
    }

    private fun Throwable.isConnectionFailure(): Boolean =
        this is UnknownHostException || this is ConnectException ||
            this is SocketTimeoutException || this is SocketException

    private companion object {
        const val TAG = "RuneCatalog"
    }
}

/**
 * Pure builder for the manager modal. Covers enable/disable, priority arrows,
 * rename/remove availability, gloss rebuild and the loading/busy progress rows
 * without Android so the states are unit-testable.
 */
internal fun runeManagerCard(
    dictionaries: List<DictionaryMeta>,
    pendingDelete: DictionaryMeta?,
    loading: Boolean,
    busyLabel: String,
    status: String,
): RuneAppNode {
    if (pendingDelete != null) {
        return RuneAppNode(
            // The card's own close control cancels, it does not dismiss
            // the whole manager.
            id = "manager:cancel", type = "card", title = "Remove Dictionary",
            compact = true,
            children = listOf(
                RuneAppNode.text(
                    "Delete '${pendingDelete.name}'? All of its entries and tags will be removed."
                ),
                RuneAppNode.button("manager:confirm", "Remove"),
                RuneAppNode.button("manager:cancel", "Cancel", "outlined"),
            ),
        )
    }
    val busy = busyLabel.isNotEmpty()
    val controlsDisabled = loading || busy
    val children = mutableListOf<RuneAppNode>()
    children += RuneAppNode.text(
        "Toggle a dictionary to include it in lookups, re-order with the arrows, " +
            "rename or remove it."
    )
    children += RuneAppNode.button("manager:installZip", "Install .zip", "tonal")
        .copy(disabled = controlsDisabled)
    children += RuneAppNode.button("manager:gloss", "Rebuild English gloss index", "outlined")
        .copy(disabled = controlsDisabled)
    if (status.isNotEmpty()) {
        children += RuneAppNode.text(status, "caption")
    }
    if (loading) {
        children += RuneAppNode(
            id = "manager:loading", type = "progress", title = "Loading dictionaries…",
            progress = -1f,
        )
    }
    if (busy) {
        children += RuneAppNode(
            id = "manager:progress", type = "progress", title = busyLabel, progress = -1f,
        )
    }
    if (dictionaries.isEmpty() && !loading) {
        children += RuneAppNode.text("No dictionaries installed yet.", "caption")
    }
    dictionaries.forEachIndexed { index, dict ->
        children += RuneAppNode.section(
            title = if (dict.builtIn) "${dict.name} (bundled)" else dict.name,
            id = "manager:entry:${dict.id}",
            children = listOf(
                RuneAppNode.text(
                    "${if (dict.enabled) "Enabled" else "Disabled"} · priority ${dict.priority}" +
                        " · ${if (dict.glossIndexed) "gloss indexed" else "gloss not indexed"}",
                    "caption",
                ),
                RuneAppNode.switch("manager:enabled:${dict.id}", "Enabled", dict.enabled)
                    .copy(disabled = controlsDisabled),
                RuneAppNode.button("manager:up:${dict.id}", "↑", "outlined")
                    .copy(disabled = controlsDisabled || index == 0),
                RuneAppNode.button("manager:down:${dict.id}", "↓", "outlined")
                    .copy(disabled = controlsDisabled || index == dictionaries.lastIndex),
                RuneAppNode.button("manager:rename:${dict.id}", "Rename", "outlined")
                    .copy(disabled = controlsDisabled || dict.builtIn),
                RuneAppNode.button("manager:delete:${dict.id}", "Remove", "outlined")
                    .copy(disabled = controlsDisabled || dict.builtIn),
            ),
        )
    }
    return RuneAppNode(
        id = "manager:close", type = "card", title = "Dictionary Manager",
        children = children,
    )
}

/**
 * The installed-dictionary manager as a Rune modal. Enable/disable, reorder,
 * rename, remove and gloss rebuild all go through the shared core database;
 * the local .zip picker and the text-entry prompt stay on the Activity/host.
 */
internal class RuneManagerScreen(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onModal: (RuneAppNode?) -> Unit,
    private val onInstallZip: () -> Unit,
) {
    private var dictionaries: MutableList<DictionaryMeta> = mutableListOf()
    private var pendingDelete: DictionaryMeta? = null
    private var loading = true
    private var busyLabel = ""
    private var status = ""
    private var active = false

    fun open() {
        active = true
        pendingDelete = null
        loading = true
        busyLabel = ""
        status = ""
        reload()
    }

    fun close() {
        if (!active) return
        active = false
        pendingDelete = null
        busyLabel = ""
        onModal(null)
    }

    fun handle(id: String): Boolean {
        if (loading || busyLabel.isNotEmpty()) {
            if (id == "manager:close") {
                close()
                return true
            }
            if (id == "manager:cancel") {
                pendingDelete = null
                build()
                return true
            }
            return id.startsWith("manager:")
        }
        when {
            id == "manager:close" -> close()
            id == "manager:installZip" -> {
                close()
                onInstallZip()
            }
            id == "manager:confirm" -> {
                val dict = pendingDelete
                pendingDelete = null
                if (dict != null) delete(dict) else build()
            }
            id == "manager:cancel" -> {
                pendingDelete = null
                build()
            }
            id == "manager:gloss" -> rebuildGlossIndex()
            id.startsWith("manager:enabled:") -> {
                val dict = dictionaryFromAction(id, "manager:enabled:") ?: return true
                setEnabled(dict)
            }
            id.startsWith("manager:rename:") -> {
                val dict = dictionaryFromAction(id, "manager:rename:") ?: return true
                promptRename(dict)
            }
            id.startsWith("manager:delete:") -> {
                val dict = dictionaryFromAction(id, "manager:delete:") ?: return true
                if (dict.builtIn) {
                    status = "Bundled dictionaries cannot be removed"
                    build()
                } else {
                    pendingDelete = dict
                    build()
                }
            }
            id.startsWith("manager:up:") || id.startsWith("manager:down:") -> {
                val dictId = id.substringAfterLast(':').toIntOrNull() ?: return true
                move(dictId, up = id.contains(":up:"))
            }
            else -> return false
        }
        return true
    }

    private fun dictionaryFromAction(id: String, prefix: String): DictionaryMeta? {
        val dictId = id.removePrefix(prefix).toIntOrNull() ?: return null
        return dictionaries.firstOrNull { it.id == dictId }
    }

    private fun reload() {
        loading = true
        build()
        scope.launch {
            val loaded = try {
                CoreDatabase.get(context).dictionaries()
            } catch (t: Throwable) {
                Log.w(TAG, "dictionary list failed", t)
                status = "Could not load dictionaries: ${t.message}"
                emptyList()
            }
            if (!active) return@launch
            dictionaries = loaded.toMutableList()
            loading = false
            build()
        }
    }

    private fun move(dictId: Int, up: Boolean) {
        val from = dictionaries.indexOfFirst { it.id == dictId }
        val to = if (up) from - 1 else from + 1
        if (from < 0 || to !in dictionaries.indices) return
        val item = dictionaries.removeAt(from)
        dictionaries.add(to, item)
        val snapshot = dictionaries.toList()
        build()
        scope.launch {
            try {
                val db = CoreDatabase.get(context)
                snapshot.forEachIndexed { index, dict ->
                    db.updateDictionaryPriority(dict.id, index)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "priority update failed", t)
                status = "Could not save dictionary order: ${t.message}"
            }
            if (active) reload()
        }
    }

    private fun setEnabled(dict: DictionaryMeta) {
        val next = !dict.enabled
        busyLabel = "Updating ${dict.name}…"
        build()
        scope.launch {
            try {
                CoreDatabase.get(context).setDictionaryEnabled(dict.id, next)
                status = "${dict.name} ${if (next) "enabled" else "disabled"}"
            } catch (t: Throwable) {
                Log.w(TAG, "enable toggle failed for ${dict.id}", t)
                status = "Could not update ${dict.name}: ${t.message}"
            }
            busyLabel = ""
            if (active) reload()
        }
    }

    private fun delete(dict: DictionaryMeta) {
        busyLabel = "Removing ${dict.name}…"
        build()
        scope.launch {
            try {
                CoreDatabase.get(context).deleteDictionary(dict.id)
                status = "Removed ${dict.name}"
            } catch (t: Throwable) {
                Log.w(TAG, "delete failed for ${dict.id}", t)
                status = "Could not remove ${dict.name}: ${t.message}"
            }
            busyLabel = ""
            if (active) reload()
        }
    }

    private fun promptRename(dict: DictionaryMeta) {
        val input = android.widget.EditText(context).apply {
            setText(dict.name)
            setSelection(text.length)
            hint = "Dictionary name"
        }
        val dialog = android.app.AlertDialog.Builder(context)
            .setTitle("Rename Dictionary")
            .setView(input)
            .setPositiveButton("Rename", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    input.error = "Name cannot be empty"
                } else if (name == dict.name) {
                    dialog.dismiss()
                } else {
                    dialog.dismiss()
                    rename(dict, name)
                }
            }
        }
        dialog.show()
    }

    private fun rename(dict: DictionaryMeta, name: String) {
        busyLabel = "Renaming ${dict.name}…"
        build()
        scope.launch {
            try {
                CoreDatabase.get(context).updateDictionaryName(dict.id, name)
                status = "Renamed to $name"
            } catch (t: Throwable) {
                Log.w(TAG, "rename failed for ${dict.id}", t)
                status = "Could not rename ${dict.name}: ${t.message}"
            }
            busyLabel = ""
            if (active) reload()
        }
    }

    private fun rebuildGlossIndex() {
        busyLabel = "Rebuilding English gloss index…"
        build()
        scope.launch {
            try {
                CoreDatabase.get(context).rebuildGlossIndex()
                status = "English gloss index rebuilt"
            } catch (t: Throwable) {
                Log.w(TAG, "gloss rebuild failed", t)
                status = "Could not rebuild gloss index: ${t.message}"
            }
            busyLabel = ""
            if (active) reload()
        }
    }

    private fun build() {
        if (!active) return
        onModal(runeManagerCard(dictionaries, pendingDelete, loading, busyLabel, status))
    }

    private companion object {
        const val TAG = "RuneManager"
    }
}
