package com.example.ui.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.theme.KeepwiseComponentStyles
import com.example.R
import com.example.data.backup.drive.DriveAutoBackupFrequency
import com.example.data.backup.drive.DriveAvailableBackupsLoadState
import com.example.data.backup.drive.DriveBackupErrorCode
import com.example.data.backup.drive.DriveBackupLocalState
import com.example.data.backup.drive.DriveBackupOperationProgress
import com.example.data.backup.drive.DriveBackupStage
import com.example.data.backup.drive.DriveConnectionStatus
import com.example.data.backup.drive.DriveRemoteBackupItem
import com.example.domain.model.KeepwiseFormatters
import com.example.ui.components.KeepwiseTopBar
import com.example.ui.theme.KeepwiseIconSizes
import com.example.ui.theme.KeepwiseIcons
import com.example.ui.theme.LocalKeepwiseColors
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun BackupRestoreScreen(
    viewModel: SettingsViewModel,
    onNavigateBack: () -> Unit,
    initialImportUri: Uri? = null
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val snackbarHostState = remember { SnackbarHostState() }

    var availableBackupsExpanded by rememberSaveable { mutableStateOf(false) }
    var showFrequencyDialog by remember { mutableStateOf(false) }
    var showDisconnectConfirmDialog by remember { mutableStateOf(false) }

    val consentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        viewModel.completeGoogleDriveConnect(result.data)
    }

    val createBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            viewModel.exportPortableBackup(uri)
        }
    }

    val openBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.inspectBackupUri(uri)
        }
    }

    LaunchedEffect(initialImportUri) {
        val uri = initialImportUri ?: return@LaunchedEffect
        viewModel.inspectBackupUri(uri)
    }

    LaunchedEffect(state.pendingDriveConsentIntent) {
        val pendingIntent = state.pendingDriveConsentIntent ?: return@LaunchedEffect
        viewModel.consumeDriveConsentIntent()
        consentLauncher.launch(IntentSenderRequest.Builder(pendingIntent.intentSender).build())
    }

    LaunchedEffect(state.feedbackMessage) {
        val msg = state.feedbackMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearFeedback()
        }
    }

    val driveState = state.driveState ?: DriveBackupLocalState()
    val backupProgress = state.driveBackupProgress
    val isDriveConnected = !driveState.connectedEmail.isNullOrBlank() && !driveState.revocationPending
    val latestBackupMillis = maxOfNullable(driveState.lastBackupMillis, state.settings.lastBackupMillis)
    val effectiveStatus = when {
        backupProgress.isRunning || driveState.status == DriveConnectionStatus.IN_PROGRESS ->
            DriveConnectionStatus.IN_PROGRESS
        driveState.status == DriveConnectionStatus.NEEDS_ATTENTION -> DriveConnectionStatus.NEEDS_ATTENTION
        isDriveConnected && (latestBackupMillis != null || driveState.availableBackups.isNotEmpty()) ->
            DriveConnectionStatus.BACKED_UP
        isDriveConnected -> DriveConnectionStatus.CONNECTED
        else -> DriveConnectionStatus.NOT_CONNECTED
    }

    val launchSaveLocalBackupFile: () -> Unit = {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        createBackupLauncher.launch("keepwise_backup_$timestamp.hvbackup")
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            KeepwiseTopBar(
                title = stringResource(R.string.more_backup_restore_title),
                subtitle = stringResource(R.string.backup_restore_screen_subtitle),
                onNavigateBack = onNavigateBack
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 720.dp)
                    .testTag("backup_restore_list"),
                contentPadding = PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(0.dp)
            ) {
                // 1, 2, 3. Google Drive Account + Last Backup + Back Up Now
                item(key = "google_drive_section") {
                    WhatsAppStyleDriveSection(
                        status = effectiveStatus,
                        connectedEmail = driveState.connectedEmail,
                        lastBackupMillis = latestBackupMillis,
                        lastBackupSizeBytes = driveState.lastBackupSizeBytes,
                        errorMessage = backupProgress.errorMessage?.takeIf { backupProgress.isError }
                            ?: driveState.lastErrorMessage,
                        completedMessage = backupProgress.completedMessage,
                        backupProgress = backupProgress,
                        needsReconnect = driveState.status == DriveConnectionStatus.NEEDS_ATTENTION &&
                            (driveState.lastErrorCode == DriveBackupErrorCode.AUTH_REQUIRED ||
                                driveState.lastErrorCode == DriveBackupErrorCode.ACCOUNT_UNAVAILABLE),
                        isDriveConnected = isDriveConnected,
                        backupsPaused = driveState.autoBackupFrequency == DriveAutoBackupFrequency.OFF,
                        isActionBusy = state.isBusy,
                        canLaunchActivity = activity != null,
                        onConnectClick = { activity?.let { viewModel.connectGoogleDrive(it) } },
                        onDisconnectClick = { showDisconnectConfirmDialog = true },
                        onBackUpNowClick = {
                            if (isDriveConnected) {
                                viewModel.backupNowToDrive()
                            } else {
                                activity?.let { viewModel.connectGoogleDrive(it) }
                            }
                        },
                        onDismissCompletedOutcome = { viewModel.clearDriveBackupOutcome() }
                    )
                }

                item(key = "divider_after_drive") {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                }

                // 4. Backup Schedule Frequency & Mobile Data Settings
                item(key = "auto_backup_card") {
                    CompactBackupFrequencyRow(
                        frequency = driveState.autoBackupFrequency,
                        isDriveConnected = isDriveConnected,
                        nextScheduledBackupMillis = state.nextScheduledBackupMillis,
                        onClick = { showFrequencyDialog = true }
                    )
                }

                item(key = "mobile_data_setting_row") {
                    CompactMobileDataRow(
                        enabled = driveState.backupOverMobileData,
                        onToggle = { enabled -> viewModel.setBackupOverMobileData(enabled) }
                    )
                }

                // 5. Available Backups (Background Async Loading + Inline Expansion)
                if (isDriveConnected) {
                    item(key = "divider_before_available") {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                            modifier = Modifier.padding(horizontal = 16.dp)
                        )
                    }

                    item(key = "available_backups_header") {
                        AvailableBackupsSummaryRow(
                            backupCount = driveState.availableBackups.size,
                            loadState = state.availableBackupsLoadState,
                            expanded = availableBackupsExpanded,
                            onToggleExpand = {
                                val nextExpanded = !availableBackupsExpanded
                                availableBackupsExpanded = nextExpanded
                                if (nextExpanded) {
                                    viewModel.refreshDriveBackups()
                                }
                            },
                            onRefreshClick = {
                                availableBackupsExpanded = true
                                viewModel.refreshDriveBackups()
                            }
                        )
                    }

                    if (availableBackupsExpanded) {
                        if (!state.availableBackupsError.isNullOrBlank() &&
                            state.availableBackupsLoadState == DriveAvailableBackupsLoadState.FAILED
                        ) {
                            item(key = "available_backups_error") {
                                Surface(
                                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 4.dp)
                                        .testTag("available_backups_error_banner")
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = state.availableBackupsError.orEmpty(),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onErrorContainer,
                                            modifier = Modifier.weight(1f)
                                        )
                                        TextButton(
                                            onClick = { viewModel.refreshDriveBackups() },
                                            modifier = Modifier.testTag("available_backups_retry_button")
                                        ) {
                                            Text(stringResource(R.string.backup_retry_action))
                                        }
                                    }
                                }
                            }
                        }

                        item(key = "available_backups_note_item") {
                            Text(
                                text = stringResource(R.string.available_backups_drive_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 4.dp)
                                    .testTag("available_backups_note")
                            )
                        }

                        if (driveState.availableBackups.isEmpty()) {
                            item(key = "available_backups_empty") {
                                Text(
                                    text = stringResource(R.string.available_backups_empty),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 10.dp)
                                        .testTag("available_backups_empty_card")
                                )
                            }
                        } else {
                            items(driveState.availableBackups, key = { it.id }) { backupItem ->
                                CompactDriveBackupRow(
                                    item = backupItem,
                                    enabled = !state.isBusy,
                                    onRestoreClick = { viewModel.inspectDriveBackupForRestore(backupItem) }
                                )
                            }
                        }
                    }
                }

                item(key = "divider_before_local") {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                }

                // 6. Backup on This Device (Single Choose Backup File + Save Backup File)
                item(key = "local_backup_section") {
                    CompactLocalBackupSection(
                        isBusy = state.isBusy,
                        onSaveBackupFileClick = launchSaveLocalBackupFile,
                        onChooseBackupFileClick = { openBackupLauncher.launch(arrayOf("*/*")) }
                    )
                }
            }
        }
    }

    BackupRestoreDialogsHost(
        state = state,
        currentFrequency = driveState.autoBackupFrequency,
        activity = activity,
        viewModel = viewModel,
        showFrequencyDialog = showFrequencyDialog,
        onDismissFrequencyDialog = { showFrequencyDialog = false },
        showDisconnectConfirmDialog = showDisconnectConfirmDialog,
        onDismissDisconnectConfirmDialog = { showDisconnectConfirmDialog = false },
        onLaunchSaveLocalBackupFile = launchSaveLocalBackupFile
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WhatsAppStyleDriveSection(
    status: DriveConnectionStatus,
    connectedEmail: String?,
    lastBackupMillis: Long?,
    lastBackupSizeBytes: Long?,
    errorMessage: String?,
    completedMessage: String?,
    backupProgress: DriveBackupOperationProgress,
    needsReconnect: Boolean,
    isDriveConnected: Boolean,
    backupsPaused: Boolean,
    isActionBusy: Boolean,
    canLaunchActivity: Boolean,
    onConnectClick: () -> Unit,
    onDisconnectClick: () -> Unit,
    onBackUpNowClick: () -> Unit,
    onDismissCompletedOutcome: () -> Unit
) {
    val keepwiseColors = LocalKeepwiseColors.current
    val (statusLabelRes, badgeBg, badgeFg) = when (status) {
        DriveConnectionStatus.CONNECTED -> Triple(
            R.string.backup_status_connected,
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer
        )
        DriveConnectionStatus.BACKED_UP -> Triple(
            R.string.backup_status_backed_up,
            keepwiseColors.warrantyActiveContainer,
            keepwiseColors.warrantyActive
        )
        DriveConnectionStatus.IN_PROGRESS -> Triple(
            R.string.backup_status_in_progress,
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer
        )
        DriveConnectionStatus.NEEDS_ATTENTION -> Triple(
            R.string.backup_status_needs_attention,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer
        )
        DriveConnectionStatus.NOT_CONNECTED -> Triple(
            R.string.backup_status_not_connected,
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp)
            .testTag("backup_status_card"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Google Drive Account & Status Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = KeepwiseIcons.BackupRestore,
                contentDescription = null,
                tint = KeepwiseComponentStyles.accentColor,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(KeepwiseIconSizes.MoreRowLeading)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.drive_section_title),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = badgeBg
                    ) {
                        Text(
                            text = stringResource(statusLabelRes),
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = badgeFg,
                            modifier = Modifier
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                                .testTag("backup_status_badge")
                        )
                    }
                }

                if (!connectedEmail.isNullOrBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = connectedEmail,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = Int.MAX_VALUE,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("drive_connected_email")
                        )
                        if (needsReconnect) {
                            TextButton(
                                onClick = onConnectClick,
                                enabled = !isActionBusy,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.testTag("action_reconnect_google")
                            ) {
                                Text(stringResource(R.string.action_reconnect_google))
                            }
                        } else {
                            TextButton(
                                onClick = onDisconnectClick,
                                enabled = !isActionBusy,
                                shape = RoundedCornerShape(8.dp),
                                colors = ButtonDefaults.textButtonColors(
                                    containerColor = Color.Transparent,
                                    contentColor = keepwiseColors.destructive
                                ),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier
                                    .defaultMinSize(minWidth = 1.dp, minHeight = 32.dp)
                                    .testTag("action_disconnect_google")
                            ) {
                                Icon(
                                    imageVector = KeepwiseIcons.Disconnect,
                                    contentDescription = null,
                                    tint = keepwiseColors.destructive,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(modifier = Modifier.size(5.dp))
                                Text(
                                    text = stringResource(R.string.action_disconnect_google),
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = keepwiseColors.destructive,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                } else {
                    TextButton(
                        onClick = onConnectClick,
                        enabled = !isActionBusy,
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp),
                        modifier = Modifier.testTag("action_connect_google")
                    ) {
                        Text(stringResource(R.string.action_connect_google))
                    }
                }
            }
        }

        // 2. Last Backup Summary (concise WhatsApp-style block)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = KeepwiseIcons.HistoryLog,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(KeepwiseIconSizes.MoreRowLeading)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                val lastText = if (lastBackupMillis != null) {
                    val formattedDate = formatBackupDateTime(lastBackupMillis)
                    if (lastBackupSizeBytes != null && lastBackupSizeBytes > 0L) {
                        stringResource(
                            R.string.backup_last_backup_value,
                            formattedDate,
                            KeepwiseFormatters.formatFileSize(lastBackupSizeBytes)
                        )
                    } else {
                        formattedDate
                    }
                } else {
                    stringResource(R.string.backup_last_backup_never)
                }

                Text(
                    text = "${stringResource(R.string.backup_last_backup_label)}: $lastText",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("backup_last_timestamp")
                )
                Text(
                    text = stringResource(R.string.backup_includes_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 2b. Compact Non-Blocking Stage Progress or Error / Completion Banner
        AnimatedVisibility(visible = backupProgress.isRunning) {
            val stageText = when (backupProgress.stage) {
                DriveBackupStage.PREPARING -> stringResource(R.string.backup_stage_preparing)
                DriveBackupStage.CREATING_ARCHIVE -> stringResource(R.string.backup_stage_creating)
                DriveBackupStage.UPLOADING -> stringResource(R.string.backup_stage_uploading)
                DriveBackupStage.VERIFYING -> stringResource(R.string.backup_stage_verifying)
                else -> stringResource(R.string.progress_backing_up_drive)
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 36.dp)
                    .testTag("drive_backup_progress_container"),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("drive_backup_progress_bar")
                )
                Text(
                    text = stageText,
                    style = MaterialTheme.typography.bodySmall,
                    color = KeepwiseComponentStyles.accentColor,
                    modifier = Modifier.testTag("drive_backup_stage_label")
                )
            }
        }

        if (!errorMessage.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 36.dp)
                    .testTag("drive_backup_error_banner")
            ) {
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(10.dp)
                )
            }
        } else if (!completedMessage.isNullOrBlank() && backupProgress.stage == DriveBackupStage.COMPLETED) {
            LaunchedEffect(backupProgress.operationId) {
                onDismissCompletedOutcome()
            }
        }

        // 3. Compact Primary Back Up Now Action (non-blocking)
        Button(
            onClick = onBackUpNowClick,
            enabled = !backupProgress.isRunning && !isActionBusy && !backupsPaused && (isDriveConnected || canLaunchActivity),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary
            ),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            modifier = Modifier
                .padding(start = 36.dp)
                .defaultMinSize(minWidth = 1.dp, minHeight = 36.dp)
                .testTag("action_backup_now"),
            shape = RoundedCornerShape(18.dp)
        ) {
            if (backupProgress.isRunning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary
                )
            } else {
                Icon(
                    imageVector = KeepwiseIcons.BackupRestore,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
            }
            Spacer(modifier = Modifier.size(6.dp))
            Text(
                text = if (backupProgress.isRunning) {
                    stringResource(R.string.action_backing_up_short)
                } else {
                    stringResource(R.string.action_backup_now)
                },
                style = MaterialTheme.typography.labelLarge
            )
        }
        if (isDriveConnected && backupsPaused) {
            Text(
                text = stringResource(R.string.drive_error_backups_paused),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 36.dp)
            )
        }
    }
}

@Composable
private fun CompactBackupFrequencyRow(
    frequency: DriveAutoBackupFrequency,
    isDriveConnected: Boolean,
    nextScheduledBackupMillis: Long?,
    onClick: () -> Unit
) {
    val freqLabel = when (frequency) {
        DriveAutoBackupFrequency.DAILY -> stringResource(R.string.backup_freq_daily)
        DriveAutoBackupFrequency.WEEKLY -> stringResource(R.string.backup_freq_weekly)
        DriveAutoBackupFrequency.MONTHLY -> stringResource(R.string.backup_freq_monthly)
        DriveAutoBackupFrequency.MANUAL_ONLY -> stringResource(R.string.backup_freq_manual_only)
        DriveAutoBackupFrequency.OFF -> stringResource(R.string.backup_freq_off)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("auto_backup_card"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = KeepwiseIcons.RefreshSync,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(KeepwiseIconSizes.MoreRowLeading)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = stringResource(R.string.auto_backup_title),
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = if (isDriveConnected || frequency == DriveAutoBackupFrequency.OFF || frequency == DriveAutoBackupFrequency.MANUAL_ONLY) {
                    freqLabel
                } else {
                    "$freqLabel · ${stringResource(R.string.auto_backup_connect_first)}"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("backup_frequency_value")
            )
            val isScheduledFreq = frequency == DriveAutoBackupFrequency.DAILY ||
                frequency == DriveAutoBackupFrequency.WEEKLY ||
                frequency == DriveAutoBackupFrequency.MONTHLY
            if (isDriveConnected && isScheduledFreq && nextScheduledBackupMillis != null && nextScheduledBackupMillis > 0L) {
                Text(
                    text = stringResource(
                        R.string.backup_next_scheduled,
                        formatBackupDateTime(nextScheduledBackupMillis)
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = KeepwiseComponentStyles.accentColor,
                    modifier = Modifier.testTag("auto_backup_next_scheduled")
                )
            }
        }
    }
}

@Composable
private fun CompactMobileDataRow(
    enabled: Boolean,
    onToggle: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .testTag("mobile_data_row"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = KeepwiseIcons.NetworkSignal,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(KeepwiseIconSizes.MoreRowLeading)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = stringResource(R.string.backup_mobile_data_title),
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = stringResource(R.string.backup_mobile_data_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = enabled,
            onCheckedChange = onToggle,
            colors = KeepwiseComponentStyles.switchColors(),
            modifier = Modifier.testTag("switch_mobile_data")
        )
    }
}

@Composable
private fun AvailableBackupsSummaryRow(
    backupCount: Int,
    loadState: DriveAvailableBackupsLoadState,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onRefreshClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggleExpand)
            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp)
            .testTag("available_backups_header"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = KeepwiseIcons.CloudOutline,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(KeepwiseIconSizes.MoreRowLeading)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = stringResource(R.string.available_backups_title),
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface
            )
            val summaryText = when {
                loadState == DriveAvailableBackupsLoadState.LOADING ->
                    stringResource(R.string.available_backups_loading)
                backupCount > 0 ->
                    stringResource(R.string.available_backups_summary_count, backupCount)
                else ->
                    stringResource(R.string.available_backups_summary_none)
            }
            Text(
                text = summaryText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (loadState == DriveAvailableBackupsLoadState.LOADING) {
            CircularProgressIndicator(
                modifier = Modifier
                    .padding(horizontal = 8.dp)
                    .size(16.dp)
                    .testTag("available_backups_loading_indicator"),
                strokeWidth = 2.dp
            )
        } else {
            IconButton(
                onClick = onRefreshClick,
                modifier = Modifier.testTag("action_refresh_backups")
            ) {
                Icon(
                    imageVector = KeepwiseIcons.RefreshSync,
                    contentDescription = stringResource(R.string.action_refresh_backups),
                    modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                )
            }
        }
        Icon(
            imageVector = if (expanded) KeepwiseIcons.ChevronUp else KeepwiseIcons.ChevronDown,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
        )
    }
}

@Composable
private fun CompactDriveBackupRow(
    item: DriveRemoteBackupItem,
    enabled: Boolean,
    onRestoreClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 52.dp, end = 16.dp, top = 8.dp, bottom = 8.dp)
            .testTag("available_backup_row_${item.id}"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = formatBackupDateTime(item.createdAtMillis),
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val sizeLabel = if (item.sizeBytes > 0L) {
                KeepwiseFormatters.formatFileSize(item.sizeBytes)
            } else {
                item.fileName
            }
            val typeLabel = if (item.isFullBackup) stringResource(R.string.backup_badge_full) else ""
            Text(
                text = listOf(sizeLabel, typeLabel).filter { it.isNotBlank() }.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (item.isEncryptedLegacy) {
                Text(
                    text = stringResource(R.string.backup_badge_legacy_protected),
                    style = MaterialTheme.typography.labelSmall,
                    color = KeepwiseComponentStyles.accentColor
                )
            }
        }
        TextButton(
            onClick = onRestoreClick,
            enabled = enabled,
            colors = KeepwiseComponentStyles.textButtonColors(),
            modifier = Modifier.testTag("available_backup_restore_${item.id}")
        ) {
            Text(stringResource(R.string.action_restore_this_backup))
        }
    }
}

@Composable
private fun CompactLocalBackupSection(
    isBusy: Boolean,
    onSaveBackupFileClick: () -> Unit,
    onChooseBackupFileClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp)
            .testTag("local_backup_section_card"),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = KeepwiseIcons.StorageUsage,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(KeepwiseIconSizes.MoreRowLeading)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = stringResource(R.string.local_backup_section_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.local_backup_save_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                LocalBackupActionRow(
                    icon = KeepwiseIcons.BackupExport,
                    title = stringResource(R.string.action_save_backup_file),
                    subtitle = stringResource(R.string.local_backup_export_hint),
                    enabled = !isBusy,
                    testTag = "action_save_backup_file",
                    onClick = onSaveBackupFileClick
                )
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                    modifier = Modifier.padding(horizontal = 14.dp)
                )
                LocalBackupActionRow(
                    icon = KeepwiseIcons.RestoreImport,
                    title = stringResource(R.string.action_choose_backup_file),
                    subtitle = stringResource(R.string.local_backup_restore_hint),
                    enabled = !isBusy,
                    testTag = "action_choose_backup_file",
                    onClick = onChooseBackupFileClick
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = KeepwiseIcons.AlertWarning,
                contentDescription = null,
                tint = LocalKeepwiseColors.current.warrantyExpiring,
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(14.dp)
            )
            Text(
                text = stringResource(R.string.local_backup_unprotected_warning),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("local_backup_unprotected_warning")
            )
        }
    }
}

@Composable
private fun LocalBackupActionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    enabled: Boolean,
    testTag: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .testTag(testTag),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (enabled) KeepwiseComponentStyles.accentColor else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Icon(
            imageVector = KeepwiseIcons.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.size(KeepwiseIconSizes.SmallStatus)
        )
    }
}

internal fun formatBackupDateTime(millis: Long): String {
    if (millis <= 0L) return ""
    return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))
}

private fun maxOfNullable(a: Long?, b: Long?): Long? = when {
    a != null && b != null -> maxOf(a, b)
    a != null -> a
    else -> b
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
