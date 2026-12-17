package com.holopengin.instantjpdict

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nav_graph_core.manualLookupHasJapanese
import uniffi.nav_graph_core.manualLookupInputScope
import uniffi.nav_graph_core.manualLookupKatakanaFallbacks
import uniffi.nav_graph_core.manualLookupPrimaryQuery

/**
 * #108 follow-up: romaji is an input spelling for the Japanese mode. The
 * query rules live in the shared `jpdict_core::manual_lookup` module; this
 * pins the exported surface Android calls.
 */
class ManualLookupQueryTest {

    @Test
    fun asciiGoesThroughRomajiAndJapanesePassesThrough() {
        assertEquals("ねこ", manualLookupPrimaryQuery("neko"))
        assertEquals("ねこ", manualLookupPrimaryQuery("ねこ"))
        assertEquals("猫", manualLookupPrimaryQuery("猫"))
        assertNull(manualLookupPrimaryQuery("   "))
    }

    @Test
    fun japaneseScriptIsDetectedAcrossTheScriptsTheAppCanReceive() {
        assertTrue(manualLookupHasJapanese("ねこ"))
        assertTrue(manualLookupHasJapanese("テスト"))
        assertTrue(manualLookupHasJapanese("猫"))
        assertTrue(manualLookupHasJapanese("ｶﾀｶﾅ"))
        assertFalse(manualLookupHasJapanese("neko"))
    }

    @Test
    fun katakanaFallbackIsOfferedOnlyForHiraganaQueries() {
        assertTrue(manualLookupKatakanaFallbacks("てすと").contains("テスト"))
        assertTrue(manualLookupKatakanaFallbacks("びいる").contains("ビール"))
        assertTrue(manualLookupKatakanaFallbacks("猫").isEmpty())
        assertTrue(manualLookupKatakanaFallbacks("テスト").isEmpty())
    }

    @Test
    fun theManualInputScopeTrimsLeadingSpaceAndCapsAtTwentyCharacters() {
        assertEquals("食べる", manualLookupInputScope("  食べる"))
        assertEquals("", manualLookupInputScope("   "))
        assertEquals("あ".repeat(OcrOverlayStateController.LOOKUP_WINDOW), manualLookupInputScope("あ".repeat(25)))
    }
}
