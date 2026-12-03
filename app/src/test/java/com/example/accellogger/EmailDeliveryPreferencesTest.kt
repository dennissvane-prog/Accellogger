package com.example.accellogger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmailDeliveryPreferencesTest {

    @Test
    fun nightlyAcceptanceIsScopedToGenerationOccurrenceAndFingerprint() {
        val key = EmailDeliveryPreferences.nightlyDeliveryAcceptanceKey(
            scheduleGeneration = 3L,
            occurrenceDayKey = "2026-12-03",
            fingerprint = "fingerprint-a",
        )

        assertNotNull(key)
        assertEquals(
            key,
            EmailDeliveryPreferences.nightlyDeliveryAcceptanceKey(
                scheduleGeneration = 3L,
                occurrenceDayKey = "2026-12-03",
                fingerprint = "fingerprint-a",
            ),
        )
        assertNotEquals(
            key,
            EmailDeliveryPreferences.nightlyDeliveryAcceptanceKey(
                scheduleGeneration = 4L,
                occurrenceDayKey = "2026-12-03",
                fingerprint = "fingerprint-a",
            ),
        )
        assertNotEquals(
            key,
            EmailDeliveryPreferences.nightlyDeliveryAcceptanceKey(
                scheduleGeneration = 3L,
                occurrenceDayKey = "2026-12-04",
                fingerprint = "fingerprint-a",
            ),
        )
        assertNotEquals(
            key,
            EmailDeliveryPreferences.nightlyDeliveryAcceptanceKey(
                scheduleGeneration = 3L,
                occurrenceDayKey = "2026-12-03",
                fingerprint = "fingerprint-b",
            ),
        )
    }

    @Test
    fun nightlyAcceptanceDoesNotReuseLegacyDayFingerprintKey() {
        val dayKey = "2026-12-03"
        val nightlyKey = EmailDeliveryPreferences.nightlyDeliveryAcceptanceKey(
            scheduleGeneration = 0L,
            occurrenceDayKey = dayKey,
            fingerprint = "fingerprint-a",
        )
        val legacyManualFingerprintKey = "email_delivery_day_fingerprint_$dayKey"

        assertNotNull(nightlyKey)
        assertNotEquals(legacyManualFingerprintKey, nightlyKey)
    }

    @Test
    fun manualDeliveryIsNeverSkippedForAnAcceptedNightlyFingerprint() {
        assertFalse(
            EmailDeliveryPreferences.shouldSkipNightlyDelivery(
                isManual = true,
                wasAcceptedForOccurrenceAndFingerprint = true,
            ),
        )
        assertTrue(
            EmailDeliveryPreferences.shouldSkipNightlyDelivery(
                isManual = false,
                wasAcceptedForOccurrenceAndFingerprint = true,
            ),
        )
        assertFalse(
            EmailDeliveryPreferences.shouldSkipNightlyDelivery(
                isManual = false,
                wasAcceptedForOccurrenceAndFingerprint = false,
            ),
        )
    }

    @Test
    fun invalidOccurrenceDoesNotCreateNightlyAcceptanceKey() {
        assertNull(
            EmailDeliveryPreferences.nightlyDeliveryAcceptanceKey(
                scheduleGeneration = 3L,
                occurrenceDayKey = "not-a-date",
                fingerprint = "fingerprint-a",
            ),
        )
    }
}
