package dev.maxxing.github.auth

import kotlinx.serialization.encodeToString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExperimentalPreferencesTest {
    private val json = TokenStoreJson

    @Test
    fun defaultPreferencesDisableExpressiveUi() {
        val prefs = ExperimentalPreferences()
        assertFalse(prefs.expressiveUiEnabled)
    }

    @Test
    fun expressiveUiPreferenceRoundTripsThroughJson() {
        val enabled = ExperimentalPreferences(expressiveUiEnabled = true)
        val encoded = json.encodeToString(enabled)
        val decoded = json.decodeFromString<ExperimentalPreferences>(encoded)
        assertEquals(enabled, decoded)
        assertTrue(decoded.expressiveUiEnabled)
    }
}
