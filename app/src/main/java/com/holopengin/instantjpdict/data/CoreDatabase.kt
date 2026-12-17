package com.holopengin.instantjpdict.data

import android.content.Context
import android.net.Uri
import android.util.Log
import com.holopengin.instantjpdict.FormattedEntry
import com.holopengin.instantjpdict.FormattedEntryJson
import com.holopengin.instantjpdict.util.BookmarkCandidate
import com.holopengin.instantjpdict.util.BookmarkKey
import com.holopengin.instantjpdict.util.Deinflector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nav_graph_core.BookmarkCandidateRecord
import uniffi.nav_graph_core.BookmarkRow
import uniffi.nav_graph_core.DictionaryEntryRow
import uniffi.nav_graph_core.DictionaryHandle
import uniffi.nav_graph_core.DictionaryMetaRow
import uniffi.nav_graph_core.ImportProgressCallback
import uniffi.nav_graph_core.ImportProgressRecord
import uniffi.nav_graph_core.LookupOutcomeRecord
import java.io.File
import java.io.IOException

/** A shared-core lookup outcome decoded into the Kotlin presentation model. */
data class CoreLookupOutcome(
    val maxLen: Int,
    val entries: List<FormattedEntry>,
)

/**
 * Kotlin facade over the shared Rust `DictionaryHandle` (SQLite via bundled
 * `rusqlite`) and the shared Rust lookup/gloss/bookmark/import operations.
 *
 * The app's single database is `filesDir/instant_jp_dict.db`; every DB operation
 * crosses into `jpdict_core`, so there is no Kotlin schema or ranking/formatting
 * implementation left. Long work runs on [Dispatchers.IO].
 */
class CoreDatabase(val handle: DictionaryHandle) {

    private val glossScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var glossJob: Job? = null

    // ── Dictionary list / manager ─────────────────────────────────────────────

    suspend fun dictionaries(): List<DictionaryMeta> = withContext(Dispatchers.IO) {
        handle.allDictionaries().map { it.toMeta() }
    }

    suspend fun dictionaryNames(): Map<Int, String> = withContext(Dispatchers.IO) {
        handle.dictionaryNames().associate { it.id.toInt() to it.name }
    }

    suspend fun findDictionaryByName(name: String): DictionaryMeta? = withContext(Dispatchers.IO) {
        handle.findDictionaryByName(name)?.toMeta()
    }

    suspend fun insertDictionary(
        name: String,
        priority: Int,
        builtIn: Boolean = false,
        catalogId: String? = null,
    ): Int = withContext(Dispatchers.IO) {
        handle.insertDictionary(name, priority, builtIn, catalogId).toInt()
    }

    suspend fun deleteDictionary(id: Int) = withContext(Dispatchers.IO) {
        handle.deleteDictionary(id.toLong())
    }

    suspend fun deleteDictionaryByName(name: String) = withContext(Dispatchers.IO) {
        handle.deleteDictionaryByName(name)
    }

    suspend fun updateDictionaryName(id: Int, name: String) = withContext(Dispatchers.IO) {
        handle.updateDictionaryName(id.toLong(), name)
    }

    suspend fun updateDictionaryPriority(id: Int, priority: Int) = withContext(Dispatchers.IO) {
        handle.updateDictionaryPriority(id.toLong(), priority)
    }

    suspend fun setDictionaryEnabled(id: Int, enabled: Boolean) = withContext(Dispatchers.IO) {
        handle.setDictionaryEnabled(id.toLong(), enabled)
    }

    suspend fun setDictionaryBuiltIn(id: Int, builtIn: Boolean) = withContext(Dispatchers.IO) {
        handle.setDictionaryBuiltIn(id.toLong(), builtIn)
    }

    suspend fun hasBuiltIn(): Boolean = withContext(Dispatchers.IO) {
        handle.hasBuiltIn()
    }

    suspend fun maxPriority(): Int? = withContext(Dispatchers.IO) {
        handle.getMaxPriority()
    }

    suspend fun entryCount(): Long = withContext(Dispatchers.IO) {
        handle.entryCount()
    }

    suspend fun findByTexts(texts: List<String>): List<DictionaryEntry> = withContext(Dispatchers.IO) {
        handle.findByTexts(texts).map { it.toEntry() }
    }

    // ── Import / bundled / verify ─────────────────────────────────────────────

    /**
     * Copy a SAF zip to a unique cache temp file and hand its path to the shared
     * importer. The shared importer owns title replacement/idempotency; the temp
     * file is always deleted.
     */
    suspend fun importZip(
        context: Context,
        uri: Uri,
        catalogId: String? = null,
        onProgress: (Int) -> Unit = {},
    ): Result<Int> {
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            val temp = try {
                File.createTempFile("dictionary-", ".zip", appContext.cacheDir)
            } catch (t: Throwable) {
                return@withContext Result.failure(t)
            }
            try {
                val input = appContext.contentResolver.openInputStream(uri)
                    ?: return@withContext Result.failure(IOException("Failed to open input stream"))
                input.use { source ->
                    temp.outputStream().use { out -> source.copyTo(out) }
                }
                importZipFile(temp, builtIn = false, catalogId = catalogId, onProgress = onProgress)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(TAG, "import from $uri failed", t)
                Result.failure(t)
            } finally {
                temp.delete()
            }
        }
    }

    /** Import a local zip path (already copied/verified by the caller). */
    suspend fun importZipFile(
        file: File,
        builtIn: Boolean = false,
        catalogId: String? = null,
        onProgress: (Int) -> Unit = {},
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val callback = object : ImportProgressCallback {
                override fun onProgress(progress: ImportProgressRecord) {
                    onProgress(progress.entriesImported.toInt())
                }
            }
            val count = handle.importZip(
                file.absolutePath,
                builtIn,
                catalogId,
                callback,
            )
            Result.success(count.toInt())
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.e(TAG, "import from ${file.absolutePath} failed", t)
            Result.failure(t)
        }
    }

    /**
     * Materialise the APK's bundled dictionaries under `filesDir/dictionaries/`
     * and call the shared `ensure_bundled_dictionaries` (idempotent; never
     * replaces a user-installed copy of the same title family).
     */
    suspend fun ensureBundledDictionaries(context: Context): Result<Int> {
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            try {
                val dir = File(appContext.filesDir, BUNDLED_DIR).apply { mkdirs() }
                val zip = File(dir, BUNDLED_ZIP)
                if (!zip.isFile) {
                    materialiseAsset(appContext, BUNDLED_ASSET, zip)
                }
                // Optional provenance sidecar beside the materialised zip.
                val provenance = File(dir, "PROVENANCE.txt")
                if (!provenance.isFile) {
                    runCatching {
                        appContext.assets.open("dictionaries/PROVENANCE.txt").use { input ->
                            provenance.outputStream().use { input.copyTo(it) }
                        }
                    }
                }
                Result.success(handle.ensureBundledDictionaries(dir.absolutePath).toInt())
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(TAG, "bundled dictionary install failed", t)
                Result.failure(t)
            }
        }
    }

    private fun materialiseAsset(context: Context, assetPath: String, dest: File) {
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        context.assets.open(assetPath).use { input ->
            tmp.outputStream().use { out -> input.copyTo(out) }
        }
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
    }

    // ── Lookup & EN→JP gloss search ───────────────────────────────────────────

    suspend fun lookupTermWithKanji(
        activeAllChars: List<String>,
        globalIdx: Int,
        followingText: String,
        deinflector: Deinflector,
    ): CoreLookupOutcome? = withContext(Dispatchers.IO) {
        handle.lookupTermWithKanji(
            activeAllChars,
            globalIdx.toLong(),
            followingText,
            deinflector.inner,
        )?.toOutcome()
    }

    suspend fun lookupTerm(
        activeAllChars: List<String>,
        globalIdx: Int,
        followingText: String,
        deinflector: Deinflector,
    ): CoreLookupOutcome? = withContext(Dispatchers.IO) {
        handle.lookupTerm(
            activeAllChars,
            globalIdx.toLong(),
            followingText,
            deinflector.inner,
        )?.toOutcome()
    }

    suspend fun lookupText(deinflector: Deinflector, text: String): CoreLookupOutcome? =
        withContext(Dispatchers.IO) {
            handle.lookupText(deinflector.inner, text)?.toOutcome()
        }

    suspend fun lookupJapaneseText(deinflector: Deinflector, text: String): CoreLookupOutcome? =
        withContext(Dispatchers.IO) {
            handle.lookupJapaneseText(deinflector.inner, text)?.toOutcome()
        }

    suspend fun lookupDefinitionText(query: String): List<FormattedEntry> =
        withContext(Dispatchers.IO) {
            FormattedEntryJson.decodeEntries(handle.lookupDefinitionText(query))
        }

    suspend fun searchDefinitions(query: String, limit: Int = 0): List<FormattedEntry> =
        withContext(Dispatchers.IO) {
            val effectiveLimit = if (limit > 0) limit.toLong() else 0L
            FormattedEntryJson.decodeEntries(handle.searchDefinitions(query, effectiveLimit))
        }

    private fun LookupOutcomeRecord.toOutcome(): CoreLookupOutcome = CoreLookupOutcome(
        maxLen = maxLen.toInt(),
        entries = FormattedEntryJson.decodeEntries(matchesJson),
    )

    // ── Gloss index ───────────────────────────────────────────────────────────

    suspend fun glossIndexPending(): Boolean = withContext(Dispatchers.IO) {
        handle.glossIndexPending()
    }

    suspend fun ensureGlossIndexed(
        progress: ((ImportProgressRecord) -> Unit)? = null,
    ): Int = withContext(Dispatchers.IO) {
        val callback = progress?.let { report ->
            object : ImportProgressCallback {
                override fun onProgress(progress: ImportProgressRecord) {
                    report(progress)
                }
            }
        }
        handle.ensureGlossIndexed(callback).toInt()
    }

    suspend fun rebuildGlossIndex() = withContext(Dispatchers.IO) {
        handle.rebuildGlossIndex()
    }

    /** Background one-time gloss build, mirroring the old GlossIndexer trigger. */
    fun requestGlossIndex() {
        if (glossJob?.isActive == true) return
        synchronized(this) {
            if (glossJob?.isActive == true) return
            glossJob = glossScope.launch {
                try {
                    ensureGlossIndexed()
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    Log.e(TAG, "English gloss index build failed", t)
                }
            }
        }
    }

    fun isGlossIndexing(): Boolean = glossJob?.isActive == true

    // ── Bookmarks ─────────────────────────────────────────────────────────────

    suspend fun bookmarks(newestFirst: Boolean): List<Bookmark> = withContext(Dispatchers.IO) {
        handle.listBookmarks(newestFirst).map { it.toBookmark() }
    }

    suspend fun toggleBookmark(candidate: BookmarkCandidate): Boolean =
        withContext(Dispatchers.IO) {
            handle.toggleBookmark(
                BookmarkCandidateRecord(
                    kanji = candidate.kanji,
                    reading = candidate.reading,
                    dictionaryName = candidate.dictionaryName,
                    definitionsText = candidate.definitionsText,
                )
            )
        }

    suspend fun isBookmarked(key: BookmarkKey): Boolean = withContext(Dispatchers.IO) {
        handle.isBookmarked(key.kanji, key.reading, key.dictionaryName)
    }

    suspend fun removeBookmark(key: BookmarkKey): Boolean = withContext(Dispatchers.IO) {
        handle.removeBookmark(key.kanji, key.reading, key.dictionaryName)
    }

    suspend fun bookmarksCsv(newestFirst: Boolean): String = withContext(Dispatchers.IO) {
        handle.bookmarksCsv(newestFirst)
    }

    // ── Row conversion ────────────────────────────────────────────────────────

    private fun DictionaryEntryRow.toEntry() = DictionaryEntry(
        id = id.toInt(),
        kanji = kanji,
        reading = reading,
        definitions = definitions,
        rules = rules,
        popularity = popularity,
        dictionaryId = dictionaryId.toInt(),
        onyomi = onyomi,
        kunyomi = kunyomi,
        jlpt = jlpt,
    )

    private fun DictionaryMetaRow.toMeta() = DictionaryMeta(
        id = id.toInt(),
        name = name,
        priority = priority,
        enabled = enabled,
        builtIn = builtIn,
        catalogId = catalogId,
        glossIndexed = glossIndexed,
    )

    private fun BookmarkRow.toBookmark() = Bookmark(
        id = id,
        kanji = kanji,
        reading = reading,
        dictionaryName = dictionaryName,
        definitionsText = definitionsText,
        createdAt = createdAt,
    )

    companion object {
        private const val TAG = "CoreDatabase"
        const val DB_FILE = "instant_jp_dict.db"
        const val BUNDLED_DIR = "dictionaries"
        const val BUNDLED_ZIP = "kanjium_pitch_accents.zip"
        const val BUNDLED_ASSET = "dictionaries/kanjium_pitch_accents.zip"

        @Volatile
        private var instance: CoreDatabase? = null

        fun get(context: Context): CoreDatabase {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                val appContext = context.applicationContext
                val dataDir = appContext.filesDir
                if (!dataDir.exists()) dataDir.mkdirs()
                val dbFile = File(dataDir, DB_FILE)
                dbFile.parentFile?.mkdirs()
                val opened = CoreDatabase(DictionaryHandle.open(dbFile.absolutePath))
                instance = opened
                return opened
            }
        }
    }
}
