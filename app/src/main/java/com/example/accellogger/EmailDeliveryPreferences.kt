package com.example.accellogger

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import java.time.LocalDate
import java.util.Locale

enum class AddRecipientResult { ADDED, ALREADY_EXISTS, INVALID }

data class EmailDeliveryConfig(
    val recipients: List<String>,
    val nightlyHour: Int,
    val nightlyMinute: Int,
) {
    val hasRecipients: Boolean
        get() = recipients.isNotEmpty()
}

data class EmailDeliveryStatus(
    val state: String,
    val updatedTimeMs: Long?,
    val detail: String?,
) {
    companion object {
        const val STATE_NEVER = "never"
        const val STATE_QUEUED = "queued"
        const val STATE_RUNNING = "running"
        const val STATE_SUCCESS = "success"
        const val STATE_FAILURE = "failure"
    }
}

class EmailDeliveryPreferences(context: Context) {

    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    fun loadConfig(): EmailDeliveryConfig {
        return EmailDeliveryConfig(
            recipients = readRecipients(),
            nightlyHour = preferences.getInt(KEY_NIGHTLY_HOUR, DEFAULT_NIGHTLY_HOUR).coerceIn(0, 23),
            nightlyMinute = preferences.getInt(KEY_NIGHTLY_MINUTE, DEFAULT_NIGHTLY_MINUTE).coerceIn(0, 59),
        )
    }

    fun addRecipient(rawEmail: String): AddRecipientResult {
        val email = normalizeEmail(rawEmail)
        if (!isValidEmail(email)) {
            return AddRecipientResult.INVALID
        }

        val recipients = readRecipients().toMutableList()
        if (recipients.any { it.equals(email, ignoreCase = true) }) {
            return AddRecipientResult.ALREADY_EXISTS
        }

        recipients.add(email)
        saveRecipients(recipients)
        return AddRecipientResult.ADDED
    }

    fun removeRecipient(email: String): Boolean {
        val normalizedEmail = normalizeEmail(email)
        val recipients = readRecipients()
        val updatedRecipients = recipients.filterNot { it.equals(normalizedEmail, ignoreCase = true) }
        if (updatedRecipients.size == recipients.size) {
            return false
        }

        saveRecipients(updatedRecipients)
        return true
    }

    fun saveNightlyTime(hour: Int, minute: Int): Boolean {
        val updatedHour = hour.coerceIn(0, 23)
        val updatedMinute = minute.coerceIn(0, 59)
        val config = loadConfig()
        val timeChanged = config.nightlyHour != updatedHour || config.nightlyMinute != updatedMinute
        val editor = preferences.edit()
            .putInt(KEY_NIGHTLY_HOUR, updatedHour)
            .putInt(KEY_NIGHTLY_MINUTE, updatedMinute)
        if (timeChanged) {
            editor.putLong(KEY_NIGHTLY_SCHEDULE_GENERATION, nightlyScheduleGeneration() + 1L)
        }
        editor.apply()
        return timeChanged
    }

    fun nightlyScheduleGeneration(): Long {
        return preferences.getLong(KEY_NIGHTLY_SCHEDULE_GENERATION, 0L)
    }

    fun loadStatus(): EmailDeliveryStatus {
        val storedState = preferences.getString(KEY_STATUS_STATE, null)
            ?.takeIf { it.isNotBlank() }
            ?: EmailDeliveryStatus.STATE_NEVER
        val updatedTimeMs = preferences.getLong(KEY_STATUS_UPDATED_TIME_MS, 0L)
            .takeIf { it > 0L }
        val detail = preferences.getString(KEY_STATUS_DETAIL, null)?.takeIf { it.isNotBlank() }
        return EmailDeliveryStatus(storedState, updatedTimeMs, detail)
    }

    fun markQueued(detail: String? = null) {
        saveStatus(EmailDeliveryStatus.STATE_QUEUED, detail)
    }

    fun markRunning(detail: String? = null) {
        saveStatus(EmailDeliveryStatus.STATE_RUNNING, detail)
    }

    fun markSuccess(detail: String? = null) {
        saveStatus(EmailDeliveryStatus.STATE_SUCCESS, detail)
    }

    fun markFailure(detail: String? = null) {
        saveStatus(EmailDeliveryStatus.STATE_FAILURE, detail)
    }

    fun hasAcceptedNightlyDelivery(
        scheduleGeneration: Long,
        occurrenceDayKey: String,
        fingerprint: String,
    ): Boolean {
        val key = nightlyDeliveryAcceptanceKey(scheduleGeneration, occurrenceDayKey, fingerprint)
            ?: return false
        return preferences.getBoolean(key, false)
    }

    fun markNightlyDeliveryAccepted(
        scheduleGeneration: Long,
        occurrenceDayKey: String,
        fingerprint: String,
    ) {
        val deliveredDay = runCatching { LocalDate.parse(occurrenceDayKey) }.getOrNull() ?: return
        val key = nightlyDeliveryAcceptanceKey(
            scheduleGeneration,
            deliveredDay.toString(),
            fingerprint,
        ) ?: return
        val cutoff = LocalDate.now().minusDays(NIGHTLY_DELIVERY_RETENTION_DAYS)
        val editor = preferences.edit()
        preferences.all.keys
            .filter { it.startsWith(KEY_NIGHTLY_DELIVERY_ACCEPTANCE_PREFIX) }
            .forEach { key ->
                val storedDayKey = key
                    .removePrefix(KEY_NIGHTLY_DELIVERY_ACCEPTANCE_PREFIX)
                    .substringBefore('_')
                val storedDay = runCatching { LocalDate.parse(storedDayKey) }.getOrNull()
                if (storedDay == null || storedDay.isBefore(cutoff)) {
                    editor.remove(key)
                }
            }
        editor.putBoolean(key, true).apply()
    }

    fun registerChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        preferences.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        preferences.unregisterOnSharedPreferenceChangeListener(listener)
    }

    private fun readRecipients(): List<String> {
        val storedValue = preferences.getString(KEY_RECIPIENTS, null) ?: return emptyList()
        val array = runCatching { JSONArray(storedValue) }.getOrNull() ?: return emptyList()
        val recipients = LinkedHashSet<String>()
        for (index in 0 until array.length()) {
            val value = array.optString(index).takeIf { it.isNotBlank() } ?: continue
            val normalizedEmail = normalizeEmail(value)
            if (isValidEmail(normalizedEmail)) {
                recipients.add(normalizedEmail)
            }
        }
        return recipients.toList()
    }

    private fun saveRecipients(recipients: List<String>) {
        val array = JSONArray()
        recipients.forEach { array.put(it) }
        preferences.edit().putString(KEY_RECIPIENTS, array.toString()).apply()
    }

    private fun saveStatus(state: String, detail: String?) {
        preferences.edit()
            .putString(KEY_STATUS_STATE, state)
            .putLong(KEY_STATUS_UPDATED_TIME_MS, System.currentTimeMillis())
            .putString(KEY_STATUS_DETAIL, detail)
            .apply()
    }

    companion object {
        const val DEFAULT_NIGHTLY_HOUR = 23
        const val DEFAULT_NIGHTLY_MINUTE = 0

        internal fun shouldSkipNightlyDelivery(
            isManual: Boolean,
            wasAcceptedForOccurrenceAndFingerprint: Boolean,
        ): Boolean = !isManual && wasAcceptedForOccurrenceAndFingerprint

        internal fun nightlyDeliveryAcceptanceKey(
            scheduleGeneration: Long,
            occurrenceDayKey: String,
            fingerprint: String,
        ): String? {
            val dayKey = runCatching { LocalDate.parse(occurrenceDayKey).toString() }.getOrNull()
                ?: return null
            return "$KEY_NIGHTLY_DELIVERY_ACCEPTANCE_PREFIX${dayKey}_${scheduleGeneration}_$fingerprint"
        }

        private const val PREFERENCES_NAME = "email_delivery_preferences"
        private const val KEY_RECIPIENTS = "email_delivery_recipients"
        private const val KEY_NIGHTLY_HOUR = "email_delivery_nightly_hour"
        private const val KEY_NIGHTLY_MINUTE = "email_delivery_nightly_minute"
        private const val KEY_NIGHTLY_SCHEDULE_GENERATION = "email_delivery_nightly_schedule_generation"
        private const val KEY_STATUS_STATE = "email_delivery_status_state"
        private const val KEY_STATUS_UPDATED_TIME_MS = "email_delivery_status_updated_time_ms"
        private const val KEY_STATUS_DETAIL = "email_delivery_status_detail"
        private const val KEY_NIGHTLY_DELIVERY_ACCEPTANCE_PREFIX =
            "email_delivery_nightly_occurrence_fingerprint_"
        private const val NIGHTLY_DELIVERY_RETENTION_DAYS = 60L
        private const val MAX_LOCAL_PART_LENGTH = 64
        private const val MAX_EMAIL_LENGTH = 254
        private val LOCAL_PART_PATTERN = Regex("^[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+(?:\\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+)*$")
        private val DOMAIN_PATTERN = Regex("^(?=.{1,253}$)(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)+[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$")

        fun normalizeEmail(raw: String): String = raw.trim().lowercase(Locale.ROOT)

        fun isValidEmail(email: String): Boolean {
            if (email.isEmpty() || email.length > MAX_EMAIL_LENGTH || email.any { it.isWhitespace() }) {
                return false
            }
            if ('\r' in email || '\n' in email) {
                return false
            }

            val atIndex = email.indexOf('@')
            if (atIndex <= 0 || atIndex != email.lastIndexOf('@')) {
                return false
            }

            val localPart = email.substring(0, atIndex)
            val domain = email.substring(atIndex + 1)
            return localPart.length <= MAX_LOCAL_PART_LENGTH &&
                LOCAL_PART_PATTERN.matches(localPart) &&
                DOMAIN_PATTERN.matches(domain)
        }
    }
}