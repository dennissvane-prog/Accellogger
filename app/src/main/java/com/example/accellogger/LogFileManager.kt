package com.example.accellogger

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class LogFileManager(private val context: Context) {

    // Remembers the concrete content Uri created for each daily file name so later
    // appends reuse the exact same MediaStore row. Relying only on a DISPLAY_NAME +
    // RELATIVE_PATH query to "find today's file" is fragile on some OEM builds and can
    // silently miss an existing row, causing every append to insert a fresh row that
    // MediaStore then auto-renames with "(1)", "(2)", "(3)"... suffixes instead of a
    // single file accumulating all of the day's rows.
    private val fileUriPreferences = context.applicationContext.getSharedPreferences(
        FILE_URI_PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    suspend fun appendEventWindow(eventWindow: LoggedEventWindow): LogFileItem? =
        withContext(Dispatchers.IO) {
            if (eventWindow.samples.isEmpty()) {
                return@withContext null
            }

            var latestPrimaryLogItem: LogFileItem? = null
            eventWindow.samples
                .groupBy { dayKeyFor(it.systemTimeMs) }
                .values
                .forEach { samplesForDay ->
                    latestPrimaryLogItem = appendDailyCsvRows(
                        timestampMs = samplesForDay.first().systemTimeMs,
                        fileName = primaryDailyFileName(samplesForDay.first().systemTimeMs),
                        header = PRIMARY_CSV_HEADER,
                        rows = samplesForDay.map { it.toCsvRow() },
                    )
                }

            appendDailyCsvRows(
                timestampMs = eventWindow.geolocationRecord.eventTriggerTimeMs,
                fileName = geolocationDailyFileName(eventWindow.geolocationRecord.eventTriggerTimeMs),
                header = GEOLOCATION_CSV_HEADER,
                rows = listOf(eventWindow.geolocationRecord.toCsvRow()),
            )

            latestPrimaryLogItem
        }

    fun latestLog(): LogFileItem? {
        val logs = listLogs()
        return logs.firstOrNull { isPrimaryLogFileName(it.fileName) } ?: logs.firstOrNull()
    }

    fun listLogs(): List<LogFileItem> {
        return if (usesMediaStoreStorage()) {
            listMediaStoreLogs()
        } else {
            listLegacyLogs()
        }
    }

    fun listLogsForDay(dayKey: String): List<LogFileItem> {
        return listLogs()
            .filter { dayKeyOfManagedLogFile(it.fileName) == dayKey }
            .sortedBy { it.fileName }
    }

    fun deleteLog(storageReference: String): Boolean {
        val uri = Uri.parse(storageReference)
        val deleted = if (uri.scheme == "content") {
            context.contentResolver.delete(uri, null, null) > 0
        } else {
            File(storageReference).takeIf { it.exists() }?.delete() == true
        }
        if (deleted) {
            uncacheFileUri(storageReference)
        }
        return deleted
    }

    fun deleteAllLogs(): Int {
        return listLogs().count { deleteLog(it.storageReference) }
    }

    private fun usesMediaStoreStorage(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    }

    private fun appendDailyCsvRows(
        timestampMs: Long,
        fileName: String,
        header: String,
        rows: List<String>,
    ): LogFileItem {
        return if (usesMediaStoreStorage()) {
            appendMediaStoreLog(timestampMs, fileName, header, rows)
        } else {
            appendLegacyLog(timestampMs, fileName, header, rows)
        }
    }

    private fun appendMediaStoreLog(
        timestampMs: Long,
        fileName: String,
        header: String,
        rows: List<String>,
    ): LogFileItem {
        val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/AccelLogger/"
        val existingItem = resolveExistingMediaStoreLog(fileName, relativePath)
        val uri = existingItem?.let { Uri.parse(it.storageReference) }
            ?: createMediaStoreLog(fileName, relativePath, timestampMs).also { cacheFileUri(fileName, it) }
        val outputStream = context.contentResolver.openOutputStream(
            uri,
            if (existingItem == null) "w" else "wa",
        )
            ?: throw IllegalStateException(context.getString(R.string.storage_unavailable_error))

        bufferedWriter(outputStream).use { writer ->
            writeHeaderIfNeeded(writer, existingItem?.sizeBytes ?: 0L, header)
            rows.forEach { row -> writer.write(row) }
            writer.flush()
        }

        val fallbackItem = LogFileItem(
            fileName = fileName,
            storageReference = uri.toString(),
            sizeBytes = existingItem?.sizeBytes ?: 0L,
            modifiedTimeMs = System.currentTimeMillis(),
        )
        publishLogItem(fallbackItem)
        return queryMediaStoreLog(uri) ?: fallbackItem
    }

    @Suppress("DEPRECATION")
    private fun appendLegacyLog(
        timestampMs: Long,
        fileName: String,
        header: String,
        rows: List<String>,
    ): LogFileItem {
        val directory = context.getExternalFilesDir(null)
            ?: throw IllegalStateException(context.getString(R.string.storage_unavailable_error))
        if (!directory.exists() && !directory.mkdirs()) {
            throw IllegalStateException(context.getString(R.string.storage_unavailable_error))
        }

        val file = File(directory, fileName)
        val existingSizeBytes = if (file.exists()) file.length() else 0L

        FileOutputStream(file, true).use { outputStream ->
            bufferedWriter(outputStream).use { writer ->
                writeHeaderIfNeeded(writer, existingSizeBytes, header)
                rows.forEach { row -> writer.write(row) }
                writer.flush()
            }
        }

        return LogFileItem(
            fileName = file.name,
            storageReference = file.absolutePath,
            sizeBytes = file.length(),
            modifiedTimeMs = file.lastModified(),
        )
    }

    private fun writeHeaderIfNeeded(
        writer: BufferedWriter,
        existingSizeBytes: Long,
        header: String,
    ) {
        if (existingSizeBytes == 0L) {
            writer.write(header)
            writer.newLine()
        }
    }

    private fun createMediaStoreLog(fileName: String, relativePath: String, timestampMs: Long): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.DATE_MODIFIED, timestampMs / 1000L)
        }

        return context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException(context.getString(R.string.storage_unavailable_error))
    }

    private fun resolveExistingMediaStoreLog(fileName: String, relativePath: String): LogFileItem? {
        cachedFileUri(fileName)?.let { cachedUri ->
            queryMediaStoreLog(cachedUri)?.let { return it }
            // Cached row no longer resolves (e.g. deleted outside the app); fall through
            // to a fresh lookup/create instead of keeping a stale, dangling reference.
            uncacheFileUri(cachedUri.toString())
        }

        return findMediaStoreLog(fileName, relativePath)?.also {
            cacheFileUri(fileName, Uri.parse(it.storageReference))
        }
    }

    private fun cachedFileUri(fileName: String): Uri? {
        return fileUriPreferences.getString(fileName, null)?.let { Uri.parse(it) }
    }

    private fun cacheFileUri(fileName: String, uri: Uri) {
        fileUriPreferences.edit().putString(fileName, uri.toString()).apply()
    }

    private fun uncacheFileUri(storageReference: String) {
        val editor = fileUriPreferences.edit()
        var changed = false
        fileUriPreferences.all.forEach { (key, value) ->
            if (value == storageReference) {
                editor.remove(key)
                changed = true
            }
        }
        if (changed) {
            editor.apply()
        }
    }

    private fun findMediaStoreLog(fileName: String, relativePath: String): LogFileItem? {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )
        val selection =
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
        val selectionArgs = arrayOf(fileName, relativePath)
        val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"

        return context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            sortOrder,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) {
                return@use null
            }

            val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
            val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME))
                ?: return@use null
            val sizeBytes = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE))
            val modifiedTimeMs =
                cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)) * 1000L

            LogFileItem(
                fileName = name,
                storageReference = Uri.withAppendedPath(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    id.toString(),
                ).toString(),
                sizeBytes = sizeBytes,
                modifiedTimeMs = modifiedTimeMs,
            )
        }
    }

    private fun queryMediaStoreLog(uri: Uri): LogFileItem? {
        val projection = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )

        return context.contentResolver.query(
            uri,
            projection,
            null,
            null,
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) {
                return@use null
            }

            val fileName = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME))
                ?: return@use null
            val sizeBytes = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE))
            val modifiedTimeMs =
                cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)) * 1000L

            LogFileItem(
                fileName = fileName,
                storageReference = uri.toString(),
                sizeBytes = sizeBytes,
                modifiedTimeMs = modifiedTimeMs,
            )
        }
    }

    private fun listMediaStoreLogs(): List<LogFileItem> {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )
        val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"

        return context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            sortOrder,
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val relativePathColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
            val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val modifiedColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)

            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idColumn)
                    val fileName = cursor.getString(nameColumn) ?: continue
                    val relativePath = cursor.getString(relativePathColumn).orEmpty()
                    val sizeBytes = cursor.getLong(sizeColumn)
                    val modifiedTimeMs = cursor.getLong(modifiedColumn) * 1000L
                    val uri = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id.toString())

                    val isOurLog =
                        isManagedLogFileName(fileName) &&
                            fileName.endsWith(".csv", ignoreCase = true) &&
                            relativePath.contains("AccelLogger")
                    if (isOurLog) {
                        add(
                            LogFileItem(
                                fileName = fileName,
                                storageReference = uri.toString(),
                                sizeBytes = sizeBytes,
                                modifiedTimeMs = modifiedTimeMs,
                            ),
                        )
                    }
                }
            }
        } ?: emptyList()
    }

    @Suppress("DEPRECATION")
    private fun listLegacyLogs(): List<LogFileItem> {
        val directory = context.getExternalFilesDir(null) ?: return emptyList()
        val files = directory.listFiles { file ->
            file.isFile &&
                file.extension.equals("csv", ignoreCase = true) &&
                isManagedLogFileName(file.name)
        }
            ?: return emptyList()

        return files
            .sortedByDescending { it.lastModified() }
            .map {
                LogFileItem(
                    fileName = it.name,
                    storageReference = it.absolutePath,
                    sizeBytes = it.length(),
                    modifiedTimeMs = it.lastModified(),
                )
            }
    }

    private fun publishLogItem(item: LogFileItem?) {
        if (item == null) {
            return
        }

        val parsedUri = Uri.parse(item.storageReference)
        if (parsedUri.scheme != "content") {
            return
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
        }
        context.contentResolver.update(parsedUri, values, null, null)
    }

    private fun bufferedWriter(outputStream: OutputStream): BufferedWriter {
        return BufferedWriter(OutputStreamWriter(outputStream, Charsets.UTF_8))
    }

    companion object {
        private const val FILE_URI_PREFERENCES_NAME = "log_file_manager_file_uris"
        private const val PRIMARY_LOG_FILE_FORMAT_VERSION_SUFFIX = "_v3"
        private const val GEOLOCATION_LOG_FILE_FORMAT_VERSION_SUFFIX = "_v2"
        private val MANAGED_LOG_DAY_PATTERN = Regex(
            """^(?:accelerometer_log_|accelerometer_geolocation_)(\d{4}-\d{2}-\d{2})_.*$""",
        )
        private const val PRIMARY_CSV_HEADER =
            "utc_timestamp;sample_index;elapsed_ms;event_timestamp_ns;system_time_ms;x_mps2;y_mps2;z_mps2;magnitude_mps2;g_force;accuracy"
        private const val GEOLOCATION_CSV_HEADER =
            "event_trigger_utc;event_peak_utc;event_window_start_utc;event_window_end_utc;event_trigger_ms;event_peak_ms;event_window_start_ms;event_window_end_ms;trigger_sample_index;peak_sample_index;peak_magnitude_mps2;peak_g_force;gps_status;gps_fix_utc;gps_fix_ms;gps_latitude;gps_longitude;gps_accuracy_m;gps_provider;wifi_status;wifi_observed_utc;wifi_observed_ms;wifi_bssids;ble_status;ble_observed_utc;ble_observed_ms;ble_beacons"

        private fun primaryDailyFileName(timestampMs: Long): String {
            return "accelerometer_log_${dayKeyFor(timestampMs)}${PRIMARY_LOG_FILE_FORMAT_VERSION_SUFFIX}.csv"
        }

        private fun geolocationDailyFileName(timestampMs: Long): String {
            return "accelerometer_geolocation_${dayKeyFor(timestampMs)}${GEOLOCATION_LOG_FILE_FORMAT_VERSION_SUFFIX}.csv"
        }

        private fun isManagedLogFileName(fileName: String): Boolean {
            return isPrimaryLogFileName(fileName) ||
                fileName.startsWith("accelerometer_geolocation_")
        }

        fun dayKeyOfManagedLogFile(fileName: String): String? {
            val match = MANAGED_LOG_DAY_PATTERN.matchEntire(fileName) ?: return null
            val dayKey = match.groupValues[1]
            return runCatching { LocalDate.parse(dayKey) }.getOrNull()?.toString()
        }

        fun isCurrentDayManagedLogFile(fileName: String, nowMs: Long = System.currentTimeMillis()): Boolean {
            if (!isManagedLogFileName(fileName)) {
                return false
            }

            val todayKey = dayKeyFor(nowMs)
            return fileName.startsWith("accelerometer_log_${todayKey}_") ||
                fileName.startsWith("accelerometer_geolocation_${todayKey}_")
        }

        private fun isPrimaryLogFileName(fileName: String): Boolean {
            return fileName.startsWith("accelerometer_log_")
        }

        private fun dayKeyFor(timestampMs: Long): String {
            return Instant.ofEpochMilli(timestampMs)
                .atZone(ZoneId.systemDefault())
                .toLocalDate()
                .toString()
        }
    }
}
