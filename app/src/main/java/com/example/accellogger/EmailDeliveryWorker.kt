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

        val isManual = inputData.getString(EmailDeliveryScheduler.KEY_TRIGGER_MODE) ==
            EmailDeliveryScheduler.MODE_MANUAL
        val now = ZonedDateTime.now()
        val targetDayKey = EmailDeliveryScheduler.targetDayKeyForRun(
            now = now,
            scheduledHour = config.nightlyHour,
            scheduledMinute = config.nightlyMinute,
            isManual = isManual,
        )
        val todayKey = now.toLocalDate().toString()
        val logs = logFileManager.listLogsForDay(targetDayKey)
        if (logs.isEmpty()) {
            emailDeliveryPreferences.markSuccess(
                getString(R.string.email_status_detail_no_logs_for_day, targetDayKey),
            )
            rescheduleIfScheduled(isManual, targetDayKey == todayKey)
            return@withContext Result.success()
        }

        val fingerprint = fingerprint(config.recipients, logs)
        if (!isManual && emailDeliveryPreferences.dayDeliveryFingerprint(targetDayKey) == fingerprint) {
            emailDeliveryPreferences.markSuccess(getString(R.string.email_status_detail_up_to_date))
            rescheduleIfScheduled(isManual, targetDayKey == todayKey)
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
            return@withContext failForAttachmentSize(isManual, targetDayKey, todayKey)
        }

        val attachments = logs.map { log ->
            StreamingEmailAttachment(
                fileName = log.fileName,
                mimeType = CSV_MIME_TYPE,
                openStream = { openLogStream(log.storageReference) },
            )
        }

        val accessToken = try {
            fetchAccessToken(accountEmail)
        } catch (_: UserRecoverableAuthException) {
            return@withContext failForAuthentication(isManual, targetDayKey, todayKey)
        } catch (_: Exception) {
            emailDeliveryPreferences.markFailure(getString(R.string.email_status_detail_retrying))
            return@withContext Result.retry()
        }

        val writeMessage: (OutputStream) -> Unit = { output ->
            MimeEmailBuilder.writeRawMimeMessage(
                from = accountEmail,
                recipients = config.recipients,
                subject = "AccelLogger logs for $targetDayKey",
                bodyText = "Attached are ${attachments.size} AccelLogger log files for $targetDayKey.",
                attachments = attachments,
                output = output,
                maxTotalRawBytes = MAX_TOTAL_ATTACHMENT_BYTES,
            )
        }
        try {
            sendWithTokenRefresh(accountEmail, accessToken, writeMessage)
        } catch (_: EmailAttachmentTooLargeException) {
            return@withContext failForAttachmentSize(isManual, targetDayKey, todayKey)
        } catch (error: GmailApiException) {
            if (error.statusCode == 401 || error.statusCode == 403) {
                return@withContext failForAuthentication(isManual, targetDayKey, todayKey)
            }
            emailDeliveryPreferences.markFailure(getString(R.string.email_status_detail_retrying))
            return@withContext Result.retry()
        } catch (_: UserRecoverableAuthException) {
            return@withContext failForAuthentication(isManual, targetDayKey, todayKey)
        } catch (_: Exception) {
            emailDeliveryPreferences.markFailure(getString(R.string.email_status_detail_retrying))
            return@withContext Result.retry()
        }

        emailDeliveryPreferences.markDayDelivered(targetDayKey, fingerprint)
        emailDeliveryPreferences.markSuccess(
            getString(
                R.string.email_status_detail_sent_files,
                attachments.size,
                targetDayKey,
                config.recipients.size,
            ),
        )
        rescheduleIfScheduled(isManual, targetDayKey == todayKey)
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

    private fun failForAttachmentSize(isManual: Boolean, targetDayKey: String, todayKey: String): Result {
        emailDeliveryPreferences.markFailure(
            getString(R.string.email_status_detail_attachment_too_large, targetDayKey),
        )
        rescheduleIfScheduled(isManual, targetDayKey == todayKey)
        return Result.failure()
    }

    private fun failForAuthentication(isManual: Boolean, targetDayKey: String, todayKey: String): Result {
        emailDeliveryPreferences.markFailure(getString(R.string.email_status_detail_auth_required))
        rescheduleIfScheduled(isManual, targetDayKey == todayKey)
        return Result.failure()
    }

    private fun rescheduleIfScheduled(isManual: Boolean, forceNextDay: Boolean) {
        if (!isManual) {
            EmailDeliveryScheduler.scheduleNextNightly(applicationContext, forceNextDay)
        }
    }

    private fun getString(resId: Int, vararg formatArgs: Any): String {
        return applicationContext.getString(resId, *formatArgs)
    }

    companion object {
        private const val GOOGLE_ACCOUNT_TYPE = "com.google"
        private const val CSV_MIME_TYPE = "text/csv"
        private const val MAX_TOTAL_ATTACHMENT_BYTES = 18L * 1024L * 1024L
    }
}