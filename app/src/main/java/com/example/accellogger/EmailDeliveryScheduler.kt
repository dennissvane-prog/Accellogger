package com.example.accellogger

import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.time.Duration
import java.time.LocalTime
import java.time.ZonedDateTime

object EmailDeliveryScheduler {

    fun syncSchedule(context: Context) {
        val isEnabled = AutoSyncPreferences(context).loadConfig().isEnabled
        val hasRecipients = EmailDeliveryPreferences(context).loadConfig().hasRecipients
        if (isEnabled && hasRecipients) {
            scheduleNextNightly(context, forceNextDay = false)
        } else {
            cancelAll(context)
        }
    }

    fun scheduleNextNightly(context: Context, forceNextDay: Boolean = false) {
        val config = EmailDeliveryPreferences(context).loadConfig()
        val request = OneTimeWorkRequestBuilder<EmailDeliveryWorker>()
            .setConstraints(networkConstraints())
            .setInitialDelay(
                computeInitialDelayMs(
                    now = ZonedDateTime.now(),
                    hour = config.nightlyHour,
                    minute = config.nightlyMinute,
                    forceNextDay = forceNextDay,
                ),
                java.util.concurrent.TimeUnit.MILLISECONDS,
            )
            .setInputData(Data.Builder().putString(KEY_TRIGGER_MODE, MODE_SCHEDULED).build())
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            NIGHTLY_EMAIL_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        )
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
        WorkManager.getInstance(context).cancelUniqueWork(NIGHTLY_EMAIL_WORK_NAME)
        WorkManager.getInstance(context).cancelUniqueWork(IMMEDIATE_EMAIL_WORK_NAME)
    }

    fun computeInitialDelayMs(
        now: ZonedDateTime,
        hour: Int,
        minute: Int,
        forceNextDay: Boolean = false,
    ): Long {
        val todayTarget = now.toLocalDate().atTime(hour, minute).atZone(now.zone)
        val target = if (!forceNextDay && todayTarget.toInstant().isAfter(now.toInstant())) {
            todayTarget
        } else {
            now.toLocalDate().plusDays(1).atTime(hour, minute).atZone(now.zone)
        }
        return Duration.between(now.toInstant(), target.toInstant()).toMillis().coerceAtLeast(MINIMUM_DELAY_MS)
    }

    fun targetDayKeyForRun(
        now: ZonedDateTime,
        scheduledHour: Int,
        scheduledMinute: Int,
        isManual: Boolean,
    ): String {
        val today = now.toLocalDate()
        if (isManual) {
            return today.toString()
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

    private fun networkConstraints(): Constraints {
        return Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
    }

    const val NIGHTLY_EMAIL_WORK_NAME = "accellogger-email-delivery-nightly"
    const val IMMEDIATE_EMAIL_WORK_NAME = "accellogger-email-delivery-immediate"
    const val KEY_TRIGGER_MODE = "email_delivery_trigger_mode"
    const val MODE_SCHEDULED = "scheduled"
    const val MODE_MANUAL = "manual"

    private const val MINIMUM_DELAY_MS = 1_000L
    private const val EARLY_GRACE_MINUTES = 5L
    private val EARLY_GRACE_THRESHOLD = LocalTime.of(0, 5)
}