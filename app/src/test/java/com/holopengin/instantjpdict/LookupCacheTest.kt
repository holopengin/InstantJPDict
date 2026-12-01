package com.holopengin.instantjpdict

import com.google.gson.Gson
import com.holopengin.instantjpdict.data.DictionaryEntry
import com.holopengin.instantjpdict.util.Deinflector
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The tap-path lookup cache: a revisited window must not reach the dictionary
 * again, and bookmark changes must be able to invalidate it.
 */
class LookupCacheTest {

    private class FakeProvider : DictionaryProvider {
        var lookups = 0

        override suspend fun findByTexts(texts: List<String>): List<DictionaryEntry> {
            lookups++
            return emptyList()
        }

        override suspend fun dictionaryNames(): Map<Int, String> = mapOf(1 to "Test")
    }

    private fun controller(provider: FakeProvider): OcrOverlayStateController {
        val c = OcrOverlayStateController()
        c.deinflector = Deinflector("{}".reader())
        c.dictionaryProvider = provider
        c.gson = Gson()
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
    fun a_revisited_tap_uses_the_cache_without_touching_the_dictionary() {
        val provider = FakeProvider()
        val c = controller(provider)

        runBlocking { c.lookup(0, 0) }
        val lookupsAfterFirst = provider.lookups

        val cached = c.cachedLookup(0, 0)
        assertNotNull(cached)
        assertEquals(lookupsAfterFirst, provider.lookups)
    }

    @Test
    fun clearing_the_cache_makes_the_next_tap_a_miss() {
        val provider = FakeProvider()
        val c = controller(provider)

        runBlocking { c.lookup(0, 0) }
        c.clearLookupCache()

        assertNull(c.cachedLookup(0, 0))
    }
}
