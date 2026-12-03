package com.example.accellogger

import android.app.Application
import android.content.SharedPreferences
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val logFileManager = LogFileManager(appContext)
    private val autoSyncPreferences = AutoSyncPreferences(appContext)
    private val emailDeliveryPreferences = EmailDeliveryPreferences(appContext)
    private val accelerometerLogger = AccelerometerLogger(
        context = appContext,
        onSample = {},
        onLiveReading = ::onLiveReading,
        onError = ::emitError,
    )

    private val _events = MutableSharedFlow<MainUiEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<MainUiEvent> = _events.asSharedFlow()
    private val autoSyncChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        refreshAutoSyncConfig()
    }

    private val emailDeliveryChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        refreshEmailDeliveryConfig()
    }

    private val _uiState = MutableStateFlow(
        MainUiState.initial(
            sensorAvailable = accelerometerLogger.hasAccelerometer(),
            sensorDetails = accelerometerLogger.sensorDetails(),
            lastLog = logFileManager.latestLog(),
        ).copy(
            statusText = if (accelerometerLogger.hasAccelerometer()) {
                appContext.getString(R.string.status_sensor_ready)
            } else {
                appContext.getString(R.string.sensor_unavailable)
            },
        ),
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private var appVisible = false

    init {
        autoSyncPreferences.registerChangeListener(autoSyncChangeListener)
        emailDeliveryPreferences.registerChangeListener(emailDeliveryChangeListener)
        refreshAutoSyncConfig()
        refreshEmailDeliveryConfig()
        EmailDeliveryScheduler.syncSchedule(appContext)
        if (autoSyncPreferences.loadConfig().isEnabled) {
            LogSyncScheduler.enable(appContext)
        }
        viewModelScope.launch {
            LoggingService.state.collect(::applyLoggingState)
        }
        viewModelScope.launch {
            LoggingService.events.collect { event -> _events.emit(event) }
        }
    }

    fun onAppVisible() {
        appVisible = true
        refreshLastSavedLog()
        refreshAutoSyncConfig()
        refreshEmailDeliveryConfig()
        if (_uiState.value.sensorAvailable && !_uiState.value.isLogging) {
            accelerometerLogger.startLiveUpdates(_uiState.value.sampleRateHz)
        }
    }

    fun onAppHidden() {
        appVisible = false
        if (!_uiState.value.isLogging) {
            accelerometerLogger.stop()
        }
    }

    fun setSampleRateHz(sampleRateHz: Int) {
        if (sampleRateHz <= 0) {
            return
        }

        _uiState.update { it.copy(sampleRateHz = sampleRateHz) }

        if (_uiState.value.sensorAvailable && !_uiState.value.isLogging && appVisible) {
            accelerometerLogger.startLiveUpdates(sampleRateHz)
        }
    }

    fun setEventTriggerThresholdG(eventTriggerThresholdG: Double) {
        if (eventTriggerThresholdG <= 0.0) {
            return
        }

        _uiState.update { it.copy(eventTriggerThresholdG = eventTriggerThresholdG) }
    }

    fun setEventWindowMs(eventWindowMs: Int) {
        if (eventWindowMs <= 0) {
            return
        }

        _uiState.update { it.copy(eventWindowMs = eventWindowMs) }
    }

    fun startLogging() {
        val state = _uiState.value
        if (!state.sensorAvailable) {
            emitError(appContext.getString(R.string.sensor_unavailable))
            return
        }
        if (state.isLogging) {
            return
        }

        accelerometerLogger.stop()
        ContextCompat.startForegroundService(
            appContext,
            LoggingService.startIntent(
                appContext,
                state.sampleRateHz,
                state.eventTriggerThresholdG,
                state.eventWindowMs,
            ),
        )
    }

    fun stopLogging() {
        if (!_uiState.value.isLogging) {
            return
        }

        appContext.startService(LoggingService.stopIntent(appContext))
    }

    fun configureDriveSync(accountEmail: String) {
        autoSyncPreferences.saveAccount(accountEmail)
        autoSyncPreferences.markSyncQueued(getString(R.string.sync_status_detail_queued))
        LogSyncScheduler.enable(appContext)
        EmailDeliveryScheduler.syncSchedule(appContext)
        refreshAutoSyncConfig()
        refreshEmailDeliveryConfig()
        _events.tryEmit(MainUiEvent.Info(getString(R.string.auto_sync_configured_message, accountEmail)))
    }

    fun clearAutoSync() {
        autoSyncPreferences.clearAccount()
        LogSyncScheduler.disable(appContext)
        EmailDeliveryScheduler.cancelAll(appContext)
        refreshAutoSyncConfig()
        refreshEmailDeliveryConfig()
        _events.tryEmit(MainUiEvent.Info(getString(R.string.auto_sync_disabled_message)))
    }

    fun syncNow() {
        if (!autoSyncPreferences.loadConfig().isEnabled) {
            emitError(getString(R.string.auto_sync_not_configured_error))
            return
        }

        autoSyncPreferences.markSyncQueued(getString(R.string.sync_status_detail_queued))
        LogSyncScheduler.enqueueImmediate(appContext)
        _events.tryEmit(MainUiEvent.Info(getString(R.string.auto_sync_sync_now_message)))
    }

    fun addEmailRecipient(rawEmail: String): Boolean {
        val result = emailDeliveryPreferences.addRecipient(rawEmail)
        val added = result == AddRecipientResult.ADDED
        when (result) {
            AddRecipientResult.ADDED -> _events.tryEmit(
                MainUiEvent.Info(getString(R.string.email_recipient_added, rawEmail.trim())),
            )
            AddRecipientResult.ALREADY_EXISTS -> emitError(getString(R.string.email_recipient_duplicate))
            AddRecipientResult.INVALID -> emitError(getString(R.string.email_recipient_invalid))
        }
        EmailDeliveryScheduler.syncSchedule(appContext)
        refreshEmailDeliveryConfig()
        return added
    }

    fun removeEmailRecipient(email: String) {
        if (emailDeliveryPreferences.removeRecipient(email)) {
            _events.tryEmit(MainUiEvent.Info(getString(R.string.email_recipient_removed, email)))
        }
        EmailDeliveryScheduler.syncSchedule(appContext)
        refreshEmailDeliveryConfig()
    }

    fun setNightlyEmailTime(hour: Int, minute: Int) {
        val config = EmailDeliveryScheduler.updateNightlyTime(appContext, hour, minute)
        refreshEmailDeliveryConfig()
        _events.tryEmit(
            MainUiEvent.Info(
                getString(
                    R.string.email_time_updated,
                    formatNightlyTime(config.nightlyHour, config.nightlyMinute),
                ),
            ),
        )
    }

    fun sendLogsByEmailNow() {
        if (!autoSyncPreferences.loadConfig().isEnabled) {
            emitError(getString(R.string.email_send_now_requires_google))
            return
        }
        if (!emailDeliveryPreferences.loadConfig().hasRecipients) {
            emitError(getString(R.string.email_send_now_requires_recipients))
            return
        }

        emailDeliveryPreferences.markQueued(getString(R.string.email_status_detail_queued))
        EmailDeliveryScheduler.enqueueImmediate(appContext)
        _events.tryEmit(MainUiEvent.Info(getString(R.string.email_send_now_queued)))
    }

    private fun refreshLastSavedLog() {
        val latest = logFileManager.latestLog()
        _uiState.update {
            it.copy(
                lastSavedFileName = latest?.fileName,
                lastSavedStorageReference = latest?.storageReference,
            )
        }
    }

    private fun refreshAutoSyncConfig() {
        val config = autoSyncPreferences.loadConfig()
        val syncStatus = autoSyncPreferences.loadSyncStatus()
        _uiState.update {
            it.copy(
                autoSyncEnabled = config.isEnabled,
                autoSyncDestinationLabel = config.accountEmail,
                autoSyncLastStatusText = formatAutoSyncLastStatus(config.isEnabled, syncStatus),
            )
        }
    }

    private fun refreshEmailDeliveryConfig() {
        val config = emailDeliveryPreferences.loadConfig()
        val emailStatus = emailDeliveryPreferences.loadStatus()
        val isGoogleConfigured = autoSyncPreferences.loadConfig().isEnabled
        val nightlyTime = formatNightlyTime(config.nightlyHour, config.nightlyMinute)
        val deliveryStatusText = when {
            !config.hasRecipients -> getString(R.string.email_delivery_status_off)
            !isGoogleConfigured -> getString(
                R.string.email_delivery_status_needs_google,
                config.recipients.size,
                nightlyTime,
            )
            else -> getString(
                R.string.email_delivery_status_enabled,
                nightlyTime,
                config.recipients.size,
            )
        }
        val lastStatusText = when {
            !config.hasRecipients -> getString(R.string.email_delivery_last_status_off)
            emailStatus.state == EmailDeliveryStatus.STATE_NEVER -> {
                getString(R.string.email_delivery_last_status_never)
            }
            else -> {
                val detail = emailStatus.detail ?: defaultEmailStatusDetail(emailStatus.state)
                val detailWithTime = emailStatus.updatedTimeMs?.let {
                    "$detail at ${formatTimestamp(it)}"
                } ?: detail
                getString(R.string.email_delivery_last_status_label, detailWithTime)
            }
        }
        _uiState.update {
            it.copy(
                emailRecipients = config.recipients,
                emailNightlyHour = config.nightlyHour,
                emailNightlyMinute = config.nightlyMinute,
                emailDeliveryStatusText = deliveryStatusText,
                emailDeliveryLastStatusText = lastStatusText,
            )
        }
    }

    private fun defaultEmailStatusDetail(state: String): String {
        return when (state) {
            EmailDeliveryStatus.STATE_QUEUED -> getString(R.string.email_status_detail_queued)
            EmailDeliveryStatus.STATE_RUNNING -> getString(R.string.email_status_detail_running)
            EmailDeliveryStatus.STATE_SUCCESS -> getString(R.string.email_status_detail_up_to_date)
            EmailDeliveryStatus.STATE_FAILURE -> getString(R.string.email_status_detail_retrying)
            else -> getString(R.string.email_status_detail_queued)
        }
    }

    private fun formatNightlyTime(hour: Int, minute: Int): String {
        return String.format(java.util.Locale.US, "%02d:%02d", hour, minute)
    }

    private fun formatAutoSyncLastStatus(
        isEnabled: Boolean,
        syncStatus: DriveSyncStatus,
    ): String {
        if (!isEnabled) {
            return getString(R.string.auto_sync_last_status_disabled)
        }

        val detail = when (syncStatus.state) {
            DriveSyncStatus.STATE_NEVER -> return getString(R.string.auto_sync_last_status_never)
            DriveSyncStatus.STATE_QUEUED -> syncStatus.detail ?: getString(R.string.sync_status_detail_queued)
            DriveSyncStatus.STATE_RUNNING -> syncStatus.detail ?: getString(R.string.sync_status_detail_running)
            DriveSyncStatus.STATE_SUCCESS -> syncStatus.detail ?: getString(R.string.sync_status_detail_up_to_date)
            DriveSyncStatus.STATE_FAILURE -> syncStatus.detail ?: getString(R.string.sync_status_detail_retrying)
            else -> syncStatus.detail ?: getString(R.string.sync_status_detail_queued)
        }

        val statusWithTime = syncStatus.updatedTimeMs?.let { timestampMs ->
            getString(
                R.string.sync_status_detail_with_time,
                detail,
                formatTimestamp(timestampMs),
            )
        } ?: detail

        return getString(R.string.auto_sync_last_status_label, statusWithTime)
    }

    private fun formatTimestamp(timestampMs: Long): String {
        return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            .format(Date(timestampMs))
    }

    private fun onLiveReading(sample: AccelSample) {
        if (_uiState.value.isLogging) {
            return
        }

        _uiState.update {
            it.copy(
                currentSample = sample,
            )
        }
    }

    private fun applyLoggingState(state: LoggingServiceState) {
        _uiState.update {
            it.copy(
                isLogging = state.isLogging,
                currentSample = state.currentSample ?: it.currentSample,
                latestEventWindowPreview = state.latestEventWindowPreview ?: it.latestEventWindowPreview,
                elapsedMs = if (state.isLogging || state.elapsedMs > 0L) {
                    state.elapsedMs
                } else {
                    it.elapsedMs
                },
                sampleCount = state.sampleCount,
                sampleRateHz = state.sampleRateHz,
                eventTriggerThresholdG = state.eventTriggerThresholdG,
                eventWindowMs = state.eventWindowMs,
                statusText = when {
                    state.isLogging -> appContext.getString(R.string.status_logging)
                    !it.sensorAvailable -> appContext.getString(R.string.sensor_unavailable)
                    state.sampleCount == 0L && state.elapsedMs == 0L -> it.statusText
                    else -> appContext.getString(R.string.status_idle)
                },
                lastSavedFileName = state.lastSavedFileName ?: it.lastSavedFileName,
                lastSavedStorageReference = state.lastSavedStorageReference ?: it.lastSavedStorageReference,
            )
        }

        if (!state.isLogging && appVisible && _uiState.value.sensorAvailable) {
            accelerometerLogger.startLiveUpdates(_uiState.value.sampleRateHz)
        }
    }

    private fun emitError(message: String) {
        _events.tryEmit(MainUiEvent.Error(message))
    }

    private fun getString(resId: Int, vararg formatArgs: Any): String {
        return appContext.getString(resId, *formatArgs)
    }

    override fun onCleared() {
        autoSyncPreferences.unregisterChangeListener(autoSyncChangeListener)
        emailDeliveryPreferences.unregisterChangeListener(emailDeliveryChangeListener)
        accelerometerLogger.stop()
        super.onCleared()
    }
}
