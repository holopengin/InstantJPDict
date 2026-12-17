package com.holopengin.instantjpdict

import com.holopengin.instantjpdict.data.CoreDatabase
import com.holopengin.instantjpdict.util.Deinflector
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The tap-path lookup cache: a revisited window skips the shared lookup. */
class LookupCacheTest {

    private fun controller(): OcrOverlayStateController {
        val c = OcrOverlayStateController()
        c.deinflector = Deinflector("{}".reader())
        c.core = CoreTestSupport.inMemory()
        c.activeLineResults = mutableListOf(
            LineResult(
                text = "あ",
                charBoxes = listOf(JpDictRect(0, 0, 10, 10)),
                alternatives = mutableListOf(mutableListOf('あ' to 1f)),
            )
        )
        c.updateGlobalData()
        return c
    }

    @Test
    fun a_revisited_tap_uses_the_cache() {
        val c = controller()
        runBlocking { c.lookup(0, 0) }
        assertNotNull(c.cachedLookup(0, 0))
    }

    @Test
    fun clearing_the_cache_makes_the_next_tap_a_miss() {
        val c = controller()
        runBlocking { c.lookup(0, 0) }
        c.clearLookupCache()
        assertNull(c.cachedLookup(0, 0))
    }
}
