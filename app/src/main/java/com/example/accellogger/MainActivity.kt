package com.example.accellogger

import android.accounts.Account
import android.app.ActivityManager
import android.app.TimePickerDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.format.DateFormat
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.core.widget.doAfterTextChanged
import com.example.accellogger.databinding.ActivityMainBinding
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.android.gms.common.api.ApiException
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.chip.Chip
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private data class EmailBatteryDeliveryConfig(
        val isConfigured: Boolean,
        val accountLabel: String?,
        val recipients: List<String>,
        val nightlyHour: Int,
        val nightlyMinute: Int,
    )

    private companion object {
        const val GOOGLE_ACCOUNT_TYPE = "com.google"
        const val STATE_TRACE_MODES = "state_trace_modes"
        const val STATE_GRAPH_ZOOM = "state_graph_zoom"
        const val STATE_GRAPH_OFFSET = "state_graph_offset"
    }

    private lateinit var binding: ActivityMainBinding
    private val viewModel: MainViewModel by viewModels()
    private val eventWindowTraceModes = linkedSetOf(EventWindowGraphView.TraceMode.MAGNITUDE)
    private var renderedEmailRecipients: List<String> = emptyList()
    private var lastEmailBatteryDeliveryConfig: EmailBatteryDeliveryConfig? = null
    private var isNightlyEmailBackgroundRestricted = false
    private var isNightlyEmailBatteryExempt = false
    private var isBatterySettingsUnavailable = false
    private val googleAccountSignInHelper by lazy { GoogleAccountSignInHelper(this) }
    private val geolocationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grantResults ->
            if (grantResults.values.any { granted -> !granted }) {
                Toast.makeText(this, R.string.geolocation_permissions_limited, Toast.LENGTH_LONG).show()
            }
            viewModel.startLogging()
        }
    private val driveSignInLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        handleDriveSignInResult(result.data)
    }
    private val gmailConsentLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                EmailDeliveryScheduler.syncSchedule(this)
                viewModel.sendLogsByEmailNow()
            } else {
                handleEvent(MainUiEvent.Error(getString(R.string.email_consent_cancelled)))
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets()
        binding.titleText.text = buildTitleText()
        binding.traceMagnitudeButton.isChecked = true
        renderEventWindowLegend()
        binding.eventWindowTraceToggleGroup.addOnButtonCheckedListener(
            MaterialButtonToggleGroup.OnButtonCheckedListener { _, checkedId, isChecked ->
                val traceMode = when (checkedId) {
                    R.id.traceMagnitudeButton -> EventWindowGraphView.TraceMode.MAGNITUDE
                    R.id.traceXButton -> EventWindowGraphView.TraceMode.X
                    R.id.traceYButton -> EventWindowGraphView.TraceMode.Y
                    R.id.traceZButton -> EventWindowGraphView.TraceMode.Z
                    else -> null
                }
                if (traceMode == null) {
                    return@OnButtonCheckedListener
                }

                if (isChecked) {
                    eventWindowTraceModes.add(traceMode)
                } else {
                    eventWindowTraceModes.remove(traceMode)
                }

                if (eventWindowTraceModes.isEmpty()) {
                    eventWindowTraceModes.add(EventWindowGraphView.TraceMode.MAGNITUDE)
                    binding.traceMagnitudeButton.isChecked = true
                    return@OnButtonCheckedListener
                }

                binding.eventWindowGraphView.setData(
                    viewModel.uiState.value.latestEventWindowPreview,
                    viewModel.uiState.value.eventTriggerThresholdG * METERS_PER_SECOND_SQUARED_PER_G,
                    eventWindowTraceModes.toSet(),
                )
            },
        )
        binding.eventWindowResetZoomButton.setOnClickListener {
            binding.eventWindowGraphView.resetZoom()
        }
        restoreEventWindowControls(savedInstanceState)

        binding.sampleRateInput.setText(viewModel.uiState.value.sampleRateHz.toString())
        binding.sampleRateInput.doAfterTextChanged { text ->
            val sampleRateHz = text?.toString()?.toIntOrNull()
            if (sampleRateHz != null) {
                viewModel.setSampleRateHz(sampleRateHz)
            }
        }
        binding.thresholdInput.setText(formatThresholdG(viewModel.uiState.value.eventTriggerThresholdG))
        binding.thresholdInput.doAfterTextChanged { text ->
            val eventTriggerThresholdG = parseThresholdInput(text)
            if (eventTriggerThresholdG != null) {
                viewModel.setEventTriggerThresholdG(eventTriggerThresholdG)
            }
        }
        binding.eventWindowInput.setText(viewModel.uiState.value.eventWindowMs.toString())
        binding.eventWindowInput.doAfterTextChanged { text ->
            val eventWindowMs = text?.toString()?.toIntOrNull()
            if (eventWindowMs != null) {
                viewModel.setEventWindowMs(eventWindowMs)
            }
        }

        binding.startStopButton.setOnClickListener {
            if (viewModel.uiState.value.isLogging) {
                viewModel.stopLogging()
            } else {
                startLoggingWithPermissions()
            }
        }
        binding.shareLastLogButton.setOnClickListener { shareLastLog() }
        binding.chooseSyncFolderButton.setOnClickListener {
            showDriveSignInHelp()
        }
        binding.syncNowButton.setOnClickListener {
            viewModel.syncNow()
        }
        binding.disableSyncButton.setOnClickListener {
            googleAccountSignInHelper.signOut()
            viewModel.clearAutoSync()
        }
        binding.addEmailRecipientButton.setOnClickListener {
            submitEmailRecipient()
        }
        binding.emailRecipientInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitEmailRecipient()
                true
            } else {
                false
            }
        }
        binding.changeEmailTimeButton.setOnClickListener {
            val state = viewModel.uiState.value
            TimePickerDialog(
                this,
                { _, hour, minute -> viewModel.setNightlyEmailTime(hour, minute) },
                state.emailNightlyHour,
                state.emailNightlyMinute,
                DateFormat.is24HourFormat(this),
            ).show()
        }
        binding.openEmailBatterySettingsButton.setOnClickListener {
            openEmailBatterySettings()
        }
        binding.sendEmailNowButton.setOnClickListener {
            requestSendLogsByEmailNow()
        }
        binding.viewLogsButton.setOnClickListener {
            startActivity(Intent(this, LogsActivity::class.java))
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect(::render)
                }
                launch {
                    viewModel.events.collect(::handleEvent)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateEmailBatteryDeliveryControl(
            viewModel.uiState.value,
            forceRestrictionRefresh = true,
        )
    }

    override fun onStart() {
        super.onStart()
        viewModel.onAppVisible()
    }

    override fun onStop() {
        super.onStop()
        viewModel.onAppHidden()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(
            STATE_TRACE_MODES,
            ArrayList(eventWindowTraceModes.map(EventWindowGraphView.TraceMode::name)),
        )
        val graphState = binding.eventWindowGraphView.viewState()
        outState.putFloat(STATE_GRAPH_ZOOM, graphState.zoom)
        outState.putFloat(STATE_GRAPH_OFFSET, graphState.offset)
    }

    private fun render(state: MainUiState) {
        val sensorDetails = state.sensorDetails
        binding.sensorUnavailableText.visibility =
            if (state.sensorAvailable) android.view.View.GONE else android.view.View.VISIBLE

        binding.sensorNameText.text = getString(
            R.string.sensor_name_label,
            sensorDetails?.name ?: getString(R.string.unknown_sensor_value),
        )
        binding.sensorVendorText.text = getString(
            R.string.sensor_vendor_label,
            sensorDetails?.vendor ?: getString(R.string.unknown_sensor_value),
        )
        binding.sensorRangeText.text = getString(
            R.string.sensor_range_label,
            sensorDetails?.maximumRange ?: 0f,
        )
        binding.sensorResolutionText.text = getString(
            R.string.sensor_resolution_label,
            sensorDetails?.resolution ?: 0f,
        )
        binding.sensorPowerText.text = getString(
            R.string.sensor_power_label,
            sensorDetails?.powerMilliAmps ?: 0f,
        )

        val currentSample = state.currentSample
        binding.xValueText.text = getString(R.string.x_value_label, currentSample?.x ?: 0f)
        binding.yValueText.text = getString(R.string.y_value_label, currentSample?.y ?: 0f)
        binding.zValueText.text = getString(R.string.z_value_label, currentSample?.z ?: 0f)
        binding.magnitudeValueText.text = getString(
            R.string.magnitude_value_label,
            currentSample?.magnitude ?: 0.0,
        )
        binding.gForceValueText.text = getString(
            R.string.g_force_value_label,
            currentSample?.gForce ?: 0.0,
        )
        val latestEventWindowPreview = state.latestEventWindowPreview
        binding.eventWindowSummaryText.text = if (latestEventWindowPreview == null) {
            getString(R.string.event_window_graph_empty)
        } else {
            getString(
                if (latestEventWindowPreview.isLive) {
                    R.string.event_window_graph_summary_live
                } else {
                    R.string.event_window_graph_summary
                },
                latestEventWindowPreview.samples.size,
                latestEventWindowPreview.peakMagnitudeMps2,
            )
        }
        binding.eventWindowGraphView.setData(
            latestEventWindowPreview,
            state.eventTriggerThresholdG * METERS_PER_SECOND_SQUARED_PER_G,
            eventWindowTraceModes.toSet(),
        )

        binding.statusText.text = getString(R.string.status_label, state.statusText)
        binding.elapsedTimeText.text = getString(
            R.string.elapsed_time_label,
            formatElapsed(state.elapsedMs),
        )
        binding.samplesText.text = getString(R.string.samples_label, state.sampleCount)
        syncInputValue(binding.sampleRateInput, state.sampleRateHz.toString())
        syncInputValue(binding.thresholdInput, formatThresholdG(state.eventTriggerThresholdG))
        syncInputValue(binding.eventWindowInput, state.eventWindowMs.toString())

        binding.startStopButton.isEnabled = state.sensorAvailable
        binding.startStopButton.text = if (state.isLogging) {
            getString(R.string.stop_logging)
        } else {
            getString(R.string.start_logging)
        }
        binding.sampleRateInput.isEnabled = state.sensorAvailable && !state.isLogging
        binding.thresholdInput.isEnabled = state.sensorAvailable && !state.isLogging
        binding.eventWindowInput.isEnabled = state.sensorAvailable && !state.isLogging

        val hasLastLog = !state.lastSavedStorageReference.isNullOrBlank()
        binding.shareLastLogButton.isEnabled = hasLastLog
        binding.lastFileText.text = getString(
            R.string.last_file_label,
            state.lastSavedFileName ?: getString(R.string.no_log_saved),
        )
        binding.syncStatusText.text = if (state.autoSyncEnabled) {
            getString(
                R.string.auto_sync_status_enabled,
                state.autoSyncDestinationLabel.orEmpty(),
            )
        } else {
            getString(R.string.auto_sync_status_disabled)
        }
        binding.lastSyncStatusText.text = state.autoSyncLastStatusText
        binding.chooseSyncFolderButton.text = if (state.autoSyncEnabled) {
            getString(R.string.change_sync_folder)
        } else {
            getString(R.string.choose_sync_folder)
        }
        binding.syncNowButton.visibility = if (state.autoSyncEnabled) {
            android.view.View.VISIBLE
        } else {
            android.view.View.GONE
        }
        binding.disableSyncButton.visibility = if (state.autoSyncEnabled) {
            android.view.View.VISIBLE
        } else {
            android.view.View.GONE
        }

        binding.emailDeliveryStatusText.text = state.emailDeliveryStatusText
        binding.emailDeliveryLastStatusText.text = state.emailDeliveryLastStatusText
        updateEmailBatteryDeliveryControl(state)
        binding.changeEmailTimeButton.text = getString(
            R.string.change_email_time,
            formatNightlyTime(state.emailNightlyHour, state.emailNightlyMinute),
        )
        binding.sendEmailNowButton.isEnabled = state.autoSyncEnabled && state.emailRecipients.isNotEmpty()
        binding.emailRecipientsEmptyText.visibility = if (state.emailRecipients.isEmpty()) {
            android.view.View.VISIBLE
        } else {
            android.view.View.GONE
        }
        if (state.emailRecipients != renderedEmailRecipients) {
            binding.emailRecipientsChipGroup.removeAllViews()
            state.emailRecipients.forEach { email ->
                val chip = Chip(this).apply {
                    text = email
                    isCloseIconVisible = true
                    setOnCloseIconClickListener { viewModel.removeEmailRecipient(email) }
                }
                binding.emailRecipientsChipGroup.addView(chip)
            }
            renderedEmailRecipients = state.emailRecipients.toList()
        }
    }

    private fun updateEmailBatteryDeliveryControl(
        state: MainUiState,
        forceRestrictionRefresh: Boolean = false,
    ) {
        val config = EmailBatteryDeliveryConfig(
            isConfigured = state.autoSyncEnabled && state.emailRecipients.isNotEmpty(),
            accountLabel = state.autoSyncDestinationLabel,
            recipients = state.emailRecipients.toList(),
            nightlyHour = state.emailNightlyHour,
            nightlyMinute = state.emailNightlyMinute,
        )
        val configurationChanged = config != lastEmailBatteryDeliveryConfig
        if (configurationChanged || forceRestrictionRefresh) {
            if (configurationChanged) {
                isBatterySettingsUnavailable = false
            }
            lastEmailBatteryDeliveryConfig = config
            refreshBackgroundRestrictionStatus(config.isConfigured)
        }

        binding.emailBatteryDeliveryHintText.visibility =
            if (config.isConfigured && !isNightlyEmailBackgroundRestricted && !isNightlyEmailBatteryExempt) {
                android.view.View.VISIBLE
            } else {
                android.view.View.GONE
            }
        binding.emailBackgroundRestrictedWarningText.visibility =
            if (config.isConfigured && isNightlyEmailBackgroundRestricted) {
                android.view.View.VISIBLE
            } else {
                android.view.View.GONE
            }
        binding.openEmailBatterySettingsButton.visibility =
            if (config.isConfigured) android.view.View.VISIBLE else android.view.View.GONE
        binding.emailBatterySettingsUnavailableText.visibility =
            if (config.isConfigured && isBatterySettingsUnavailable) {
                android.view.View.VISIBLE
            } else {
                android.view.View.GONE
            }
    }

    private fun refreshBackgroundRestrictionStatus(isNightlyEmailConfigured: Boolean) {
        if (!isNightlyEmailConfigured) {
            isNightlyEmailBackgroundRestricted = false
            isNightlyEmailBatteryExempt = false
            return
        }

        val activityManager = getSystemService(ACTIVITY_SERVICE) as? ActivityManager
        val powerManager = getSystemService(POWER_SERVICE) as? PowerManager
        isNightlyEmailBatteryExempt =
            powerManager?.isIgnoringBatteryOptimizations(packageName) == true
        isNightlyEmailBackgroundRestricted =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                activityManager?.isBackgroundRestricted == true
    }

    private fun openEmailBatterySettings() {
        isBatterySettingsUnavailable = false
        binding.emailBatterySettingsUnavailableText.visibility = android.view.View.GONE

        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            isBatterySettingsUnavailable = true
            binding.emailBatterySettingsUnavailableText.visibility = android.view.View.VISIBLE
        }
    }

    private fun handleEvent(event: MainUiEvent) {
        when (event) {
            is MainUiEvent.Error -> {
                MaterialAlertDialogBuilder(this)
                    .setMessage(event.message)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }

            is MainUiEvent.Info -> {
                Toast.makeText(this, event.message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun submitEmailRecipient() {
        val rawEmail = binding.emailRecipientInput.text?.toString().orEmpty()
        if (viewModel.addEmailRecipient(rawEmail)) {
            binding.emailRecipientInput.text?.clear()
        }
    }

    private fun shareLastLog() {
        val storageReference = viewModel.uiState.value.lastSavedStorageReference
        if (storageReference.isNullOrBlank()) {
            handleEvent(MainUiEvent.Error(getString(R.string.export_error_no_file)))
            return
        }

        startActivity(
            Intent.createChooser(
                ShareHelper.createShareIntent(this, storageReference),
                getString(R.string.share_sheet_title),
            ),
        )
    }

    private fun startLoggingWithPermissions() {
        val missingPermissions = GeolocationEvidenceCollector.missingRuntimePermissions(this)
        if (missingPermissions.isEmpty()) {
            viewModel.startLogging()
            return
        }

        geolocationPermissionLauncher.launch(missingPermissions)
    }

    private fun restoreEventWindowControls(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) {
            return
        }

        val modeNames = savedInstanceState.getStringArrayList(STATE_TRACE_MODES).orEmpty()
        if (modeNames.isNotEmpty()) {
            eventWindowTraceModes.clear()
            modeNames.mapNotNullTo(eventWindowTraceModes) { modeName ->
                EventWindowGraphView.TraceMode.entries.firstOrNull { it.name == modeName }
            }
        }
        if (eventWindowTraceModes.isEmpty()) {
            eventWindowTraceModes.add(EventWindowGraphView.TraceMode.MAGNITUDE)
        }

        binding.traceMagnitudeButton.isChecked = EventWindowGraphView.TraceMode.MAGNITUDE in eventWindowTraceModes
        binding.traceXButton.isChecked = EventWindowGraphView.TraceMode.X in eventWindowTraceModes
        binding.traceYButton.isChecked = EventWindowGraphView.TraceMode.Y in eventWindowTraceModes
        binding.traceZButton.isChecked = EventWindowGraphView.TraceMode.Z in eventWindowTraceModes

        val savedZoom = savedInstanceState.getFloat(STATE_GRAPH_ZOOM, 1f)
        val savedOffset = savedInstanceState.getFloat(STATE_GRAPH_OFFSET, 0f)
        binding.eventWindowGraphView.restoreViewState(
            EventWindowGraphView.ViewState(
                zoom = savedZoom,
                offset = savedOffset,
            ),
        )
    }

    private fun renderEventWindowLegend() {
        val separator = "   "
        val legend = SpannableStringBuilder()
        appendLegendItem(
            builder = legend,
            label = getString(R.string.event_window_trace_magnitude_legend),
            color = getColor(R.color.accel_primary),
        )
        legend.append(separator)
        appendLegendItem(
            builder = legend,
            label = getString(R.string.event_window_trace_x_legend),
            color = getColor(R.color.accel_trace_x),
        )
        legend.append(separator)
        appendLegendItem(
            builder = legend,
            label = getString(R.string.event_window_trace_y_legend),
            color = getColor(R.color.accel_trace_y),
        )
        legend.append(separator)
        appendLegendItem(
            builder = legend,
            label = getString(R.string.event_window_trace_z_legend),
            color = getColor(R.color.accel_trace_z),
        )
        binding.eventWindowLegendText.text = legend
    }

    private fun appendLegendItem(
        builder: SpannableStringBuilder,
        label: String,
        color: Int,
    ) {
        val start = builder.length
        builder.append(label)
        builder.setSpan(ForegroundColorSpan(color), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun requestSendLogsByEmailNow() {
        val accountEmail = viewModel.uiState.value.autoSyncDestinationLabel
        if (accountEmail.isNullOrBlank()) {
            viewModel.sendLogsByEmailNow()
            return
        }

        lifecycleScope.launch {
            val consentIntent = withContext(Dispatchers.IO) {
                try {
                    GoogleAuthUtil.getToken(
                        applicationContext,
                        Account(accountEmail, GOOGLE_ACCOUNT_TYPE),
                        "oauth2:${DriveSyncConstants.GMAIL_SEND_SCOPE_URL}",
                    )
                    null
                } catch (exception: UserRecoverableAuthException) {
                    exception.intent
                } catch (exception: CancellationException) {
                    throw exception
                } catch (_: Exception) {
                    null
                }
            }

            if (consentIntent != null) {
                gmailConsentLauncher.launch(consentIntent)
            } else {
                viewModel.sendLogsByEmailNow()
            }
        }
    }

    private fun showDriveSignInHelp() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.choose_sync_folder)
            .setMessage(getString(R.string.drive_sign_in_help))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.sign_in_with_google) { _, _ ->
                if (viewModel.uiState.value.autoSyncEnabled) {
                    googleAccountSignInHelper.signOut {
                        driveSignInLauncher.launch(googleAccountSignInHelper.signInIntent)
                    }
                } else {
                    driveSignInLauncher.launch(googleAccountSignInHelper.signInIntent)
                }
            }
            .show()
    }

    private fun handleDriveSignInResult(data: Intent?) {
        val task = googleAccountSignInHelper.getSignedInAccountFromIntent(data)
        try {
            val account = task.getResult(ApiException::class.java)
            val email = account.email
            if (email.isNullOrBlank()) {
                handleEvent(MainUiEvent.Error(getString(R.string.drive_sign_in_error, -1)))
                return
            }
            viewModel.configureDriveSync(email)
        } catch (exception: ApiException) {
            handleEvent(MainUiEvent.Error(getString(R.string.drive_sign_in_error, exception.statusCode)))
        }
    }

    private fun formatNightlyTime(hour: Int, minute: Int): String {
        return String.format(Locale.US, "%02d:%02d", hour, minute)
    }
    private fun formatElapsed(elapsedMs: Long): String {
        val hours = TimeUnit.MILLISECONDS.toHours(elapsedMs)
        val minutes = TimeUnit.MILLISECONDS.toMinutes(elapsedMs) % 60
        val seconds = TimeUnit.MILLISECONDS.toSeconds(elapsedMs) % 60
        return String.format("%02d:%02d:%02d", hours, minutes, seconds)
    }

    private fun parseThresholdInput(text: CharSequence?): Double? {
        return text
            ?.toString()
            ?.trim()
            ?.replace(',', '.')
            ?.toDoubleOrNull()
    }

    private fun formatThresholdG(value: Double): String {
        return NumberFormat.getNumberInstance().apply {
            maximumFractionDigits = 2
            minimumFractionDigits = 0
            isGroupingUsed = false
        }.format(value)
    }

    private fun syncInputValue(editText: EditText, value: String) {
        if (editText.hasFocus()) {
            return
        }
        if (editText.text?.toString() == value) {
            return
        }
        editText.setText(value)
    }

    private fun buildTitleText(): CharSequence {
        val appName = getString(R.string.app_name)
        val versionText = getString(R.string.app_version_label, BuildConfig.VERSION_NAME)
        return SpannableStringBuilder(appName).apply {
            append(' ')
            val versionStart = length
            append(versionText)
            setSpan(RelativeSizeSpan(0.55f), versionStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun applySystemBarInsets() {
        val root = binding.root
        val initialLeft = root.paddingLeft
        val initialTop = root.paddingTop
        val initialRight = root.paddingRight
        val initialBottom = root.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(
                initialLeft + systemBars.left,
                initialTop + systemBars.top,
                initialRight + systemBars.right,
                initialBottom + systemBars.bottom,
            )
            insets
        }

        ViewCompat.requestApplyInsets(root)
    }
}
