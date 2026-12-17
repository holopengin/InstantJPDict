package com.holopengin.instantjpdict.data

import android.content.Context
import com.holopengin.instantjpdict.util.CatalogEntry
import com.holopengin.instantjpdict.util.DictionaryDownload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * #71: fetches a catalog entry to the app cache and verifies it through the
 * shared Rust `verify_file` (via [DictionaryDownload.writeVerified]).
 *
 * The HTTP transport stays `HttpURLConnection` — the one client the platform
 * already ships — while the integrity check (size + SHA-256 + delete on
 * mismatch) is the single shared implementation in `jpdict_core`.
 */
object CatalogDownloads {

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    suspend fun download(
        context: Context,
        entry: CatalogEntry,
        onProgress: (Long) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        val url = entry.url
            ?: throw IOException("${entry.name} has no download URL")
        val dest = File.createTempFile("dictionary-${entry.id}-", ".zip", context.cacheDir)
        try {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "InstantJPDict/1.0 (dictionary catalog)")
            }
            try {
                connection.connect()
                val code = connection.responseCode
                if (code !in 200..299) {
                    throw IOException("Server returned HTTP $code for ${entry.name}")
                }
                connection.inputStream.use { input ->
                    DictionaryDownload.writeVerified(
                        input, dest, entry.bytes, entry.sha256, onProgress,
                    )
                }
            } finally {
                connection.disconnect()
            }
            dest
        } catch (t: Throwable) {
            dest.delete()
            throw t
        }
    }
}
