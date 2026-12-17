package com.holopengin.instantjpdict

import com.holopengin.instantjpdict.util.Deinflector
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The tap-path lookup cache (shared session LRU): a revisited window skips the DB. */
class LookupCacheTest {

    private fun controller(): OcrOverlayStateController {
        val c = OcrOverlayStateController()
        c.scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        c.deinflector = Deinflector("{}".reader())
        c.core = CoreTestSupport.inMemory()
        c.installPage(
            listOf(LineBox(JpDictRect(0, 0, 10, 10))),
            listOf(
                LineResult(
                    text = "あ",
                    charBoxes = listOf(JpDictRect(0, 0, 10, 10)),
                    alternatives = mutableListOf(mutableListOf('あ' to 1f)),
                )
            ),
        )
        return c
    }

    @Test
    fun a_revisited_tap_uses_the_cache() = runBlocking {
        val c = controller()
        c.lookup(0, 0)
        assertEquals(1L, c.session.lookupCacheLen())
        val plan = c.session.prepareLookup(0, 0)
        assertNotNull(plan)
        assertNotNull("a revisit is served from the shared cache", plan?.cached)
    }

    @Test
    fun clearing_the_cache_makes_the_next_tap_a_miss() = runBlocking {
        val c = controller()
        c.lookup(0, 0)
        c.session.invalidateLookupCache()
        assertEquals(0L, c.session.lookupCacheLen())
        val outcome = c.session.lookupCachePeek("あ")
        assertNull(outcome)
    }
}
