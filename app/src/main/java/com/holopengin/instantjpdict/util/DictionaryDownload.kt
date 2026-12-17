package com.holopengin.instantjpdict.util

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import uniffi.nav_graph_core.CoreException
import uniffi.nav_graph_core.verifyFile
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * #71: the integrity-checked write at the centre of a catalog download.
 *
 * The download stream is copied to a temp file, then the shared Rust core's
 * `verify_file` checks the pinned byte size and SHA-256 (and deletes the file
 * on mismatch). The old Kotlin SHA-256 implementation is gone; both platforms
 * run one verifier.
 */
object DictionaryDownload {

    private const val BUFFER = 64 * 1024

    /**
     * Streams [source] into [dest] and verifies the result against
     * [expectedBytes] and [expectedSha256] (lowercase hex) through the shared
     * core. Calls [onProgress] with the number of bytes written so far.
     *
     * Cancellation is cooperative: the caller must be inside a live coroutine,
     * and a cancelled one aborts the copy (and deletes [dest]) at the next
     * chunk.
     *
     * @throws IOException when the size or hash does not match, or the write
     *   fails. The exception message names which check failed.
     */
    suspend fun writeVerified(
        source: InputStream,
        dest: File,
        expectedBytes: Long,
        expectedSha256: String,
        onProgress: (Long) -> Unit = {},
    ) {
        try {
            var written = 0L
            dest.outputStream().buffered().use { out ->
                val buffer = ByteArray(BUFFER)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = source.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    written += read
                    onProgress(written)
                }
            }
            try {
                verifyFile(dest.absolutePath, expectedBytes, expectedSha256)
            } catch (e: CoreException) {
                throw IOException(e.message ?: "Download verification failed — discarded", e)
            }
        } catch (t: Throwable) {
            dest.delete()
            throw t
        }
    }
}
