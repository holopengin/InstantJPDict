package com.holopengin.instantjpdict

/**
 * JNI bridge for the ordinary-app-UI mode of the shared `rune_overlay` cdylib.
 *
 * Rune registers `dev.rune.RuneView`'s native methods per loaded library and its
 * Android host keeps a single live view, so the app port shares the overlay's
 * library rather than shipping a second cdylib. [setMode] must be called before
 * the [dev.rune.RuneView] is constructed: `nativeInit` picks the AppSpec then.
 */
internal object RuneAppBridge {
    const val LIBRARY = "rune_overlay"
    const val MODE_OVERLAY = 0
    const val MODE_APP = 1

    init {
        System.loadLibrary(LIBRARY)
    }

    fun setMode(mode: Int) = nativeSetMode(mode)

    fun setAppMode() = setMode(MODE_APP)

    /** The accessibility/share hosts use the same library and must select their mode. */
    fun setOverlayMode() = setMode(MODE_OVERLAY)

    fun setState(json: String) = nativeSetState(json)

    fun takeAction(): String? = nativeTakeAction()

    private external fun nativeSetMode(mode: Int)
    private external fun nativeSetState(json: String)
    private external fun nativeTakeAction(): String?
}
