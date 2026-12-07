package com.holopengin.instantjpdict

/**
 * JNI bridge for the ordinary-app-UI mode of the shared `rune_overlay` cdylib.
 *
 * Rune registers `dev.rune.RuneView`'s native methods per loaded library and its
 * Android host keeps a single live view, so the app port shares the overlay's
 * library rather than shipping a second cdylib. [setHost] must be called
 * immediately before the [dev.rune.RuneView] is constructed: `nativeInit` picks
 * the AppSpec and records the epoch then.
 *
 * The epoch scopes the process-wide Rust queues and handles: a paused or stale
 * host can neither drain the foreground host's actions nor write its state.
 */
internal object RuneAppBridge {
    const val LIBRARY = "rune_overlay"
    const val MODE_OVERLAY = 0
    const val MODE_APP = 1

    init {
        System.loadLibrary(LIBRARY)
    }

    fun setHost(epoch: Long, mode: Int) = nativeSetHost(epoch, mode)

    fun setState(epoch: Long, json: String) = nativeSetState(epoch, json)

    fun takeAction(epoch: Long): String? = nativeTakeAction(epoch)

    private external fun nativeSetHost(epoch: Long, mode: Int)
    private external fun nativeSetState(epoch: Long, json: String)
    private external fun nativeTakeAction(epoch: Long): String?
}
