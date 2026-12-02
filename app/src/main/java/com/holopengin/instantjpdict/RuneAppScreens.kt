package com.holopengin.instantjpdict

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.holopengin.instantjpdict.data.AppDatabase
import com.holopengin.instantjpdict.data.DictionaryDownloader
import com.holopengin.instantjpdict.data.DictionaryImporter
import com.holopengin.instantjpdict.data.DictionaryMeta
import com.holopengin.instantjpdict.data.GlossIndexer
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
 * The dictionary catalog, rendered as a Rune modal instead of a Material
 * dialog. Everything that touches the network, Room or the importer is the
 * same Kotlin code the dialog used; only the list surface moved.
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
            onStatus("Could not read the dictionary catalog: ${t.message}")
            return
        }
        scope.launch {
            refreshInstalled()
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
        val installedRows = withContext(Dispatchers.IO) {
            AppDatabase.getDatabase(context).dictionaryDao().getAllDictionaries()
                .map { InstalledDictionary(it.name, it.catalogId) }
        }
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
        phases[entry.id] = ImportProgress.verify(entry.bytes, entry.fileName())
        progress[entry.id] = -1f
        build()
        jobs[entry.id] = scope.launch {
            val downloader = DictionaryDownloader(context)
            val importer = DictionaryImporter(context)
            val file: File?
            try {
                file = downloader.download(entry) { written ->
                    postDownloadProgress(entry, written)
                }
                try {
                    cancellable -= entry.id
                    phases[entry.id] = ImportProgress.verify(entry.bytes, entry.fileName())
                    build()
                    val imported = withContext(NonCancellable) {
                        importer.importZip(
                            Uri.fromFile(file), entry.name, catalogId = entry.id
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
                    val dao = AppDatabase.getDatabase(context).dictionaryDao()
                    val metas = dao.getAllDictionaries()
                    val meta = metas.firstOrNull { it.catalogId == entry.id }
                        ?: metas.firstOrNull {
                            it.catalogId == null &&
                                DictionaryCatalog.baseTitle(it.name) == entry.title
                        }
                    if (meta == null) {
                        false
                    } else {
                        dao.deleteEntriesForDictionary(meta.id)
                        dao.deleteGlossesForDictionary(meta.id)
                        dao.deleteTagsForDictionary(meta.id)
                        dao.deleteDictionary(meta.id)
                        GlossIndexer.rebuild(AppDatabase.getDatabase(context))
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
 * The installed-dictionary manager as a Rune modal. Reorder and delete mirror
 * the RecyclerView manager; the local .zip picker stays on the Activity.
 */
internal class RuneManagerScreen(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onModal: (RuneAppNode?) -> Unit,
    private val onInstallZip: () -> Unit,
) {
    private var dictionaries: MutableList<DictionaryMeta> = mutableListOf()
    private var pendingDelete: DictionaryMeta? = null
    private var active = false

    fun open() {
        active = true
        scope.launch {
            reload()
            build()
        }
    }

    fun close() {
        if (!active) return
        active = false
        pendingDelete = null
        onModal(null)
    }

    fun handle(id: String): Boolean {
        when {
            id == "manager:close" -> close()
            id == "manager:installZip" -> {
                close()
                onInstallZip()
            }
            id == "manager:confirm" -> {
                val dict = pendingDelete
                pendingDelete = null
                if (dict != null) delete(dict)
            }
            id == "manager:cancel" -> {
                pendingDelete = null
                build()
            }
            id.startsWith("manager:delete:") -> {
                val dict = dictionaries.firstOrNull {
                    "manager:delete:${it.id}" == id
                }
                if (dict != null) {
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

    private suspend fun reload() {
        dictionaries = withContext(Dispatchers.IO) {
            AppDatabase.getDatabase(context).dictionaryDao().getAllDictionaries()
                .filterNot { it.builtIn }.toMutableList()
        }
    }

    private fun move(dictId: Int, up: Boolean) {
        val from = dictionaries.indexOfFirst { it.id == dictId }
        val to = if (up) from - 1 else from + 1
        if (from < 0 || to !in dictionaries.indices) return
        val item = dictionaries.removeAt(from)
        dictionaries.add(to, item)
        scope.launch {
            withContext(Dispatchers.IO) {
                val dao = AppDatabase.getDatabase(context).dictionaryDao()
                dictionaries.forEachIndexed { index, dict -> dao.updatePriority(dict.id, index) }
            }
            build()
        }
        build()
    }

    private fun delete(dict: DictionaryMeta) {
        scope.launch {
            withContext(Dispatchers.IO) {
                val dao = AppDatabase.getDatabase(context).dictionaryDao()
                dao.deleteEntriesForDictionary(dict.id)
                dao.deleteGlossesForDictionary(dict.id)
                dao.deleteTagsForDictionary(dict.id)
                dao.deleteDictionary(dict.id)
                GlossIndexer.rebuild(AppDatabase.getDatabase(context))
            }
            reload()
            build()
        }
        build()
    }

    private fun buildConfirm() {
        val dict = pendingDelete ?: return
        onModal(
            RuneAppNode(
                // The card's own close control cancels, it does not dismiss
                // the whole manager.
                id = "manager:cancel", type = "card", title = "Remove Dictionary",
                compact = true,
                children = listOf(
                    RuneAppNode.text(
                        "Delete '${dict.name}'? All of its entries and tags will be removed."
                    ),
                    RuneAppNode.button("manager:confirm", "Remove"),
                    RuneAppNode.button("manager:cancel", "Cancel", "outlined"),
                ),
            )
        )
    }

    private fun build() {
        if (!active) return
        pendingDelete?.let {
            buildConfirm()
            return
        }
        val children = mutableListOf(
            RuneAppNode.text(
                "Use the arrows to re-order the dictionaries. Remove deletes a dictionary."
            ),
            RuneAppNode.button("manager:installZip", "Install .zip", "tonal"),
            RuneAppNode.button("modal:close", "Close", "outlined"),
        )
        if (dictionaries.isEmpty()) {
            children += RuneAppNode.text("No dictionaries installed yet.")
        }
        dictionaries.forEachIndexed { index, dict ->
            children += RuneAppNode.section(
                title = dict.name, id = "manager:entry:${dict.id}",
                children = listOf(
                    RuneAppNode.button("manager:up:${dict.id}", "↑", "outlined")
                        .copy(disabled = index == 0),
                    RuneAppNode.button("manager:down:${dict.id}", "↓", "outlined")
                        .copy(disabled = index == dictionaries.lastIndex),
                    RuneAppNode.button("manager:delete:${dict.id}", "Remove", "outlined"),
                ),
            )
        }
        onModal(
            RuneAppNode(
                id = "manager:close", type = "card", title = "Dictionary Manager",
                children = children,
            )
        )
    }
}
