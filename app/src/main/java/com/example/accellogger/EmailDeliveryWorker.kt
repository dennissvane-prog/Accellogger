package com.example.accellogger

import android.accounts.Account
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.UserRecoverableAuthException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZonedDateTime

class EmailDeliveryWorker(
    appContext: Context,
    workerParameters: WorkerParameters,
) : CoroutineWorker(appContext, workerParameters) {

    private val autoSyncPreferences = AutoSyncPreferences(appContext)
    private val emailDeliveryPreferences = EmailDeliveryPreferences(appContext)
    private val logFileManager = LogFileManager(appContext)
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val isManual = inputData.getString(EmailDeliveryScheduler.KEY_TRIGGER_MODE) ==
            EmailDeliveryScheduler.MODE_MANUAL
        val scheduleGeneration = if (isManual) {
            null
        } else {
            inputData.getLong(
                EmailDeliveryScheduler.KEY_SCHEDULE_GENERATION,
                emailDeliveryPreferences.nightlyScheduleGeneration(),
            )
        }
        val accountEmail = autoSyncPreferences.loadConfig().accountEmail
        val config = emailDeliveryPreferences.loadConfig()
        if (accountEmail == null || !config.hasRecipients) {
            return@withContext Result.success()
        }

        emailDeliveryPreferences.markQueued(getString(R.string.email_status_detail_queued))
        if (!hasValidatedInternetConnection()) {
            emailDeliveryPreferences.markQueued(getString(R.string.email_status_detail_waiting_for_internet))
            return@withContext Result.retry()
        }
        emailDeliveryPreferences.markRunning(getString(R.string.email_status_detail_running))

        val now = ZonedDateTime.now()
        val scheduledOccurrenceDay = inputData.getString(
            EmailDeliveryScheduler.KEY_SCHEDULED_OCCURRENCE_DAY,
        )
        val targetDayKey = EmailDeliveryScheduler.targetDayKeyForRun(
            now = now,
            scheduledHour = config.nightlyHour,
            scheduledMinute = config.nightlyMinute,
            isManual = isManual,
            scheduledOccurrenceDay = scheduledOccurrenceDay,
        )
        val occurrenceDayKey = if (isManual) {
            targetDayKey
        } else {
            scheduledOccurrenceDay
                ?.let { runCatching { LocalDate.parse(it).toString() }.getOrNull() }
                ?: targetDayKey
        }
        val todayKey = now.toLocalDate().toString()
        val logs = logFileManager.listLogsForDay(targetDayKey)
        val fingerprint = fingerprint(config.recipients, logs)
        val wasAcceptedForOccurrenceAndFingerprint = !isManual &&
            scheduleGeneration != null &&
            emailDeliveryPreferences.hasAcceptedNightlyDelivery(
                scheduleGeneration,
                occurrenceDayKey,
                fingerprint,
            )
        if (
            EmailDeliveryPreferences.shouldSkipNightlyDelivery(
                isManual,
                wasAcceptedForOccurrenceAndFingerprint,
            )
        ) {
            emailDeliveryPreferences.markSuccess(
                getString(
                    R.string.email_status_detail_nightly_already_accepted,
                    occurrenceDayKey,
                ),
            )
            rescheduleIfScheduled(isManual, targetDayKey == todayKey, scheduleGeneration)
            return@withContext Result.success()
        }

        val listedBytes = logs.fold(0L) { total, log ->
            if (log.sizeBytes < 0L || total > MAX_TOTAL_ATTACHMENT_BYTES - log.sizeBytes) {
                MAX_TOTAL_ATTACHMENT_BYTES + 1L
            } else {
                total + log.sizeBytes
            }
        }
        if (listedBytes > MAX_TOTAL_ATTACHMENT_BYTES) {
            return@withContext failForAttachmentSize(
                isManual,
                targetDayKey,
                todayKey,
                scheduleGeneration,
            )
        }

        val attachments = if (logs.isEmpty()) {
            emptyList<StreamingEmailAttachment>()
        } else {
            logs.map { log ->
                StreamingEmailAttachment(
                    fileName = log.fileName,
                    mimeType = CSV_MIME_TYPE,
                    openStream = { openLogStream(log.storageReference) },
                )
            }
        }

        val accessToken = try {
            fetchAccessToken(accountEmail)
        } catch (_: UserRecoverableAuthException) {
            return@withContext failForAuthentication(
                isManual,
                targetDayKey,
                todayKey,
                scheduleGeneration,
            )
        } catch (_: Exception) {
            emailDeliveryPreferences.markFailure(getString(R.string.email_status_detail_retrying))
            return@withContext Result.retry()
        }

        val deviceStatus = DeviceStatusCollector(applicationContext).collect()
        val attachmentCount = attachments.size
        val attachmentWord = if (attachmentCount == 1) "file" else "files"
        val opening = if (attachmentCount == 1) "Attached is" else "Attached are"
        val bodyText = if (attachments.isEmpty()) {
            buildString {
                append("No AccelLogger log files were recorded for $targetDayKey.\n\n")
                append("Device status at send time:\n")
                append("- Battery: ${deviceStatus.batterySummary}\n")
                append("- Connection: ${deviceStatus.connectionSummary}")
            }
        } else {
            buildString {
                append("$opening $attachmentCount AccelLogger log $attachmentWord for $targetDayKey.")
                append("\n\nDevice status at send time:\n")
                append("- Battery: ${deviceStatus.batterySummary}\n")
                append("- Connection: ${deviceStatus.connectionSummary}")
            }
        }
        val writeMessage: (OutputStream) -> Unit = { output ->
            MimeEmailBuilder.writeRawMimeMessage(
                from = accountEmail,
                recipients = config.recipients,
                subject = if (attachments.isEmpty()) {
                    "AccelLogger daily status for $targetDayKey (no logs)"
                } else {
                    "AccelLogger logs for $targetDayKey"
                },
                bodyText = bodyText,
                attachments = attachments,
                output = output,
                maxTotalRawBytes = MAX_TOTAL_ATTACHMENT_BYTES,
            )
        }
        try {
            sendWithTokenRefresh(accountEmail, accessToken, writeMessage)
        } catch (_: EmailAttachmentTooLargeException) {
            return@withContext failForAttachmentSize(
                isManual,
                targetDayKey,
                todayKey,
                scheduleGeneration,
            )
        } catch (error: GmailApiException) {
            when {
                error.isGmailApiDisabled() -> {
                    emailDeliveryPreferences.markFailure(
                        getString(R.string.email_status_detail_gmail_api_disabled),
                    )
                    rescheduleIfScheduled(isManual, targetDayKey == todayKey, scheduleGeneration)
                    return@withContext Result.success()
                }
                error.statusCode == 401 || error.isGmailAuthenticationError() -> {
                    return@withContext failForAuthentication(
                        isManual,
                        targetDayKey,
                        todayKey,
                        scheduleGeneration,
                    )
                }
                error.isRetryableRateLimit() -> {
                    emailDeliveryPreferences.markFailure(getString(R.string.email_status_detail_retrying))
                    return@withContext Result.retry()
                }
                error.statusCode == 403 -> {
                    emailDeliveryPreferences.markFailure(
                        getString(
                            R.string.email_status_detail_gmail_error,
                            error.statusCode,
                            error.conciseErrorDetail(),
                        ),
                    )
                    rescheduleIfScheduled(isManual, targetDayKey == todayKey, scheduleGeneration)
                    return@withContext Result.success()
                }
                else -> {
                    emailDeliveryPreferences.markFailure(getString(R.string.email_status_detail_retrying))
                    return@withContext Result.retry()
                }
            }
        } catch (_: UserRecoverableAuthException) {
            return@withContext failForAuthentication(
                isManual,
                targetDayKey,
                todayKey,
                scheduleGeneration,
            )
        } catch (_: Exception) {
            emailDeliveryPreferences.markFailure(getString(R.string.email_status_detail_retrying))
            return@withContext Result.retry()
        }

        if (!isManual && scheduleGeneration != null) {
            emailDeliveryPreferences.markNightlyDeliveryAccepted(
                scheduleGeneration,
                occurrenceDayKey,
                fingerprint,
            )
        }
        val successDetail = if (attachments.isEmpty()) {
            getString(
                R.string.email_status_detail_sent_status_only,
                targetDayKey,
                config.recipients.size,
            )
        } else {
            getString(
                R.string.email_status_detail_sent_files,
                attachments.size,
                targetDayKey,
                config.recipients.size,
            )
        }
        emailDeliveryPreferences.markSuccess(successDetail)
        rescheduleIfScheduled(isManual, targetDayKey == todayKey, scheduleGeneration)
        Result.success()
    }

    private fun fetchAccessToken(accountEmail: String): String {
        val account = Account(accountEmail, GOOGLE_ACCOUNT_TYPE)
        return GoogleAuthUtil.getToken(
            applicationContext,
            account,
            "oauth2:${DriveSyncConstants.GMAIL_SEND_SCOPE_URL}",
        )
    }

    private fun sendWithTokenRefresh(
        accountEmail: String,
        accessToken: String,
        writeMessage: (OutputStream) -> Unit,
    ) {
        try {
            GmailRestClient(accessToken).sendMimeMessage(writeMessage)
        } catch (error: GmailApiException) {
            if (error.statusCode != 401) {
                throw error
            }
            GoogleAuthUtil.clearToken(applicationContext, accessToken)
            val freshAccessToken = fetchAccessToken(accountEmail)
            GmailRestClient(freshAccessToken).sendMimeMessage(writeMessage)
        }
    }

    private fun hasValidatedInternetConnection(): Boolean {
        val manager = connectivityManager ?: return false
        val activeNetwork = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun openLogStream(storageReference: String): InputStream? {
        return try {
            val parsedUri = Uri.parse(storageReference)
            if (parsedUri.scheme == "content") {
                applicationContext.contentResolver.openInputStream(parsedUri)
            } else {
                FileInputStream(File(storageReference))
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fingerprint(recipients: List<String>, logs: List<LogFileItem>): String {
        val stableValue = buildString {
            append(recipients.sorted().joinToString("\n"))
            append("\n--files--\n")
            logs.sortedBy { it.fileName }.forEach { log ->
                append(log.fileName)
                append(':')
                append(log.sizeBytes)
                append('\n')
            }
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(stableValue.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    private fun GmailApiException.isGmailApiDisabled(): Boolean {
        if (statusCode != 403) {
            return false
        }
        val reason = errorReason.orEmpty()
        val message = errorMessage.orEmpty()
        return reason.equals("accessNotConfigured", ignoreCase = true) ||
            reason.equals("SERVICE_DISABLED", ignoreCase = true) ||
            reason.equals("serviceDisabled", ignoreCase = true) ||
            message.contains("has not been used in project", ignoreCase = true) ||
            message.contains("it is disabled", ignoreCase = true)
    }

    private fun GmailApiException.isGmailAuthenticationError(): Boolean {
        if (statusCode != 403) {
            return false
        }
        return errorReason.equals("insufficientPermissions", ignoreCase = true) ||
            errorReason.equals("authError", ignoreCase = true) ||
            errorReason.equals("ACCESS_TOKEN_SCOPE_INSUFFICIENT", ignoreCase = true)
    }

    private fun GmailApiException.isRetryableRateLimit(): Boolean {
        if (statusCode != 403 && statusCode != 429) {
            return false
        }
        return statusCode == 429 ||
            errorReason.equals("rateLimitExceeded", ignoreCase = true) ||
            errorReason.equals("userRateLimitExceeded", ignoreCase = true)
    }

    private fun GmailApiException.conciseErrorDetail(): String {
        val message = errorMessage?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        val reason = errorReason?.trim().orEmpty()
        val detail = when {
            reason.isBlank() -> message
            message.isBlank() -> reason
            message.contains(reason, ignoreCase = true) -> message
            else -> "$reason: $message"
        }.ifBlank { "Unknown Gmail API error" }
        return if (detail.length <= MAX_GMAIL_ERROR_DETAIL_LENGTH) {
            detail
        } else {
            detail.take(MAX_GMAIL_ERROR_DETAIL_LENGTH - 3).trimEnd() + "..."
        }
    }

    private fun failForAttachmentSize(
        isManual: Boolean,
        targetDayKey: String,
        todayKey: String,
        scheduleGeneration: Long?,
    ): Result {
        emailDeliveryPreferences.markFailure(
            getString(R.string.email_status_detail_attachment_too_large, targetDayKey),
        )
        rescheduleIfScheduled(isManual, targetDayKey == todayKey, scheduleGeneration)
        return Result.success()
    }

    private fun failForAuthentication(
        isManual: Boolean,
        targetDayKey: String,
        todayKey: String,
        scheduleGeneration: Long?,
    ): Result {
        emailDeliveryPreferences.markFailure(getString(R.string.email_status_detail_auth_required))
        rescheduleIfScheduled(isManual, targetDayKey == todayKey, scheduleGeneration)
        return Result.success()
    }

    private fun rescheduleIfScheduled(
        isManual: Boolean,
        forceNextDay: Boolean,
        scheduleGeneration: Long?,
    ) {
        if (!isManual && scheduleGeneration != null) {
            EmailDeliveryScheduler.scheduleSuccessorIfCurrent(
                context = applicationContext,
                expectedScheduleGeneration = scheduleGeneration,
                forceNextDay = forceNextDay,
            )
        }
    }

    private fun getString(resId: Int, vararg formatArgs: Any): String {
        return applicationContext.getString(resId, *formatArgs)
    }

    companion object {
        private const val GOOGLE_ACCOUNT_TYPE = "com.google"
        private const val CSV_MIME_TYPE = "text/csv"
        private const val MAX_TOTAL_ATTACHMENT_BYTES = 18L * 1024L * 1024L
        private const val MAX_GMAIL_ERROR_DETAIL_LENGTH = 160
    }
}