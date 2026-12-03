package com.example.accellogger

import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

object EmailDeliveryScheduler {

    private val scheduleLock = Any()

    fun syncSchedule(context: Context) {
        synchronized(scheduleLock) {
            syncScheduleLocked(context)
        }
    }

    fun updateNightlyTime(context: Context, hour: Int, minute: Int): EmailDeliveryConfig {
        synchronized(scheduleLock) {
            val preferences = EmailDeliveryPreferences(context)
            val timeChanged = preferences.saveNightlyTime(hour, minute)
            val config = preferences.loadConfig()
            if (timeChanged) {
                if (isScheduleEnabled(context, config)) {
                    enqueueNightly(
                        context = context,
                        config = config,
                        forceNextDay = false,
                        existingWorkPolicy = ExistingWorkPolicy.REPLACE,
                        scheduleGeneration = preferences.nightlyScheduleGeneration(),
                    )
                } else {
                    cancelAllLocked(context)
                }
            } else {
                syncScheduleLocked(context)
            }
            return config
        }
    }

    fun scheduleSuccessorIfCurrent(
        context: Context,
        expectedScheduleGeneration: Long,
        forceNextDay: Boolean,
    ) {
        synchronized(scheduleLock) {
            val preferences = EmailDeliveryPreferences(context)
            if (preferences.nightlyScheduleGeneration() != expectedScheduleGeneration) {
                return
            }

            val config = preferences.loadConfig()
            if (isScheduleEnabled(context, config)) {
                enqueueNightly(
                    context = context,
                    config = config,
                    forceNextDay = forceNextDay,
                    existingWorkPolicy = ExistingWorkPolicy.APPEND_OR_REPLACE,
                    scheduleGeneration = expectedScheduleGeneration,
                )
            } else {
                cancelAllLocked(context)
            }
        }
    }

    fun enqueueImmediate(context: Context) {
        val request = OneTimeWorkRequestBuilder<EmailDeliveryWorker>()
            .setConstraints(networkConstraints())
            .setInputData(Data.Builder().putString(KEY_TRIGGER_MODE, MODE_MANUAL).build())
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            IMMEDIATE_EMAIL_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    fun cancelAll(context: Context) {
        synchronized(scheduleLock) {
            cancelAllLocked(context)
        }
    }

    fun computeInitialDelayMs(
        now: ZonedDateTime,
        hour: Int,
        minute: Int,
        forceNextDay: Boolean = false,
    ): Long {
        val target = nextScheduledOccurrence(now, hour, minute, forceNextDay)
        return Duration.between(now.toInstant(), target.toInstant())
            .toMillis()
            .coerceAtLeast(MINIMUM_DELAY_MS)
    }

    fun targetDayKeyForRun(
        now: ZonedDateTime,
        scheduledHour: Int,
        scheduledMinute: Int,
        isManual: Boolean,
        scheduledOccurrenceDay: String? = null,
    ): String {
        val today = now.toLocalDate()
        if (isManual) {
            return today.toString()
        }

        val intendedOccurrenceDay = scheduledOccurrenceDay
            ?.let { runCatching { LocalDate.parse(it).toString() }.getOrNull() }
        if (intendedOccurrenceDay != null) {
            return intendedOccurrenceDay
        }

        val scheduledTime = LocalTime.of(scheduledHour, scheduledMinute)
        val currentTime = now.toLocalTime()
        if (!currentTime.isBefore(scheduledTime)) {
            return today.toString()
        }

        val earlyGraceStart = scheduledTime.minusMinutes(EARLY_GRACE_MINUTES)
        if (scheduledTime >= EARLY_GRACE_THRESHOLD && currentTime >= earlyGraceStart) {
            return today.toString()
        }
        return today.minusDays(1).toString()
    }

    private fun syncScheduleLocked(context: Context) {
        val preferences = EmailDeliveryPreferences(context)
        val config = preferences.loadConfig()
        if (isScheduleEnabled(context, config)) {
            enqueueNightly(
                context = context,
                config = config,
                forceNextDay = false,
                existingWorkPolicy = ExistingWorkPolicy.KEEP,
                scheduleGeneration = preferences.nightlyScheduleGeneration(),
            )
        } else {
            cancelAllLocked(context)
        }
    }

    private fun enqueueNightly(
        context: Context,
        config: EmailDeliveryConfig,
        forceNextDay: Boolean,
        existingWorkPolicy: ExistingWorkPolicy,
        scheduleGeneration: Long,
    ) {
        val now = ZonedDateTime.now()
        val occurrence = nextScheduledOccurrence(
            now = now,
            hour = config.nightlyHour,
            minute = config.nightlyMinute,
            forceNextDay = forceNextDay,
        )
        val initialDelayMs = Duration.between(now.toInstant(), occurrence.toInstant())
            .toMillis()
            .coerceAtLeast(MINIMUM_DELAY_MS)
        val inputData = Data.Builder()
            .putString(KEY_TRIGGER_MODE, MODE_SCHEDULED)
            .putString(KEY_SCHEDULED_OCCURRENCE_DAY, occurrence.toLocalDate().toString())
            .putLong(KEY_SCHEDULE_GENERATION, scheduleGeneration)
            .build()
        val request = OneTimeWorkRequestBuilder<EmailDeliveryWorker>()
            .setConstraints(networkConstraints())
            .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
            .setInputData(inputData)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            NIGHTLY_EMAIL_WORK_NAME,
            existingWorkPolicy,
            request,
        )
    }

    private fun nextScheduledOccurrence(
        now: ZonedDateTime,
        hour: Int,
        minute: Int,
        forceNextDay: Boolean,
    ): ZonedDateTime {
        val todayTarget = now.toLocalDate().atTime(hour, minute).atZone(now.zone)
        return if (!forceNextDay && todayTarget.toInstant().isAfter(now.toInstant())) {
            todayTarget
        } else {
            now.toLocalDate().plusDays(1).atTime(hour, minute).atZone(now.zone)
        }
    }

    private fun isScheduleEnabled(context: Context, config: EmailDeliveryConfig): Boolean {
        return AutoSyncPreferences(context).loadConfig().isEnabled && config.hasRecipients
    }

    private fun cancelAllLocked(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(NIGHTLY_EMAIL_WORK_NAME)
        WorkManager.getInstance(context).cancelUniqueWork(IMMEDIATE_EMAIL_WORK_NAME)
    }

    private fun networkConstraints(): Constraints {
        return Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
    }

    const val NIGHTLY_EMAIL_WORK_NAME = "accellogger-email-delivery-nightly"
    const val IMMEDIATE_EMAIL_WORK_NAME = "accellogger-email-delivery-immediate"
    const val KEY_TRIGGER_MODE = "email_delivery_trigger_mode"
    const val KEY_SCHEDULED_OCCURRENCE_DAY = "email_delivery_scheduled_occurrence_day"
    const val KEY_SCHEDULE_GENERATION = "email_delivery_schedule_generation"
    const val MODE_SCHEDULED = "scheduled"
    const val MODE_MANUAL = "manual"

    private const val MINIMUM_DELAY_MS = 1_000L
    private const val EARLY_GRACE_MINUTES = 5L
    private val EARLY_GRACE_THRESHOLD = LocalTime.of(0, 5)
}
