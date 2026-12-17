package com.holopengin.instantjpdict

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The Kotlin settings facade over the shared `jpdict_core::app_settings` JSON. */
class SettingsStoreTest {

    private fun withStore(block: (File, SettingsStore) -> Unit) {
        val dir = File(System.getProperty("java.io.tmpdir"), "ijd-settings-test-${System.nanoTime()}")
        try {
            block(dir, SettingsStore(dir.absolutePath))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun defaultsComeFromTheSharedCoreSchema() = withStore { _, store ->
        assertEquals("sans", store.overlayFont())
        assertFalse(store.furiganaFilter())
        assertFalse(store.furiganaFilterCamera())
        assertFalse(store.pitchAccent())
        assertFalse(store.firstRunComplete())
        assertFalse(store.showOverlayDiffButton())
        assertFalse(store.doubleTapZoom())
        assertTrue(store.blankGaps())
        assertEquals(0.7f, store.overlayScreenshotAlpha(), 0.0001f)
        assertEquals("ocr", store.screenTextMode())
        assertEquals("jp_to_en", store.manualLookupMode())
        assertEquals(0.25f, store.detThresh(), 0.0001f)
        assertEquals(0.70f, store.detUnclip(), 0.0001f)
        assertEquals(0.40f, store.xOverlap(), 0.0001f)
        assertEquals(0.5f, store.recSquish(), 0.0001f)
        assertTrue(store.detRotated())
        assertTrue(store.boxPlacementCap())
        assertEquals(960, store.detLongSide())
        assertEquals(0.02f, store.crosshairGap(), 0.0001f)
        assertFalse(store.layoutSwap())
        assertFalse(store.globalShortcutEnabled())
        assertEquals(500, store.repeatDelayMs())
        assertEquals(20, store.repeatRateHz())
        assertEquals(50L, store.repeatIntervalMs())
    }

    @Test
    fun settersPersistThroughTheSharedJsonFileAndReload() = withStore { dir, store ->
        store.setOverlayFont("serif")
        store.setFuriganaFilter(true)
        store.setFuriganaFilterCamera(true)
        store.setPitchAccent(true)
        store.setFirstRunComplete(true)
        store.setShowOverlayDiffButton(true)
        store.setDoubleTapZoom(true)
        store.setBlankGaps(false)
        store.setOverlayScreenshotAlpha(0.42f)
        store.setScreenTextMode("nodes")
        store.setManualLookupMode("en_to_jp")
        store.setDetThresh(0.31f)
        store.setDetUnclip(1.2f)
        store.setXOverlap(0.15f)
        store.setRecSquish(0.8f)
        store.setDetRotated(false)
        store.setBoxPlacementCap(false)
        store.setDetLongSide(1280)
        store.setCrosshairGap(0.04f)
        store.setLayoutSwap(true)
        store.setGlobalShortcutEnabled(true)
        store.setRepeatDelayMs(250)
        store.setRepeatRateHz(10)

        assertTrue("settings.json must exist", File(dir, "settings.json").isFile)
        val reloaded = SettingsStore(dir.absolutePath)
        assertEquals("serif", reloaded.overlayFont())
        assertTrue(reloaded.furiganaFilter())
        assertTrue(reloaded.furiganaFilterCamera())
        assertTrue(reloaded.pitchAccent())
        assertTrue(reloaded.firstRunComplete())
        assertTrue(reloaded.showOverlayDiffButton())
        assertTrue(reloaded.doubleTapZoom())
        assertFalse(reloaded.blankGaps())
        assertEquals(0.42f, reloaded.overlayScreenshotAlpha(), 0.0001f)
        assertEquals("nodes", reloaded.screenTextMode())
        assertEquals("en_to_jp", reloaded.manualLookupMode())
        assertEquals(0.31f, reloaded.detThresh(), 0.0001f)
        assertEquals(1.2f, reloaded.detUnclip(), 0.0001f)
        assertEquals(0.15f, reloaded.xOverlap(), 0.0001f)
        assertEquals(0.8f, reloaded.recSquish(), 0.0001f)
        assertFalse(reloaded.detRotated())
        assertFalse(reloaded.boxPlacementCap())
        assertEquals(1280, reloaded.detLongSide())
        assertEquals(0.04f, reloaded.crosshairGap(), 0.0001f)
        assertTrue(reloaded.layoutSwap())
        assertTrue(reloaded.globalShortcutEnabled())
        assertEquals(250, reloaded.repeatDelayMs())
        assertEquals(10, reloaded.repeatRateHz())
        assertEquals(100L, reloaded.repeatIntervalMs())
    }

    @Test
    fun invalidValuesNormalizeAndGamepadClamps() = withStore { _, store ->
        store.setOverlayFont("bogus")
        assertEquals("sans", store.overlayFont())
        store.setScreenTextMode("bogus")
        assertEquals("ocr", store.screenTextMode())
        store.setManualLookupMode("bogus")
        assertEquals("jp_to_en", store.manualLookupMode())
        store.setRepeatDelayMs(1)
        store.setRepeatRateHz(999)
        assertEquals(100, store.repeatDelayMs())
        assertEquals(60, store.repeatRateHz())
        assertEquals(16L, store.repeatIntervalMs())
    }

    @Test
    fun debugKeyedAccessAndResetUseTheSharedDefaults() = withStore { _, store ->
        store.setTuningValue(SettingsStore.KEY_DET_THRESH, 0.4f)
        store.setTuningValue(SettingsStore.KEY_CROSSHAIR_GAP, 0.05f)
        store.setFeatureValue(SettingsStore.KEY_DOUBLE_TAP_ZOOM, true)
        store.setFeatureValue(SettingsStore.KEY_DET_ROTATED, false)
        assertEquals(0.4f, store.tuningValue(SettingsStore.KEY_DET_THRESH), 0.0001f)
        assertTrue(store.featureValue(SettingsStore.KEY_DOUBLE_TAP_ZOOM))
        assertFalse(store.featureValue(SettingsStore.KEY_DET_ROTATED))

        store.resetDebugTuning()
        val defaults = uniffi.nav_graph_core.appSettingsDefault()
        assertEquals(defaults.ocrTuning.detThresh, store.detThresh(), 0.0001f)
        assertEquals(defaults.ocrTuning.crosshairGap, store.crosshairGap(), 0.0001f)
        assertEquals(defaults.doubleTapZoom, store.doubleTapZoom())
        assertEquals(defaults.ocrTuning.detRotated, store.detRotated())
    }
}
