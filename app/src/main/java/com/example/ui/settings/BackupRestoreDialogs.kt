package com.example.ui.settings

import android.app.Activity
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.data.backup.drive.DriveAutoBackupFrequency
import com.example.ui.theme.KeepwiseComponentStyles
import com.example.ui.theme.KeepwiseIconSizes
import com.example.ui.theme.KeepwiseIcons
import com.example.ui.theme.LocalKeepwiseColors

@Composable
internal fun BackupRestoreDialogsHost(
    state: SettingsUiState,
    currentFrequency: DriveAutoBackupFrequency,
    activity: Activity?,
    viewModel: SettingsViewModel,
    showFrequencyDialog: Boolean,
    onDismissFrequencyDialog: () -> Unit,
    showDisconnectConfirmDialog: Boolean,
    onDismissDisconnectConfirmDialog: () -> Unit,
    onLaunchSaveLocalBackupFile: () -> Unit
) {
    var showPortableReplaceConfirmDialog by rememberSaveable { mutableStateOf(false) }
    var showLegacyReplaceConfirmDialog by rememberSaveable { mutableStateOf(false) }
    var pendingLegacyReplaceUri by remember { mutableStateOf<Uri?>(null) }
    var pendingLegacyReplacePassphrase by remember { mutableStateOf<CharArray?>(null) }
    var showInventoryReplaceConfirmDialog by rememberSaveable { mutableStateOf(false) }

    if (showFrequencyDialog) {
        val options = listOf(
            DriveAutoBackupFrequency.DAILY to stringResource(R.string.backup_freq_daily),
            DriveAutoBackupFrequency.WEEKLY to stringResource(R.string.backup_freq_weekly),
            DriveAutoBackupFrequency.MONTHLY to stringResource(R.string.backup_freq_monthly),
            DriveAutoBackupFrequency.MANUAL_ONLY to stringResource(R.string.backup_freq_manual_only),
            DriveAutoBackupFrequency.OFF to stringResource(R.string.backup_freq_off)
        )
        AlertDialog(
            onDismissRequest = onDismissFrequencyDialog,
            properties = DialogProperties(usePlatformDefaultWidth = false),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .widthIn(max = 400.dp)
                .testTag("frequency_selector_dialog"),
            title = { Text(stringResource(R.string.backup_freq_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    options.forEach { (freq, label) ->
                        val isOptionSelected = currentFrequency == freq
                        Surface(
                            onClick = {
                                viewModel.setAutoBackupFrequency(freq)
                                onDismissFrequencyDialog()
                            },
                            color = Color.Transparent,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("freq_option_${freq.name.lowercase()}")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = isOptionSelected,
                                    onClick = {
                                        viewModel.setAutoBackupFrequency(freq)
                                        onDismissFrequencyDialog()
                                    }
                                )
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = onDismissFrequencyDialog) {
                    Text(stringResource(R.string.dialog_cancel))
                }
            }
        )
    }

    if (showDisconnectConfirmDialog) {
        AlertDialog(
            onDismissRequest = onDismissDisconnectConfirmDialog,
            properties = DialogProperties(usePlatformDefaultWidth = false),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .widthIn(max = 400.dp)
                .testTag("disconnect_confirm_dialog"),
            title = { Text(stringResource(R.string.dialog_disconnect_title)) },
            text = {
                Text(
                    text = stringResource(R.string.dialog_disconnect_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDismissDisconnectConfirmDialog()
                        activity?.let { viewModel.disconnectGoogleDrive(it) }
                    },
                    shape = KeepwiseComponentStyles.buttonShape(),
                    colors = KeepwiseComponentStyles.destructiveButtonColors(),
                    modifier = Modifier.testTag("dialog_confirm_disconnect_button")
                ) {
                    Text(stringResource(R.string.action_disconnect_google))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onDismissDisconnectConfirmDialog,
                    colors = KeepwiseComponentStyles.neutralTextButtonColors(),
                    modifier = Modifier.testTag("dialog_cancel_disconnect_button")
                ) {
                    Text(stringResource(R.string.dialog_cancel))
                }
            }
        )
    }

    state.pendingDrivePassphrasePrompt?.let { prompt ->
        var passphrase by remember(prompt.backupItem.id) { mutableStateOf("") }
        var passwordVisible by remember(prompt.backupItem.id) { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { viewModel.clearPendingDrivePassphrasePrompt() },
            properties = DialogProperties(usePlatformDefaultWidth = false),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .widthIn(max = 400.dp)
                .testTag("drive_restore_passphrase_dialog"),
            title = { Text(stringResource(R.string.dialog_legacy_passphrase_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = stringResource(
                            R.string.dialog_legacy_passphrase_body,
                            formatBackupDateTime(prompt.backupItem.createdAtMillis)
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = { passphrase = it },
                        label = { Text(stringResource(R.string.dialog_passphrase_label)) },
                        placeholder = { Text(stringResource(R.string.dialog_passphrase_hint)) },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(
                                onClick = { passwordVisible = !passwordVisible },
                                modifier = Modifier.testTag("drive_restore_passphrase_toggle")
                            ) {
                                Icon(
                                    imageVector = if (passwordVisible) KeepwiseIcons.VisibilityOff else KeepwiseIcons.VisibilityOn,
                                    contentDescription = if (passwordVisible) {
                                        stringResource(R.string.dialog_hide_password)
                                    } else {
                                        stringResource(R.string.dialog_show_password)
                                    }
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("drive_restore_passphrase_input")
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val chars = passphrase.toCharArray()
                        viewModel.inspectDriveBackupForRestore(prompt.backupItem, chars)
                    },
                    enabled = passphrase.isNotEmpty(),
                    modifier = Modifier.testTag("drive_restore_verify_button")
                ) {
                    Text(stringResource(R.string.dialog_continue))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.clearPendingDrivePassphrasePrompt() }) {
                    Text(stringResource(R.string.dialog_cancel))
                }
            }
        )
    }

    state.pendingDriveRestore?.let { pending ->
        AlertDialog(
            onDismissRequest = { viewModel.clearPendingDriveRestore() },
            properties = DialogProperties(usePlatformDefaultWidth = false),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .widthIn(max = 400.dp)
                .testTag("drive_restore_confirm_dialog"),
            icon = {
                Icon(
                    imageVector = KeepwiseIcons.AlertWarning,
                    contentDescription = null,
                    tint = LocalKeepwiseColors.current.warrantyExpiring,
                    modifier = Modifier.size(KeepwiseIconSizes.Leading)
                )
            },
            title = {
                Text(
                    text = stringResource(R.string.dialog_replace_confirm_title),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                )
            },
            text = {
                Text(
                    text = stringResource(
                        R.string.dialog_replace_confirm_body,
                        state.assetCount,
                        state.documentCount,
                        pending.inspection.manifest.assets.size,
                        pending.inspection.manifest.documents.size
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.confirmDriveRestore(replaceExisting = true) },
                    shape = KeepwiseComponentStyles.buttonShape(),
                    colors = KeepwiseComponentStyles.primaryButtonColors(),
                    modifier = Modifier.testTag("drive_restore_confirm_replace_button")
                ) {
                    Text(stringResource(R.string.dialog_replace_confirm_button))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { viewModel.clearPendingDriveRestore() },
                    colors = KeepwiseComponentStyles.neutralTextButtonColors(),
                    modifier = Modifier.testTag("drive_restore_cancel_button")
                ) {
                    Text(stringResource(R.string.dialog_cancel))
                }
            }
        )
    }

    state.pendingFullRestore?.let { pending ->
        var replaceExisting by remember(pending.uri) { mutableStateOf(false) }

        if (!showPortableReplaceConfirmDialog) {
            AlertDialog(
                onDismissRequest = { viewModel.clearPendingFullRestore() },
                properties = DialogProperties(usePlatformDefaultWidth = false),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .widthIn(max = 400.dp)
                    .testTag("portable_restore_dialog"),
                title = { Text(stringResource(R.string.dialog_restore_title)) },
                text = {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = stringResource(
                                R.string.dialog_backup_summary_with_docs,
                                pending.displayName,
                                pending.inspection.manifest.assets.size,
                                pending.inspection.manifest.documents.size
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Text(
                            text = stringResource(R.string.dialog_restore_mode_label),
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface
                        )

                        RestoreModeOptionCard(
                            title = stringResource(R.string.restore_mode_merge_title),
                            description = stringResource(R.string.restore_mode_merge_desc),
                            selected = !replaceExisting,
                            isDestructive = false,
                            testTag = "restore_option_merge",
                            onClick = { replaceExisting = false }
                        )

                        RestoreModeOptionCard(
                            title = stringResource(R.string.restore_mode_replace_title),
                            description = stringResource(R.string.restore_mode_replace_desc),
                            selected = replaceExisting,
                            isDestructive = true,
                            testTag = "restore_option_replace",
                            onClick = { replaceExisting = true }
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            if (replaceExisting) {
                                showPortableReplaceConfirmDialog = true
                            } else {
                                viewModel.confirmPortableFileRestore(replaceExisting = false)
                            }
                        },
                        modifier = Modifier.testTag("portable_restore_confirm_button")
                    ) {
                        Text(stringResource(R.string.dialog_restore_button))
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { viewModel.clearPendingFullRestore() },
                        modifier = Modifier.testTag("dialog_cancel_import_button")
                    ) {
                        Text(stringResource(R.string.dialog_cancel))
                    }
                }
            )
        } else {
            ReplaceConfirmationDialog(
                currentAssets = state.assetCount,
                currentDocuments = state.documentCount,
                backupAssets = pending.inspection.manifest.assets.size,
                backupDocuments = pending.inspection.manifest.documents.size,
                onDismiss = { showPortableReplaceConfirmDialog = false },
                onConfirmReplace = {
                    showPortableReplaceConfirmDialog = false
                    viewModel.confirmPortableFileRestore(replaceExisting = true)
                },
                onSaveBackupFirst = {
                    showPortableReplaceConfirmDialog = false
                    viewModel.clearPendingFullRestore()
                    onLaunchSaveLocalBackupFile()
                }
            )
        }
    }

    state.pendingFullImportUri?.let { uri ->
        var passphrase by remember(uri) { mutableStateOf("") }
        var passwordVisible by remember(uri) { mutableStateOf(false) }
        var replaceExisting by remember(uri) { mutableStateOf(false) }

        val dismissFullImport: () -> Unit = {
            viewModel.clearPendingFullImport()
        }

        AlertDialog(
            onDismissRequest = dismissFullImport,
            properties = DialogProperties(usePlatformDefaultWidth = false),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .widthIn(max = 400.dp),
            title = { Text(stringResource(R.string.dialog_restore_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = { passphrase = it },
                        label = { Text(stringResource(R.string.dialog_passphrase_label)) },
                        placeholder = { Text(stringResource(R.string.dialog_passphrase_hint)) },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(
                                onClick = { passwordVisible = !passwordVisible },
                                modifier = Modifier.testTag("import_passphrase_visibility_toggle")
                            ) {
                                Icon(
                                    imageVector = if (passwordVisible) KeepwiseIcons.VisibilityOff else KeepwiseIcons.VisibilityOn,
                                    contentDescription = if (passwordVisible) {
                                        stringResource(R.string.dialog_hide_password)
                                    } else {
                                        stringResource(R.string.dialog_show_password)
                                    }
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("import_passphrase_input")
                    )

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.dialog_restore_mode_label),
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface
                        )

                        RestoreModeOptionCard(
                            title = stringResource(R.string.restore_mode_merge_title),
                            description = stringResource(R.string.restore_mode_merge_desc),
                            selected = !replaceExisting,
                            isDestructive = false,
                            testTag = "restore_option_merge",
                            onClick = { replaceExisting = false }
                        )

                        RestoreModeOptionCard(
                            title = stringResource(R.string.restore_mode_replace_title),
                            description = stringResource(R.string.restore_mode_replace_desc),
                            selected = replaceExisting,
                            isDestructive = true,
                            testTag = "restore_option_replace",
                            onClick = { replaceExisting = true }
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val chars = passphrase.toCharArray()
                        if (replaceExisting) {
                            pendingLegacyReplaceUri = uri
                            pendingLegacyReplacePassphrase = chars
                            dismissFullImport()
                            showLegacyReplaceConfirmDialog = true
                        } else {
                            viewModel.importEncryptedBackup(uri, chars, replaceExisting = false)
                            dismissFullImport()
                        }
                    },
                    enabled = passphrase.isNotEmpty(),
                    modifier = Modifier.testTag("dialog_confirm_import_button")
                ) {
                    Text(stringResource(R.string.dialog_restore_button))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = dismissFullImport,
                    modifier = Modifier.testTag("dialog_cancel_import_button")
                ) {
                    Text(stringResource(R.string.dialog_cancel))
                }
            }
        )
    }

    if (showLegacyReplaceConfirmDialog) {
        ReplaceConfirmationDialog(
            currentAssets = state.assetCount,
            currentDocuments = state.documentCount,
            backupAssets = null,
            backupDocuments = null,
            onDismiss = {
                showLegacyReplaceConfirmDialog = false
                pendingLegacyReplacePassphrase?.fill('\u0000')
                pendingLegacyReplacePassphrase = null
                pendingLegacyReplaceUri = null
            },
            onConfirmReplace = {
                val targetUri = pendingLegacyReplaceUri
                val chars = pendingLegacyReplacePassphrase
                if (targetUri != null && chars != null) {
                    viewModel.importEncryptedBackup(targetUri, chars, replaceExisting = true)
                }
                showLegacyReplaceConfirmDialog = false
                pendingLegacyReplaceUri = null
                pendingLegacyReplacePassphrase = null
            },
            onSaveBackupFirst = {
                showLegacyReplaceConfirmDialog = false
                pendingLegacyReplaceUri = null
                pendingLegacyReplacePassphrase?.fill('\u0000')
                pendingLegacyReplacePassphrase = null
                onLaunchSaveLocalBackupFile()
            }
        )
    }

    state.pendingInventoryRestore?.let { pending ->
        if (!showInventoryReplaceConfirmDialog) {
            AlertDialog(
                onDismissRequest = {
                    showInventoryReplaceConfirmDialog = false
                    viewModel.clearPendingInventoryRestore()
                },
                title = { Text(stringResource(R.string.dialog_restore_title)) },
                text = {
                    Text(
                        text = stringResource(
                            R.string.dialog_backup_summary_inventory,
                            pending.displayName,
                            pending.inspection.manifest.assets.size
                        ),
                        style = MaterialTheme.typography.bodyMedium
                    )
                },
                confirmButton = {
                    Button(onClick = { showInventoryReplaceConfirmDialog = true }) {
                        Text(stringResource(R.string.restore_mode_replace_title))
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { viewModel.clearPendingInventoryRestore() }) {
                            Text(stringResource(R.string.dialog_cancel))
                        }
                        TextButton(onClick = { viewModel.applyInventoryRestore(replaceExisting = false) }) {
                            Text(stringResource(R.string.restore_mode_merge_title))
                        }
                    }
                }
            )
        } else {
            ReplaceConfirmationDialog(
                currentAssets = state.assetCount,
                currentDocuments = state.documentCount,
                backupAssets = pending.inspection.manifest.assets.size,
                backupDocuments = 0,
                onDismiss = {
                    showInventoryReplaceConfirmDialog = false
                    viewModel.clearPendingInventoryRestore()
                },
                onConfirmReplace = {
                    showInventoryReplaceConfirmDialog = false
                    viewModel.applyInventoryRestore(replaceExisting = true)
                },
                onSaveBackupFirst = {
                    showInventoryReplaceConfirmDialog = false
                    viewModel.clearPendingInventoryRestore()
                    onLaunchSaveLocalBackupFile()
                }
            )
        }
    }

    if (state.isBusy) {
        AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            text = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier.padding(vertical = 8.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
                    Text(
                        text = state.busyLabel.ifBlank { stringResource(R.string.progress_checking_backup) },
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            },
            confirmButton = {}
        )
    }
}

@Composable
private fun ReplaceConfirmationDialog(
    currentAssets: Int,
    currentDocuments: Int,
    backupAssets: Int?,
    backupDocuments: Int?,
    onDismiss: () -> Unit,
    onConfirmReplace: () -> Unit,
    onSaveBackupFirst: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .widthIn(max = 400.dp),
        icon = {
            Icon(
                imageVector = KeepwiseIcons.AlertWarning,
                contentDescription = null,
                tint = LocalKeepwiseColors.current.warrantyExpiring,
                modifier = Modifier.size(KeepwiseIconSizes.Leading)
            )
        },
        title = {
            Text(
                text = stringResource(R.string.dialog_replace_confirm_title),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
            )
        },
        text = {
            Text(
                text = stringResource(
                    R.string.dialog_replace_confirm_body,
                    currentAssets,
                    currentDocuments,
                    backupAssets ?: 0,
                    backupDocuments ?: 0
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        confirmButton = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onConfirmReplace,
                    shape = KeepwiseComponentStyles.buttonShape(),
                    colors = KeepwiseComponentStyles.primaryButtonColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("dialog_confirm_replace_button")
                ) {
                    Text(stringResource(R.string.dialog_replace_confirm_button))
                }

                OutlinedButton(
                    onClick = onSaveBackupFirst,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("dialog_safety_backup_button")
                ) {
                    Text(stringResource(R.string.dialog_create_backup_first))
                }

                TextButton(
                    onClick = onDismiss,
                    colors = KeepwiseComponentStyles.neutralTextButtonColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("dialog_cancel_replace_button")
                ) {
                    Text(stringResource(R.string.dialog_cancel))
                }
            }
        }
    )
}

@Composable
private fun RestoreModeOptionCard(
    title: String,
    description: String,
    selected: Boolean,
    isDestructive: Boolean,
    testTag: String,
    onClick: () -> Unit
) {
    val borderColor = when {
        selected && isDestructive -> MaterialTheme.colorScheme.error
        selected -> KeepwiseComponentStyles.accentColor
        else -> MaterialTheme.colorScheme.outlineVariant
    }
    val containerColor: Color = when {
        selected && isDestructive -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
        selected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        else -> MaterialTheme.colorScheme.surface
    }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = containerColor,
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
            .semantics { this.selected = selected }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                colors = RadioButtonDefaults.colors(
                    selectedColor = if (isDestructive) MaterialTheme.colorScheme.error else KeepwiseComponentStyles.accentColor
                ),
                modifier = Modifier.padding(top = 2.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
