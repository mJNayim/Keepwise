package com.example.ui.updates

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.update.DistributionChannel
import com.example.data.update.UpdateConstants
import com.example.data.update.UpdateFailureReason
import com.example.data.update.UpdateScreenState
import com.example.data.update.UpdateUiState
import com.example.data.update.VerifiedReleaseCandidate
import com.example.ui.components.KeepwiseTopBar
import com.example.ui.theme.KeepwiseComponentStyles
import com.example.ui.theme.KeepwiseIconSizes
import com.example.ui.theme.KeepwiseIcons
import com.example.ui.theme.LocalKeepwiseColors
import java.text.DateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale

@Composable
fun UpdateScreen(
    viewModel: UpdateViewModel,
    onNavigateBack: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = remember(context) { context.findUpdateActivity() }
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshInstallPermissionState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            KeepwiseTopBar(
                title = stringResource(R.string.updates_title),
                subtitle = channelSubtitle(state.channel),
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
                    .testTag("updates_screen_list"),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item(key = "version_summary") {
                    VersionSummaryCard(state = state)
                }

                item(key = "status_card") {
                    UpdateStatusCard(
                        state = state,
                        onCheckForUpdates = viewModel::checkForUpdates,
                        onDownloadUpdate = viewModel::downloadUpdate,
                        onCancelDownload = viewModel::cancelDownload,
                        onInstallUpdate = { viewModel.installVerifiedUpdate(activity) },
                        onOpenPermissionSettings = { viewModel.openInstallPermissionSettings(activity) },
                        onStartPlayUpdate = { candidate -> viewModel.startPlayUpdate(activity, candidate) },
                        onCompletePlayUpdate = viewModel::completePlayFlexibleUpdate,
                        onOpenGooglePlay = { viewModel.openGooglePlayListing(activity) },
                        onOpenReleases = { url -> viewModel.openReleasesPage(activity, url) }
                    )
                }

                item(key = "primary_check_action") {
                    val isBusy = state.status is UpdateUiState.Checking ||
                        state.status is UpdateUiState.Downloading ||
                        state.status is UpdateUiState.Verifying ||
                        state.status is UpdateUiState.PlayUpdateDownloading
                    if (!isBusy) {
                        val isSecondary = state.status is UpdateUiState.GitHubUpdateAvailable ||
                            state.status is UpdateUiState.PlayUpdateAvailable ||
                            state.status is UpdateUiState.PlayUpdateDownloaded ||
                            state.status is UpdateUiState.ReadyToInstall ||
                            state.status is UpdateUiState.PermissionRequired
                        if (isSecondary) {
                            OutlinedButton(
                                onClick = viewModel::checkForUpdates,
                                shape = KeepwiseComponentStyles.buttonShape(),
                                border = KeepwiseComponentStyles.outlinedButtonBorder(emphasized = false),
                                colors = KeepwiseComponentStyles.outlinedButtonColors(emphasized = false),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("check_for_updates_button")
                            ) {
                                Icon(
                                    imageVector = KeepwiseIcons.RefreshAction,
                                    contentDescription = null,
                                    modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.updates_check_button))
                            }
                        } else {
                            Button(
                                onClick = viewModel::checkForUpdates,
                                shape = KeepwiseComponentStyles.buttonShape(),
                                colors = KeepwiseComponentStyles.primaryButtonColors(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("check_for_updates_button")
                            ) {
                                Icon(
                                    imageVector = KeepwiseIcons.RefreshAction,
                                    contentDescription = null,
                                    modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.updates_check_button))
                            }
                        }
                    }
                }

                item(key = "channel_info_footer") {
                    val footerText = when (state.channel) {
                        DistributionChannel.GOOGLE_PLAY -> stringResource(R.string.updates_footer_play)
                        DistributionChannel.GITHUB_APK -> stringResource(R.string.updates_footer_github)
                    }
                    Text(
                        text = footerText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun VersionSummaryCard(state: UpdateScreenState) {
    val latestLabel = when (val status = state.status) {
        is UpdateUiState.GitHubUpdateAvailable -> status.candidate.version.toString()
        is UpdateUiState.Downloading -> status.candidate.version.toString()
        is UpdateUiState.Verifying -> status.candidate.version.toString()
        is UpdateUiState.ReadyToInstall -> status.candidate.version.toString()
        is UpdateUiState.PermissionRequired -> status.candidate.version.toString()
        is UpdateUiState.DownloadFailed -> status.candidate.version.toString()
        is UpdateUiState.VerificationFailed -> status.candidate.version.toString()
        is UpdateUiState.PlayUpdateAvailable -> stringResource(
            R.string.updates_build_code_format,
            status.candidate.availableVersionCode
        )
        is UpdateUiState.UpToDate -> status.latestVersionLabel ?: state.currentVersionName
        else -> stringResource(R.string.updates_not_checked_value)
    }

    val lastCheckedText = state.lastSuccessfulCheckMillis?.let { millis ->
        remember(millis, Locale.getDefault()) {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, Locale.getDefault())
                .format(Date(millis))
        }
    } ?: stringResource(R.string.updates_never_checked)

    Surface(
        shape = RoundedCornerShape(KeepwiseComponentStyles.DefaultCornerRadius),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SummaryRow(
                label = stringResource(R.string.updates_current_version_label),
                value = "${state.currentVersionName} (${state.currentVersionCode})"
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SummaryRow(
                label = stringResource(R.string.updates_latest_version_label),
                value = latestLabel
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SummaryRow(
                label = stringResource(R.string.updates_last_checked_label),
                value = lastCheckedText
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SummaryRow(
                label = stringResource(R.string.updates_channel_label),
                value = channelSubtitle(state.channel)
            )
        }
    }
}

@Composable
private fun SummaryRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun UpdateStatusCard(
    state: UpdateScreenState,
    onCheckForUpdates: () -> Unit,
    onDownloadUpdate: (VerifiedReleaseCandidate) -> Unit,
    onCancelDownload: () -> Unit,
    onInstallUpdate: () -> Unit,
    onOpenPermissionSettings: () -> Unit,
    onStartPlayUpdate: (com.example.data.update.PlayUpdateCandidate) -> Unit,
    onCompletePlayUpdate: () -> Unit,
    onOpenGooglePlay: () -> Unit,
    onOpenReleases: (String?) -> Unit
) {
    val semantic = LocalKeepwiseColors.current
    val accent = semantic.interactiveAccent

    when (val status = state.status) {
        UpdateUiState.Idle -> {
            StatusBannerSurface(
                icon = KeepwiseIcons.Updates,
                iconTint = accent,
                title = stringResource(R.string.updates_state_idle_title),
                message = stringResource(R.string.updates_state_idle_body),
                testTag = "updates_status_idle"
            )
        }

        UpdateUiState.Checking -> {
            StatusBannerSurface(
                icon = null,
                iconTint = accent,
                title = stringResource(R.string.updates_state_checking_title),
                message = stringResource(R.string.updates_state_checking_body),
                showSpinner = true,
                testTag = "updates_status_checking"
            )
        }

        is UpdateUiState.UpToDate -> {
            StatusBannerSurface(
                icon = KeepwiseIcons.SuccessCircle,
                iconTint = accent,
                title = stringResource(R.string.updates_state_uptodate_title),
                message = stringResource(R.string.updates_state_uptodate_body, state.currentVersionName),
                testTag = "updates_status_uptodate"
            )
        }

        is UpdateUiState.GitHubUpdateAvailable -> {
            val candidate = status.candidate
            Surface(
                shape = RoundedCornerShape(KeepwiseComponentStyles.DefaultCornerRadius),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.2.dp, accent.copy(alpha = 0.7f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("updates_status_available")
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    StatusHeaderRow(
                        icon = KeepwiseIcons.Updates,
                        iconTint = accent,
                        title = stringResource(R.string.updates_state_available_title, candidate.version.toString()),
                        subtitle = candidate.releaseName
                    )
                    val sizeText = candidate.apkAsset.sizeBytes.takeIf { it > 0L }?.let(::formatBytes)
                    val metaParts = buildList {
                        add(stringResource(R.string.updates_arch_format, candidate.selectedAbiLabel))
                        if (sizeText != null) add(sizeText)
                        candidate.publishedAt?.let(::formatIsoDate)?.let { add(it) }
                    }
                    Text(
                        text = metaParts.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (candidate.releaseNotes.isNotBlank()) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Text(
                            text = stringResource(R.string.updates_release_notes_label),
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = candidate.releaseNotes,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Button(
                        onClick = { onDownloadUpdate(candidate) },
                        shape = KeepwiseComponentStyles.buttonShape(),
                        colors = KeepwiseComponentStyles.primaryButtonColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("update_now_button")
                    ) {
                        Icon(
                            imageVector = KeepwiseIcons.Updates,
                            contentDescription = null,
                            modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.updates_update_now_button))
                    }
                }
            }
        }

        is UpdateUiState.PlayUpdateAvailable -> {
            Surface(
                shape = RoundedCornerShape(KeepwiseComponentStyles.DefaultCornerRadius),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.2.dp, accent.copy(alpha = 0.7f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("updates_status_play_available")
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    StatusHeaderRow(
                        icon = KeepwiseIcons.Updates,
                        iconTint = accent,
                        title = stringResource(R.string.updates_state_play_available_title),
                        subtitle = stringResource(
                            R.string.updates_state_play_available_body,
                            status.candidate.availableVersionCode
                        )
                    )
                    Button(
                        onClick = { onStartPlayUpdate(status.candidate) },
                        shape = KeepwiseComponentStyles.buttonShape(),
                        colors = KeepwiseComponentStyles.primaryButtonColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("update_now_button")
                    ) {
                        Text(stringResource(R.string.updates_update_now_button))
                    }
                    TextButton(
                        onClick = onOpenGooglePlay,
                        colors = KeepwiseComponentStyles.textButtonColors(),
                        modifier = Modifier.align(Alignment.End)
                    ) {
                        Text(stringResource(R.string.updates_open_play_store))
                    }
                }
            }
        }

        is UpdateUiState.PlayUpdateDownloading -> {
            DownloadProgressCard(
                title = stringResource(R.string.updates_state_downloading_title),
                bytesDownloaded = status.bytesDownloaded,
                totalBytes = status.totalBytes,
                onCancel = null,
                testTag = "updates_status_play_downloading"
            )
        }

        UpdateUiState.PlayUpdateDownloaded -> {
            Surface(
                shape = RoundedCornerShape(KeepwiseComponentStyles.DefaultCornerRadius),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.2.dp, accent.copy(alpha = 0.7f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("updates_status_play_downloaded")
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    StatusHeaderRow(
                        icon = KeepwiseIcons.SuccessCircle,
                        iconTint = accent,
                        title = stringResource(R.string.updates_state_ready_title),
                        subtitle = stringResource(R.string.updates_state_play_downloaded_body)
                    )
                    Button(
                        onClick = onCompletePlayUpdate,
                        shape = KeepwiseComponentStyles.buttonShape(),
                        colors = KeepwiseComponentStyles.primaryButtonColors(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.updates_restart_to_install_button))
                    }
                }
            }
        }

        is UpdateUiState.Downloading -> {
            DownloadProgressCard(
                title = stringResource(R.string.updates_state_downloading_title),
                bytesDownloaded = status.progress.bytesDownloaded,
                totalBytes = status.progress.totalBytes,
                onCancel = onCancelDownload,
                testTag = "updates_status_downloading"
            )
        }

        is UpdateUiState.Verifying -> {
            StatusBannerSurface(
                icon = null,
                iconTint = accent,
                title = stringResource(R.string.updates_state_verifying_title),
                message = stringResource(R.string.updates_state_verifying_body),
                showSpinner = true,
                testTag = "updates_status_verifying"
            )
        }

        is UpdateUiState.ReadyToInstall -> {
            Surface(
                shape = RoundedCornerShape(KeepwiseComponentStyles.DefaultCornerRadius),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.2.dp, accent.copy(alpha = 0.7f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("updates_status_ready")
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    StatusHeaderRow(
                        icon = KeepwiseIcons.WarrantyBadge,
                        iconTint = accent,
                        title = stringResource(R.string.updates_state_ready_title),
                        subtitle = stringResource(
                            R.string.updates_state_ready_instructions,
                            status.candidate.version.toString()
                        )
                    )
                    Text(
                        text = stringResource(
                            R.string.updates_verified_checksum_format,
                            status.verifiedSha256.take(16)
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = accent
                    )
                    Button(
                        onClick = onInstallUpdate,
                        shape = KeepwiseComponentStyles.buttonShape(),
                        colors = KeepwiseComponentStyles.primaryButtonColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("install_update_button")
                    ) {
                        Text(stringResource(R.string.updates_install_button))
                    }
                }
            }
        }

        is UpdateUiState.PermissionRequired -> {
            Surface(
                shape = RoundedCornerShape(KeepwiseComponentStyles.DefaultCornerRadius),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.2.dp, semantic.warrantyExpiring.copy(alpha = 0.75f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("updates_status_permission")
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    StatusHeaderRow(
                        icon = KeepwiseIcons.AlertWarning,
                        iconTint = semantic.warrantyExpiring,
                        title = stringResource(R.string.updates_state_permission_title),
                        subtitle = stringResource(R.string.updates_state_permission_body)
                    )
                    Button(
                        onClick = onOpenPermissionSettings,
                        shape = KeepwiseComponentStyles.buttonShape(),
                        colors = KeepwiseComponentStyles.primaryButtonColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("open_install_permission_button")
                    ) {
                        Text(stringResource(R.string.updates_open_settings_button))
                    }
                }
            }
        }

        is UpdateUiState.CheckFailed -> {
            ErrorStatusCard(
                title = stringResource(R.string.updates_state_check_failed_title),
                message = failureMessage(status.reason),
                primaryActionLabel = stringResource(R.string.updates_retry_button),
                onPrimaryAction = onCheckForUpdates,
                secondaryActionLabel = when (state.channel) {
                    DistributionChannel.GOOGLE_PLAY -> stringResource(R.string.updates_open_play_store)
                    DistributionChannel.GITHUB_APK -> if (status.fallbackUrl != null) {
                        stringResource(R.string.updates_open_releases)
                    } else {
                        null
                    }
                },
                onSecondaryAction = when (state.channel) {
                    DistributionChannel.GOOGLE_PLAY -> onOpenGooglePlay
                    DistributionChannel.GITHUB_APK -> { { onOpenReleases(status.fallbackUrl) } }
                },
                testTag = "updates_status_check_failed"
            )
        }

        is UpdateUiState.DownloadFailed -> {
            ErrorStatusCard(
                title = stringResource(R.string.updates_state_download_failed_title),
                message = failureMessage(status.reason),
                primaryActionLabel = stringResource(R.string.updates_retry_button),
                onPrimaryAction = { onDownloadUpdate(status.candidate) },
                secondaryActionLabel = stringResource(R.string.updates_open_releases),
                onSecondaryAction = { onOpenReleases(status.candidate.htmlUrl) },
                testTag = "updates_status_download_failed"
            )
        }

        is UpdateUiState.VerificationFailed -> {
            ErrorStatusCard(
                title = stringResource(R.string.updates_state_verification_failed_title),
                message = failureMessage(status.reason),
                primaryActionLabel = stringResource(R.string.updates_retry_button),
                onPrimaryAction = { onDownloadUpdate(status.candidate) },
                secondaryActionLabel = stringResource(R.string.updates_open_releases),
                onSecondaryAction = { onOpenReleases(status.candidate.htmlUrl) },
                testTag = "updates_status_verification_failed"
            )
        }
    }
}

@Composable
private fun DownloadProgressCard(
    title: String,
    bytesDownloaded: Long,
    totalBytes: Long?,
    onCancel: (() -> Unit)?,
    testTag: String
) {
    val accent = LocalKeepwiseColors.current.interactiveAccent
    val fraction = totalBytes?.takeIf { it > 0L }?.let { total ->
        (bytesDownloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    }
    Surface(
        shape = RoundedCornerShape(KeepwiseComponentStyles.DefaultCornerRadius),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StatusHeaderRow(
                icon = KeepwiseIcons.Updates,
                iconTint = accent,
                title = title,
                subtitle = if (totalBytes != null && totalBytes > 0L) {
                    "${formatBytes(bytesDownloaded)} / ${formatBytes(totalBytes)}"
                } else {
                    formatBytes(bytesDownloaded)
                }
            )
            if (fraction != null) {
                LinearProgressIndicator(
                    progress = { fraction },
                    color = accent,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                )
            } else {
                LinearProgressIndicator(
                    color = accent,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                )
            }
            if (onCancel != null) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(
                        onClick = onCancel,
                        colors = KeepwiseComponentStyles.textButtonColors(),
                        modifier = Modifier.testTag("cancel_update_download_button")
                    ) {
                        Text(stringResource(R.string.updates_cancel_button))
                    }
                }
            }
        }
    }
}

@Composable
private fun ErrorStatusCard(
    title: String,
    message: String,
    primaryActionLabel: String,
    onPrimaryAction: () -> Unit,
    secondaryActionLabel: String?,
    onSecondaryAction: (() -> Unit)?,
    testTag: String
) {
    val semantic = LocalKeepwiseColors.current
    Surface(
        shape = RoundedCornerShape(KeepwiseComponentStyles.DefaultCornerRadius),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, semantic.destructiveBorder),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StatusHeaderRow(
                icon = KeepwiseIcons.AlertError,
                iconTint = semantic.destructive,
                title = title,
                subtitle = message
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onPrimaryAction,
                    shape = KeepwiseComponentStyles.buttonShape(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(primaryActionLabel)
                }
                if (secondaryActionLabel != null && onSecondaryAction != null) {
                    OutlinedButton(
                        onClick = onSecondaryAction,
                        shape = KeepwiseComponentStyles.buttonShape(),
                        border = KeepwiseComponentStyles.outlinedButtonBorder(emphasized = false),
                        colors = KeepwiseComponentStyles.outlinedButtonColors(emphasized = false),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = secondaryActionLabel,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBannerSurface(
    icon: ImageVector?,
    iconTint: Color,
    title: String,
    message: String,
    showSpinner: Boolean = false,
    testTag: String
) {
    Surface(
        shape = RoundedCornerShape(KeepwiseComponentStyles.DefaultCornerRadius),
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
                when {
                    showSpinner -> CircularProgressIndicator(
                        color = iconTint,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(22.dp)
                    )
                    icon != null -> Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(KeepwiseIconSizes.MoreRowLeading)
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun StatusHeaderRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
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
    }
}

@Composable
private fun channelSubtitle(channel: DistributionChannel): String = when (channel) {
    DistributionChannel.GOOGLE_PLAY -> stringResource(R.string.updates_channel_play)
    DistributionChannel.GITHUB_APK -> stringResource(R.string.updates_channel_github)
}

@Composable
private fun failureMessage(reason: UpdateFailureReason): String = when (reason) {
    UpdateFailureReason.NETWORK_ERROR -> stringResource(R.string.updates_err_network)
    UpdateFailureReason.TIMEOUT -> stringResource(R.string.updates_err_timeout)
    UpdateFailureReason.RATE_LIMITED -> stringResource(R.string.updates_err_rate_limited)
    UpdateFailureReason.NO_PUBLISHED_RELEASE -> stringResource(R.string.updates_err_no_release)
    UpdateFailureReason.DRAFT_OR_PRERELEASE -> stringResource(R.string.updates_err_prerelease)
    UpdateFailureReason.MALFORMED_METADATA -> stringResource(R.string.updates_err_malformed_metadata)
    UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT -> stringResource(R.string.updates_err_untrusted_url)
    UpdateFailureReason.MISSING_APK_ASSET -> stringResource(R.string.updates_err_missing_apk)
    UpdateFailureReason.INCOMPATIBLE_ABI -> stringResource(R.string.updates_err_incompatible_abi)
    UpdateFailureReason.MISSING_CHECKSUM_FILE -> stringResource(R.string.updates_err_missing_checksum)
    UpdateFailureReason.MALFORMED_CHECKSUM_FILE -> stringResource(R.string.updates_err_malformed_checksum)
    UpdateFailureReason.DOWNLOAD_INTERRUPTED -> stringResource(R.string.updates_err_download_interrupted)
    UpdateFailureReason.DOWNLOAD_TOO_LARGE -> stringResource(R.string.updates_err_download_too_large)
    UpdateFailureReason.CHECKSUM_MISMATCH -> stringResource(R.string.updates_err_checksum_mismatch)
    UpdateFailureReason.PACKAGE_MISMATCH -> stringResource(R.string.updates_err_package_mismatch)
    UpdateFailureReason.VERSION_NOT_NEWER -> stringResource(R.string.updates_err_version_not_newer)
    UpdateFailureReason.INVALID_SIGNER -> stringResource(R.string.updates_err_invalid_signer)
    UpdateFailureReason.PLAY_UNAVAILABLE -> stringResource(R.string.updates_err_play_unavailable)
    UpdateFailureReason.INSTALLER_ERROR -> stringResource(R.string.updates_err_installer)
}

private fun formatBytes(bytes: Long): String {
    val mb = bytes.toDouble() / (1024.0 * 1024.0)
    return if (mb >= 1.0) {
        String.format(Locale.getDefault(), "%.1f MB", mb)
    } else {
        val kb = bytes.toDouble() / 1024.0
        String.format(Locale.getDefault(), "%.0f KB", kb.coerceAtLeast(1.0))
    }
}

private fun formatIsoDate(isoString: String): String? = runCatching {
    val instant = Instant.parse(isoString)
    DateFormat.getDateInstance(DateFormat.MEDIUM, Locale.getDefault()).format(Date.from(instant))
}.getOrNull()

private tailrec fun Context.findUpdateActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findUpdateActivity()
    else -> null
}
