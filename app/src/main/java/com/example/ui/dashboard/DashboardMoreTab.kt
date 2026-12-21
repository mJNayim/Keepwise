package com.example.ui.dashboard

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.R
import com.example.data.backup.drive.DriveBackupOperationProgress
import com.example.data.backup.drive.DriveBackupStage
import com.example.ui.theme.KeepwiseIconSizes
import com.example.ui.theme.KeepwiseIcons
import com.example.ui.theme.LocalKeepwiseColors

@Composable
internal fun MoreTabContent(
    state: DashboardUiState.Ready,
    backupProgress: DriveBackupOperationProgress,
    onNotificationsClick: () -> Unit,
    onSettingsClick: () -> Unit,
    onDocumentsClick: () -> Unit,
    onBackupRestoreClick: () -> Unit,
    onUpdatesClick: () -> Unit = {},
    onAboutClick: () -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .widthIn(max = 720.dp),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "header_preferences") {
            Text(
                text = stringResource(R.string.more_header_preferences),
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = LocalKeepwiseColors.current.interactiveAccent,
                modifier = Modifier.padding(start = 4.dp, top = 4.dp)
            )
        }

        item(key = "more_menu_notifications") {
            MoreMenuCard(
                icon = KeepwiseIcons.Notifications,
                title = stringResource(R.string.notifications_title),
                subtitle = stringResource(R.string.more_notifications_subtitle),
                testTag = "more_menu_notifications",
                onClick = onNotificationsClick
            )
        }

        item(key = "more_menu_settings") {
            MoreMenuCard(
                icon = KeepwiseIcons.Settings,
                title = stringResource(R.string.more_settings_title),
                subtitle = stringResource(R.string.more_settings_subtitle),
                testTag = "more_menu_settings",
                onClick = onSettingsClick
            )
        }

        item(key = "header_documents") {
            Text(
                text = stringResource(R.string.more_header_documents),
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = LocalKeepwiseColors.current.interactiveAccent,
                modifier = Modifier.padding(start = 4.dp, top = 8.dp)
            )
        }

        item(key = "more_menu_documents") {
            MoreMenuCard(
                icon = KeepwiseIcons.Documents,
                title = stringResource(R.string.documents_title),
                subtitle = stringResource(R.string.more_documents_subtitle, state.metrics.totalDocuments),
                testTag = "more_menu_documents",
                onClick = onDocumentsClick
            )
        }

        item(key = "header_data_management") {
            Text(
                text = stringResource(R.string.more_header_data),
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = LocalKeepwiseColors.current.interactiveAccent,
                modifier = Modifier.padding(start = 4.dp, top = 8.dp)
            )
        }

        item(key = "more_menu_backup_restore") {
            val backupSubtitle = if (backupProgress.isRunning) {
                when (backupProgress.stage) {
                    DriveBackupStage.PREPARING -> stringResource(R.string.backup_stage_preparing)
                    DriveBackupStage.CREATING_ARCHIVE -> stringResource(R.string.backup_stage_creating)
                    DriveBackupStage.UPLOADING -> stringResource(R.string.backup_stage_uploading)
                    DriveBackupStage.VERIFYING -> stringResource(R.string.backup_stage_verifying)
                    else -> stringResource(R.string.progress_backing_up_drive)
                }
            } else {
                stringResource(R.string.more_backup_restore_subtitle)
            }
            MoreMenuCard(
                icon = KeepwiseIcons.BackupRestore,
                title = stringResource(R.string.more_backup_restore_title),
                subtitle = backupSubtitle,
                testTag = "more_menu_backup_restore",
                onClick = onBackupRestoreClick
            )
        }

        item(key = "header_about") {
            Text(
                text = stringResource(R.string.more_header_about),
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = LocalKeepwiseColors.current.interactiveAccent,
                modifier = Modifier.padding(start = 4.dp, top = 8.dp)
            )
        }

        item(key = "more_menu_updates") {
            MoreMenuCard(
                icon = KeepwiseIcons.Updates,
                title = stringResource(R.string.updates_title),
                subtitle = stringResource(R.string.more_updates_subtitle),
                testTag = "more_menu_updates",
                onClick = onUpdatesClick
            )
        }

        item(key = "more_menu_about") {
            MoreMenuCard(
                icon = KeepwiseIcons.About,
                title = stringResource(R.string.about_title),
                subtitle = stringResource(R.string.about_more_row_subtitle, BuildConfig.VERSION_NAME),
                testTag = "more_menu_about",
                onClick = onAboutClick
            )
        }
    }
}

@Composable
private fun MoreMenuCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    testTag: String,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(10.dp)
    Surface(
        onClick = onClick,
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = LocalKeepwiseColors.current.interactiveAccent,
                    modifier = Modifier.size(KeepwiseIconSizes.MoreRowLeading)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface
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
}

@Composable
internal fun AboutKeepwiseDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = KeepwiseIcons.About,
                contentDescription = null,
                tint = LocalKeepwiseColors.current.interactiveAccent,
                modifier = Modifier.size(KeepwiseIconSizes.Leading)
            )
        },
        title = { Text(stringResource(R.string.about_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.about_subtitle),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.about_description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = stringResource(R.string.about_privacy_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = stringResource(R.string.about_version_format, BuildConfig.VERSION_NAME),
                    style = MaterialTheme.typography.labelSmall,
                    color = LocalKeepwiseColors.current.interactiveAccent
                )
                Text(
                    text = stringResource(R.string.about_creator_credit),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.about_close))
            }
        }
    )
}

fun documentIconFor(docType: String): ImageVector {
    val lower = docType.lowercase()
    return when {
        "receipt" in lower -> KeepwiseIcons.ReceiptDocument
        "warranty" in lower -> KeepwiseIcons.WarrantyBadge
        "invoice" in lower -> KeepwiseIcons.ReceiptDocument
        "manual" in lower -> KeepwiseIcons.ManualBook
        "photo" in lower -> KeepwiseIcons.PhotoLibrary
        else -> KeepwiseIcons.Document
    }
}
