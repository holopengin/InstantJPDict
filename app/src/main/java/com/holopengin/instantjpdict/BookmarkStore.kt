package com.holopengin.instantjpdict

import android.content.Context
import com.holopengin.instantjpdict.data.Bookmark
import com.holopengin.instantjpdict.data.CoreDatabase
import com.holopengin.instantjpdict.util.BookmarkCandidate
import com.holopengin.instantjpdict.util.BookmarkKey

/**
 * #67: the bookmark set the popup can read synchronously.
 *
 * The overlay builds its dictionary panel on the main thread, so the saved
 * headword keys are mirrored in memory: loaded through the shared core handle
 * ([refresh], called by [OverlayEnvironment.prepare]) and kept in step by
 * [toggle]/[remove]. The shared SQLite bookmark table is the source of truth.
 */
object BookmarkStore {
    private val keys = mutableSetOf<BookmarkKey>()

    fun isBookmarked(key: BookmarkKey): Boolean = synchronized(keys) { key in keys }

    /** Rebuild the mirror from an already-loaded list. */
    fun replace(rows: List<Bookmark>) {
        synchronized(keys) {
            keys.clear()
            keys.addAll(rows.map { it.key })
        }
    }

    suspend fun refresh(context: Context) {
        replace(CoreDatabase.get(context).bookmarks(newestFirst = false))
    }

    /**
     * Toggle [candidate] in the shared bookmark table and update the mirror.
     * @return true when the headword is now bookmarked.
     */
    suspend fun toggle(context: Context, candidate: BookmarkCandidate): Boolean {
        val saved = CoreDatabase.get(context).toggleBookmark(candidate)
        val key = candidate.key
        synchronized(keys) {
            if (saved) keys.add(key) else keys.remove(key)
        }
        return saved
    }

    /** Remove a saved headword from the shared table and the mirror. */
    suspend fun remove(context: Context, key: BookmarkKey): Boolean {
        val removed = CoreDatabase.get(context).removeBookmark(key)
        synchronized(keys) { keys.remove(key) }
        return removed
    }
}
