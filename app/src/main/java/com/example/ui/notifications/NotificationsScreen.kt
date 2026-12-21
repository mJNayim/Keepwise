package com.example.ui.notifications

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import com.example.ui.theme.KeepwiseIconSizes
import com.example.ui.theme.KeepwiseIcons
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.ui.components.KeepwiseTopBar
import com.example.ui.theme.KeepwiseComponentStyles
import com.example.worker.expiry.ExpiryNotificationHelper
import com.example.worker.warranty.WarrantyNotificationHelper

@Composable
fun NotificationsScreen(
    viewModel: NotificationsViewModel,
    onNavigateBack: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val snackbarHostState = remember { SnackbarHostState() }

    var showPermissionExplanationDialog by remember { mutableStateOf(false) }
    var pendingEnableTarget by remember { mutableStateOf<String?>(null) } // "EXPIRY" or "WARRANTY"

    // Refresh OS status when entering or resuming screen
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshSystemStatus(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        viewModel.refreshSystemStatus(context)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.refreshSystemStatus(context)
        if (granted) {
            when (pendingEnableTarget) {
                "EXPIRY" -> viewModel.setExpiryAlertsEnabled(true)
                "WARRANTY" -> viewModel.setWarrantyAlertsEnabled(true)
                null -> {
                    val snap = state.settings
                    if (snap.expiryAlertsEnabled) {
                        viewModel.setExpiryAlertsEnabled(true)
                    }
                    if (snap.warrantyAlertsEnabled) {
                        viewModel.setWarrantyAlertsEnabled(true)
                    }
                }
            }
        }
        pendingEnableTarget = null
    }

    LaunchedEffect(state.feedbackMessage) {
        val msg = state.feedbackMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearFeedback()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            KeepwiseTopBar(
                title = stringResource(R.string.notifications_title),
                subtitle = stringResource(R.string.notifications_subtitle),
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
                    .widthIn(max = 720.dp)
                    .fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // OS Permission Status Banners
                if (!state.isAppNotificationPermissionGranted) {
                    item(key = "permission_denied_banner") {
                        SystemAlertBanner(
                            icon = KeepwiseIcons.NotificationsOff,
                            title = stringResource(R.string.notif_perm_needed_title),
                            description = stringResource(R.string.notif_perm_needed_desc),
                            actionLabel = stringResource(R.string.notif_allow_action),
                            testTag = "allow_notifications_permission_button",
                            onAction = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    pendingEnableTarget = null
                                    showPermissionExplanationDialog = true
                                } else {
                                    openAppNotificationSettings(context)
                                }
                            },
                            secondaryActionLabel = stringResource(R.string.notif_open_app_settings),
                            secondaryTestTag = "open_app_settings_button",
                            onSecondaryAction = {
                                openAppNotificationSettings(context)
                            }
                        )
                    }
                } else {
                    if (!state.isExpiryChannelEnabled) {
                        item(key = "expiry_channel_disabled_banner") {
                            SystemAlertBanner(
                                icon = KeepwiseIcons.Warning,
                                title = stringResource(R.string.notif_expiry_channel_disabled_title),
                                description = stringResource(R.string.notif_expiry_channel_disabled_desc),
                                actionLabel = stringResource(R.string.notif_channel_settings_action),
                                testTag = "open_expiry_channel_settings_button",
                                onAction = {
                                    openChannelNotificationSettings(context, ExpiryNotificationHelper.CHANNEL_ID)
                                }
                            )
                        }
                    }
                    if (!state.isWarrantyChannelEnabled) {
                        item(key = "warranty_channel_disabled_banner") {
                            SystemAlertBanner(
                                icon = KeepwiseIcons.Warning,
                                title = stringResource(R.string.notif_warranty_channel_disabled_title),
                                description = stringResource(R.string.notif_warranty_channel_disabled_desc),
                                actionLabel = stringResource(R.string.notif_channel_settings_action),
                                testTag = "open_warranty_channel_settings_button",
                                onAction = {
                                    openChannelNotificationSettings(context, WarrantyNotificationHelper.CHANNEL_ID)
                                }
                            )
                        }
                    }
                }

                // Subsystem A: Product Expiry Reminders
                item(key = "product_expiry_section") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("product_expiry_settings_card"),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            // Master Row
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        imageVector = KeepwiseIcons.Dates,
                                        contentDescription = null,
                                        tint = KeepwiseComponentStyles.accentColor,
                                        modifier = Modifier.size(KeepwiseIconSizes.Leading)
                                    )
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = stringResource(R.string.notif_expiry_section_title),
                                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = stringResource(R.string.notif_expiry_section_desc),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }

                                Switch(
                                    checked = state.settings.expiryAlertsEnabled,
                                    colors = KeepwiseComponentStyles.switchColors(),
                                    onCheckedChange = { targetChecked ->
                                        if (targetChecked &&
                                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                            !state.isAppNotificationPermissionGranted
                                        ) {
                                            pendingEnableTarget = "EXPIRY"
                                            showPermissionExplanationDialog = true
                                        } else {
                                            viewModel.setExpiryAlertsEnabled(targetChecked)
                                        }
                                    },
                                    modifier = Modifier.testTag("expiry_master_switch")
                                )
                            }

                            // Stage switches (visible when master is ON)
                            if (state.settings.expiryAlertsEnabled) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                                Text(
                                    text = stringResource(R.string.notif_reminder_schedule_header),
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = KeepwiseComponentStyles.accentColor
                                )

                                ReminderStageRow(
                                    label = stringResource(R.string.notif_stage_30d_title),
                                    description = stringResource(R.string.notif_expiry_30d_desc),
                                    checked = state.settings.expiryStage30Days,
                                    testTag = "expiry_stage_30d_switch",
                                    onCheckedChange = { viewModel.setExpiryStageEnabled(30L, it) }
                                )
                                ReminderStageRow(
                                    label = stringResource(R.string.notif_stage_14d_title),
                                    description = stringResource(R.string.notif_expiry_14d_desc),
                                    checked = state.settings.expiryStage14Days,
                                    testTag = "expiry_stage_14d_switch",
                                    onCheckedChange = { viewModel.setExpiryStageEnabled(14L, it) }
                                )
                                ReminderStageRow(
                                    label = stringResource(R.string.notif_stage_7d_title),
                                    description = stringResource(R.string.notif_expiry_7d_desc),
                                    checked = state.settings.expiryStage7Days,
                                    testTag = "expiry_stage_7d_switch",
                                    onCheckedChange = { viewModel.setExpiryStageEnabled(7L, it) }
                                )
                                ReminderStageRow(
                                    label = stringResource(R.string.notif_stage_3d_title),
                                    description = stringResource(R.string.notif_expiry_3d_desc),
                                    checked = state.settings.expiryStage3Days,
                                    testTag = "expiry_stage_3d_switch",
                                    onCheckedChange = { viewModel.setExpiryStageEnabled(3L, it) }
                                )
                                ReminderStageRow(
                                    label = stringResource(R.string.notif_expiry_0d_title),
                                    description = stringResource(R.string.notif_expiry_0d_desc),
                                    checked = state.settings.expiryStage0Day,
                                    testTag = "expiry_stage_0d_switch",
                                    onCheckedChange = { viewModel.setExpiryStageEnabled(0L, it) }
                                )
                            }
                        }
                    }
                }

                // Subsystem B: Warranty Reminders
                item(key = "warranty_reminders_section") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("warranty_settings_card"),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            // Master Row
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        imageVector = KeepwiseIcons.Warranty,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier.size(KeepwiseIconSizes.Leading)
                                    )
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = stringResource(R.string.notif_warranty_section_title),
                                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = stringResource(R.string.notif_warranty_section_desc),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }

                                Switch(
                                    checked = state.settings.warrantyAlertsEnabled,
                                    colors = KeepwiseComponentStyles.switchColors(),
                                    onCheckedChange = { targetChecked ->
                                        if (targetChecked &&
                                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                            !state.isAppNotificationPermissionGranted
                                        ) {
                                            pendingEnableTarget = "WARRANTY"
                                            showPermissionExplanationDialog = true
                                        } else {
                                            viewModel.setWarrantyAlertsEnabled(targetChecked)
                                        }
                                    },
                                    modifier = Modifier.testTag("warranty_master_switch")
                                )
                            }

                            // Stage switches (visible when master is ON)
                            if (state.settings.warrantyAlertsEnabled) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                                Text(
                                    text = stringResource(R.string.notif_reminder_schedule_header),
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.secondary
                                )

                                ReminderStageRow(
                                    label = stringResource(R.string.notif_stage_30d_title),
                                    description = stringResource(R.string.notif_warranty_30d_desc),
                                    checked = state.settings.warrantyStage30Days,
                                    testTag = "warranty_stage_30d_switch",
                                    onCheckedChange = { viewModel.setWarrantyStageEnabled(30L, it) }
                                )
                                ReminderStageRow(
                                    label = stringResource(R.string.notif_stage_14d_title),
                                    description = stringResource(R.string.notif_warranty_14d_desc),
                                    checked = state.settings.warrantyStage14Days,
                                    testTag = "warranty_stage_14d_switch",
                                    onCheckedChange = { viewModel.setWarrantyStageEnabled(14L, it) }
                                )
                                ReminderStageRow(
                                    label = stringResource(R.string.notif_stage_7d_title),
                                    description = stringResource(R.string.notif_warranty_7d_desc),
                                    checked = state.settings.warrantyStage7Days,
                                    testTag = "warranty_stage_7d_switch",
                                    onCheckedChange = { viewModel.setWarrantyStageEnabled(7L, it) }
                                )
                            }
                        }
                    }
                }

                // Info footer
                item(key = "notifications_info_footer") {
                    Text(
                        text = stringResource(R.string.notif_info_footer),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }
            }
        }
    }

    // Contextual Explanation Dialog
    if (showPermissionExplanationDialog) {
        AlertDialog(
            onDismissRequest = {
                showPermissionExplanationDialog = false
                pendingEnableTarget = null
            },
            icon = {
                Icon(
                    imageVector = KeepwiseIcons.Notifications,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(KeepwiseIconSizes.Leading)
                )
            },
            title = {
                Text(stringResource(R.string.notif_dialog_title))
            },
            text = {
                Text(stringResource(R.string.notif_dialog_body))
            },
            confirmButton = {
                Button(
                    onClick = {
                        showPermissionExplanationDialog = false
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            when (pendingEnableTarget) {
                                "EXPIRY" -> viewModel.setExpiryAlertsEnabled(true)
                                "WARRANTY" -> viewModel.setWarrantyAlertsEnabled(true)
                            }
                            pendingEnableTarget = null
                        }
                    },
                    modifier = Modifier.testTag("dialog_confirm_permission_button")
                ) {
                    Text(stringResource(R.string.notif_allow_action))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showPermissionExplanationDialog = false
                        pendingEnableTarget = null
                    }
                ) {
                    Text(stringResource(R.string.notif_dialog_not_now))
                }
            }
        )
    }
}

@Composable
private fun ReminderStageRow(
    label: String,
    description: String,
    checked: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = KeepwiseComponentStyles.switchColors(),
            modifier = Modifier.testTag(testTag)
        )
    }
}

@Composable
private fun SystemAlertBanner(
    icon: ImageVector,
    title: String,
    description: String,
    actionLabel: String,
    testTag: String,
    onAction: () -> Unit,
    secondaryActionLabel: String? = null,
    secondaryTestTag: String? = null,
    onSecondaryAction: (() -> Unit)? = null
) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (secondaryActionLabel != null && onSecondaryAction != null) {
                    TextButton(
                        onClick = onSecondaryAction,
                        modifier = Modifier.then(
                            if (secondaryTestTag != null) Modifier.testTag(secondaryTestTag) else Modifier
                        )
                    ) {
                        Text(
                            text = secondaryActionLabel,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
                OutlinedButton(
                    onClick = onAction,
                    modifier = Modifier.testTag(testTag),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = actionLabel,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }
        }
    }
}

fun openAppNotificationSettings(context: Context) {
    try {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    } catch (_: Exception) {
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(fallback)
    }
}

fun openChannelNotificationSettings(context: Context, channelId: String) {
    try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                putExtra(Settings.EXTRA_CHANNEL_ID, channelId)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } else {
            openAppNotificationSettings(context)
        }
    } catch (_: Exception) {
        openAppNotificationSettings(context)
    }
}
