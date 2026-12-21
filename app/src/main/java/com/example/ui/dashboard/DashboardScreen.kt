package com.example.ui.dashboard

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FabPosition
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import com.example.BuildConfig
import com.example.R
import com.example.data.backup.drive.DriveBackupOperationProgress
import com.example.data.backup.drive.DriveBackupStage
import com.example.data.db.AssetWithDocuments
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.delay
import com.example.domain.model.AssetCategories
import com.example.domain.model.AssetStatusProjection
import com.example.domain.model.KeepwiseFormatters
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.WeekFields
import java.util.Locale
import com.example.ui.components.DeleteItemConfirmationDialog
import com.example.ui.components.EmptyStateView
import com.example.ui.components.ErrorStateView
import com.example.ui.components.ExpiryStatusBadge
import com.example.ui.components.ItemCard
import com.example.ui.components.KeepwiseTopBar
import com.example.ui.components.LoadingStateView
import com.example.ui.components.SwipeToRevealDeleteContainer
import com.example.ui.components.WarrantyStatusBadge
import com.example.ui.components.localizedAgendaBucketLabel
import com.example.ui.components.localizedCategoryLabel
import com.example.ui.components.localizedDatesFilterLabel
import com.example.ui.components.localizedTabLabel
import com.example.ui.components.localizedStatusMessage
import com.example.ui.components.localizedWarrantyFilterLabel
import com.example.ui.theme.KeepwiseComponentStyles
import com.example.ui.theme.KeepwiseIconSizes
import com.example.ui.theme.KeepwiseIcons
import com.example.ui.theme.LocalKeepwiseColors
import com.example.worker.expiry.ExpiryNotificationHelper

enum class DashboardTab(
    val label: String,
    val icon: ImageVector,
    val selectedIcon: ImageVector
) {
    OVERVIEW("Overview", KeepwiseIcons.Overview, KeepwiseIcons.Overview),
    ITEMS("Items", KeepwiseIcons.Items, KeepwiseIcons.Items),
    DATES("Dates", KeepwiseIcons.Dates, KeepwiseIcons.Dates),
    MORE("More", KeepwiseIcons.More, KeepwiseIcons.More);

    companion object {
        val ASSETS get() = ITEMS
        val DOCUMENTS get() = MORE
        val SETTINGS get() = MORE
    }
}

@Composable
fun DashboardScreen(
    viewModel: DashboardViewModel,
    onAddAssetClick: () -> Unit,
    onAssetClick: (String) -> Unit,
    onSettingsClick: () -> Unit = {},
    onNotificationsClick: () -> Unit = {},
    onDocumentsClick: () -> Unit = {},
    onBackupClick: () -> Unit = {},
    onImportClick: () -> Unit = {},
    onBackupRestoreClick: () -> Unit = onBackupClick,
    onUpdatesClick: () -> Unit = {},
    initialTab: DashboardTab = DashboardTab.OVERVIEW,
    requestedTab: DashboardTab? = null,
    onClearRequestedTab: () -> Unit = {},
    snackbarMessage: String? = null,
    onClearSnackbarMessage: () -> Unit = {},
    selectedTab: DashboardTab? = null,
    onTabSelected: ((DashboardTab) -> Unit)? = null,
    backupProgressFlow: Flow<DriveBackupOperationProgress> = emptyFlow()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val readyState = uiState as? DashboardUiState.Ready
    val nextStatusChangeAtMillis = readyState?.statusSnapshot?.nextChangeAtMillis

    DisposableEffect(context, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.refreshStatusSnapshot()
        }
        val timeChangeReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                viewModel.refreshStatusSnapshot()
            }
        }
        val timeChangeFilter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(timeChangeReceiver, timeChangeFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(timeChangeReceiver, timeChangeFilter)
        }
        viewModel.refreshStatusSnapshot()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            runCatching { context.unregisterReceiver(timeChangeReceiver) }
        }
    }

    LaunchedEffect(lifecycleOwner, nextStatusChangeAtMillis) {
        val boundary = nextStatusChangeAtMillis ?: return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val waitMillis = boundary - System.currentTimeMillis()
            if (waitMillis > 0L) {
                delay(waitMillis)
            }
            viewModel.refreshStatusSnapshot()
        }
    }

    val backupProgress by backupProgressFlow.collectAsStateWithLifecycle(
        initialValue = DriveBackupOperationProgress()
    )
    val tabHistory = rememberSaveable(saver = listSaver(
        save = { it.map { tab -> tab.name } },
        restore = { saved ->
            saved.mapNotNull { runCatching { DashboardTab.valueOf(it) }.getOrNull() }
                .ifEmpty { listOf(initialTab) }
                .toMutableStateList()
        }
    )) {
        mutableStateListOf(initialTab)
    }
    val currentTab = selectedTab ?: tabHistory.lastOrNull() ?: DashboardTab.OVERVIEW

    var revealedSwipeKey by rememberSaveable { mutableStateOf<String?>(null) }
    var assetIdPendingDelete by rememberSaveable { mutableStateOf<String?>(null) }
    var showDeleteExpiredDialog by rememberSaveable { mutableStateOf(false) }
    var showItemsOverflowMenu by remember { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()

    fun selectTab(tab: DashboardTab) {
        revealedSwipeKey = null
        if (onTabSelected != null) {
            onTabSelected(tab)
        } else {
            applyDashboardTabSelection(tabHistory, tab)
        }
    }

    LaunchedEffect(requestedTab) {
        if (requestedTab != null) {
            selectTab(requestedTab)
            onClearRequestedTab()
        }
    }

    LaunchedEffect(uiState, currentTab, revealedSwipeKey) {
        val ready = uiState as? DashboardUiState.Ready ?: return@LaunchedEffect
        fun isKeyVisible(target: String): Boolean = when {
            currentTab == DashboardTab.ITEMS && target.startsWith("items_") -> {
                val id = target.removePrefix("items_")
                ready.filteredAssets.any { it.asset.id == id }
            }
            currentTab == DashboardTab.OVERVIEW && target.startsWith("overview_attention_") -> {
                val id = target.removePrefix("overview_attention_")
                ready.rawAssets.any { it.asset.id == id }
            }
            currentTab == DashboardTab.OVERVIEW && target.startsWith("overview_recent_") -> {
                val id = target.removePrefix("overview_recent_")
                ready.rawAssets.any { it.asset.id == id }
            }
            currentTab == DashboardTab.DATES && (target.startsWith("dates_exp_") || target.startsWith("dates_war_")) -> {
                val id = target.removePrefix("dates_exp_").removePrefix("dates_war_")
                ready.rawAssets.any { it.asset.id == id }
            }
            else -> false
        }
        if (revealedSwipeKey != null && !isKeyVisible(revealedSwipeKey!!)) {
            revealedSwipeKey = null
        }
    }

    val activity = context as? Activity

    // When NavHost owns tab routing (onTabSelected != null), NavHost handles Back natively.
    val handleStandaloneTabBack = onTabSelected == null && currentTab != DashboardTab.OVERVIEW
    BackHandler(enabled = handleStandaloneTabBack) {
        if (handleStandaloneTabBack) {
            popNonOverviewDashboardTab(tabHistory)
        } else {
            activity?.finish()
        }
    }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(snackbarMessage) {
        if (!snackbarMessage.isNullOrBlank()) {
            snackbarHostState.showSnackbar(snackbarMessage)
            onClearSnackbarMessage()
        }
    }

    var showAboutDialog by remember { mutableStateOf(false) }

    var hasPermission by remember {
        mutableStateOf(ExpiryNotificationHelper.hasNotificationPermission(context))
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPermission = granted
        viewModel.dismissNotificationIntro()
    }

    val subtitle = when (currentTab) {
        DashboardTab.OVERVIEW -> stringResource(R.string.app_subtitle)
        DashboardTab.ITEMS -> stringResource(R.string.dashboard_subtitle_items)
        DashboardTab.DATES -> stringResource(R.string.dashboard_subtitle_dates)
        DashboardTab.MORE -> stringResource(R.string.dashboard_subtitle_more)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            KeepwiseTopBar(
                title = stringResource(R.string.app_name),
                subtitle = subtitle,
                actions = {
                    if (readyState != null && (currentTab == DashboardTab.ITEMS || currentTab == DashboardTab.DATES)) {
                        Box {
                            IconButton(
                                onClick = { showItemsOverflowMenu = true },
                                modifier = Modifier.testTag("dashboard_more_actions_button")
                            ) {
                                Icon(
                                    imageVector = KeepwiseIcons.MoreOptions,
                                    contentDescription = stringResource(R.string.cd_more_item_actions),
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                                )
                            }
                            DropdownMenu(
                                expanded = showItemsOverflowMenu,
                                onDismissRequest = { showItemsOverflowMenu = false }
                            ) {
                                val hasExpired = readyState.metrics.expiredCount > 0
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = if (hasExpired) {
                                                stringResource(
                                                    R.string.action_delete_expired_count,
                                                    readyState.metrics.expiredCount
                                                )
                                            } else {
                                                stringResource(R.string.action_delete_all_expired)
                                            },
                                            color = if (hasExpired) {
                                                LocalKeepwiseColors.current.destructive
                                            } else {
                                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                                            }
                                        )
                                    },
                                    enabled = hasExpired,
                                    leadingIcon = {
                                        Icon(
                                            imageVector = KeepwiseIcons.Delete,
                                            contentDescription = null,
                                            tint = if (hasExpired) {
                                                LocalKeepwiseColors.current.destructive
                                            } else {
                                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                                            },
                                            modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                                        )
                                    },
                                    onClick = {
                                        showItemsOverflowMenu = false
                                        showDeleteExpiredDialog = true
                                    },
                                    modifier = Modifier.testTag("menu_delete_all_expired")
                                )
                            }
                        }
                    }
                    IconButton(
                        onClick = {
                            revealedSwipeKey = null
                            onSettingsClick()
                        },
                        modifier = Modifier.testTag("dashboard_settings_button")
                    ) {
                        Icon(
                            imageVector = KeepwiseIcons.Settings,
                            contentDescription = stringResource(R.string.cd_settings),
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                        )
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar(
                containerColor = MaterialTheme.colorScheme.surface,
                tonalElevation = 0.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(80.dp)
                    .testTag("dashboard_bottom_nav")
            ) {
                DashboardTab.entries.forEach { tab ->
                    val selected = currentTab == tab
                    val tabLabel = localizedTabLabel(tab)
                    NavigationBarItem(
                        selected = selected,
                        onClick = { selectTab(tab) },
                        alwaysShowLabel = true,
                        icon = {
                            Icon(
                                imageVector = if (selected) tab.selectedIcon else tab.icon,
                                contentDescription = tabLabel,
                                modifier = Modifier.size(KeepwiseIconSizes.BottomNav)
                            )
                        },
                        label = {
                            Text(
                                text = tabLabel,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 12.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                )
                            )
                        },
                        modifier = Modifier.testTag("nav_tab_${tab.name.lowercase()}"),
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.onPrimary,
                            selectedTextColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            indicatorColor = MaterialTheme.colorScheme.primary
                        )
                    )
                }
            }
        },
        floatingActionButtonPosition = FabPosition.End,
        floatingActionButton = {
            if (currentTab != DashboardTab.MORE) {
                FloatingActionButton(
                    onClick = { onAddAssetClick() },
                    shape = CircleShape,
                    modifier = Modifier.testTag("fab_add_asset"),
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ) {
                    Icon(
                        imageVector = KeepwiseIcons.Add,
                        contentDescription = stringResource(R.string.action_add_item),
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (backupProgress.isRunning) {
                val stageText = when (backupProgress.stage) {
                    DriveBackupStage.PREPARING -> stringResource(R.string.backup_stage_preparing)
                    DriveBackupStage.CREATING_ARCHIVE -> stringResource(R.string.backup_stage_creating)
                    DriveBackupStage.UPLOADING -> stringResource(R.string.backup_stage_uploading)
                    DriveBackupStage.VERIFYING -> stringResource(R.string.backup_stage_verifying)
                    else -> stringResource(R.string.progress_backing_up_drive)
                }
                Surface(
                    onClick = onBackupRestoreClick,
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("dashboard_backup_progress_banner")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        androidx.compose.material3.CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                        Text(
                            text = stageText,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.TopCenter
            ) {
                when (val state = uiState) {
                is DashboardUiState.Loading -> LoadingStateView()
                is DashboardUiState.Error -> ErrorStateView(message = localizedStatusMessage(state.message))
                is DashboardUiState.Ready -> {
                    when (currentTab) {
                        DashboardTab.OVERVIEW -> {
                            val showIntro = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                !state.settings.hasSeenNotificationIntro &&
                                !hasPermission

                            OverviewTabContent(
                                state = state,
                                revealedSwipeKey = revealedSwipeKey,
                                onSwipeRevealChange = { key, revealed ->
                                    revealedSwipeKey = if (revealed) key else if (revealedSwipeKey == key) null else revealedSwipeKey
                                },
                                onAddAssetClick = {
                                    revealedSwipeKey = null
                                    onAddAssetClick()
                                },
                                onAssetClick = { assetId ->
                                    revealedSwipeKey = null
                                    onAssetClick(assetId)
                                },
                                onRequestDeleteAsset = { assetId ->
                                    assetIdPendingDelete = assetId
                                },
                                onViewAllItemsClick = {
                                    viewModel.clearFilters()
                                    selectTab(DashboardTab.ITEMS)
                                },
                                onActiveClick = {
                                    viewModel.onWarrantyFilterSelected(WarrantyFilter.ACTIVE)
                                    selectTab(DashboardTab.ITEMS)
                                },
                                onExpiringSoonClick = {
                                    viewModel.openExpiringSoonFromOverview()
                                    selectTab(DashboardTab.ITEMS)
                                },
                                onExpiredClick = {
                                    viewModel.onWarrantyFilterSelected(WarrantyFilter.EXPIRED)
                                    selectTab(DashboardTab.ITEMS)
                                },
                                onDocumentsClick = {
                                    revealedSwipeKey = null
                                    onDocumentsClick()
                                },
                                showNotificationIntro = showIntro,
                                onAllowNotifications = {
                                    revealedSwipeKey = null
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        viewModel.dismissNotificationIntro()
                                    }
                                },
                                onDismissNotificationIntro = { viewModel.dismissNotificationIntro() }
                            )
                        }
                        DashboardTab.ITEMS -> ItemsTabContent(
                            state = state,
                            revealedSwipeKey = revealedSwipeKey,
                            onSwipeRevealChange = { key, revealed ->
                                revealedSwipeKey = if (revealed) key else if (revealedSwipeKey == key) null else revealedSwipeKey
                            },
                            onSearchQueryChanged = {
                                revealedSwipeKey = null
                                viewModel.onSearchQueryChanged(it)
                            },
                            onWarrantyFilterSelected = {
                                revealedSwipeKey = null
                                viewModel.onWarrantyFilterSelected(it)
                            },
                            onCategorySelected = {
                                revealedSwipeKey = null
                                viewModel.onCategorySelected(it)
                            },
                            onClearFilters = {
                                revealedSwipeKey = null
                                viewModel.clearFilters()
                            },
                            onDeleteExpiredClick = {
                                revealedSwipeKey = null
                                showDeleteExpiredDialog = true
                            },
                            onAddAssetClick = {
                                revealedSwipeKey = null
                                onAddAssetClick()
                            },
                            onAssetClick = { assetId ->
                                revealedSwipeKey = null
                                onAssetClick(assetId)
                            },
                            onRequestDeleteAsset = { assetId ->
                                assetIdPendingDelete = assetId
                            }
                        )
                        DashboardTab.DATES -> DatesTabContent(
                            state = state,
                            revealedSwipeKey = revealedSwipeKey,
                            onSwipeRevealChange = { key, revealed ->
                                revealedSwipeKey = if (revealed) key else if (revealedSwipeKey == key) null else revealedSwipeKey
                            },
                            onDatesFilterSelected = { filter ->
                                revealedSwipeKey = null
                                viewModel.onDatesFilterSelected(filter)
                            },
                            onDatesDateSelected = { date ->
                                revealedSwipeKey = null
                                viewModel.onDatesDateSelected(date)
                            },
                            onDatesClearSelectedDate = {
                                revealedSwipeKey = null
                                viewModel.onDatesClearSelectedDate()
                            },
                            onDatesPrevMonth = {
                                revealedSwipeKey = null
                                viewModel.onDatesPrevMonth()
                            },
                            onDatesNextMonth = {
                                revealedSwipeKey = null
                                viewModel.onDatesNextMonth()
                            },
                            onDatesJumpToToday = {
                                revealedSwipeKey = null
                                viewModel.onDatesJumpToToday()
                            },
                            onClearDatesFilters = {
                                revealedSwipeKey = null
                                viewModel.clearDatesFilters()
                            },
                            onDeleteExpiredClick = {
                                revealedSwipeKey = null
                                showDeleteExpiredDialog = true
                            },
                            onAssetClick = { assetId ->
                                revealedSwipeKey = null
                                onAssetClick(assetId)
                            },
                            onAddAssetClick = onAddAssetClick,
                            onRequestDeleteAsset = { assetId ->
                                assetIdPendingDelete = assetId
                            }
                        )
                        DashboardTab.MORE -> MoreTabContent(
                            state = state,
                            backupProgress = backupProgress,
                            onNotificationsClick = onNotificationsClick,
                            onSettingsClick = onSettingsClick,
                            onDocumentsClick = onDocumentsClick,
                            onBackupRestoreClick = onBackupRestoreClick,
                            onUpdatesClick = onUpdatesClick,
                            onAboutClick = { showAboutDialog = true }
                        )
                    }
                }
            }
            }
        }
    }

    val pendingDeleteAsset = (uiState as? DashboardUiState.Ready)
        ?.rawAssets
        ?.firstOrNull { it.asset.id == assetIdPendingDelete }
        ?.asset
    if (pendingDeleteAsset != null) {
        DeleteItemConfirmationDialog(
            itemName = pendingDeleteAsset.name,
            onConfirm = {
                assetIdPendingDelete = null
                revealedSwipeKey = null
                viewModel.deleteAsset(pendingDeleteAsset.id) { success ->
                    if (!success) {
                        coroutineScope.launch {
                            snackbarHostState.showSnackbar(context.getString(R.string.msg_delete_item_failed))
                        }
                    }
                }
            },
            onDismiss = {
                assetIdPendingDelete = null
                revealedSwipeKey = null
            }
        )
    }

    val currentReadyState = uiState as? DashboardUiState.Ready
    if (showDeleteExpiredDialog && currentReadyState != null) {
        val expiredCount = currentReadyState.metrics.expiredCount
        DeleteAllExpiredConfirmationDialog(
            expiredCount = expiredCount,
            onConfirm = {
                showDeleteExpiredDialog = false
                revealedSwipeKey = null
                viewModel.deleteAllExpiredAssets { result ->
                    coroutineScope.launch {
                        val message = when {
                            result == null -> context.getString(R.string.msg_delete_expired_failed)
                            result.deletedItemCount == 0 -> context.getString(R.string.msg_no_expired_items)
                            else -> context.getString(R.string.msg_deleted_expired_count, result.deletedItemCount)
                        }
                        snackbarHostState.showSnackbar(message)
                    }
                }
            },
            onDismiss = { showDeleteExpiredDialog = false }
        )
    }

    if (showAboutDialog) {
        AboutKeepwiseDialog(onDismiss = { showAboutDialog = false })
    }
}

@Composable
private fun OverviewTabContent(
    state: DashboardUiState.Ready,
    revealedSwipeKey: String?,
    onSwipeRevealChange: (String, Boolean) -> Unit,
    onAddAssetClick: () -> Unit,
    onAssetClick: (String) -> Unit,
    onRequestDeleteAsset: (String) -> Unit,
    onViewAllItemsClick: () -> Unit,
    onActiveClick: () -> Unit,
    onExpiringSoonClick: () -> Unit,
    onExpiredClick: () -> Unit,
    onDocumentsClick: () -> Unit,
    showNotificationIntro: Boolean,
    onAllowNotifications: () -> Unit,
    onDismissNotificationIntro: () -> Unit
) {
    val semanticColors = LocalKeepwiseColors.current
    val statusSnapshot = state.statusSnapshot
    val attentionItems = remember(state.rawAssets, statusSnapshot) {
        state.rawAssets.filter { item ->
            statusSnapshot.byAssetId[item.asset.id]?.needsDashboardAttention() == true
        }.take(3)
    }

    val recentlyAdded = remember(state.rawAssets) {
        state.rawAssets.sortedByDescending { it.asset.createdAtMillis }.take(3)
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .widthIn(max = 840.dp)
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 104.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "hero_banner") {
                InventorySummaryHeroCard(
                    metrics = state.metrics,
                    onTotalItemsClick = onViewAllItemsClick,
                    onActiveClick = onActiveClick,
                    onExpiringSoonClick = onExpiringSoonClick,
                    onExpiredClick = onExpiredClick,
                    onDocumentsClick = onDocumentsClick
                )
            }
            if (showNotificationIntro) {
                item(key = "first_install_notification_intro") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("first_install_notification_card"),
                        shape = RoundedCornerShape(KeepwiseComponentStyles.DefaultCornerRadius),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = KeepwiseComponentStyles.outlinedButtonBorder(emphasized = true)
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
                                    imageVector = KeepwiseIcons.Notifications,
                                    contentDescription = null,
                                    tint = KeepwiseComponentStyles.accentColor,
                                    modifier = Modifier.size(KeepwiseIconSizes.Leading)
                                )
                                Text(
                                    text = stringResource(R.string.intro_notifications_title),
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            Text(
                                text = stringResource(R.string.intro_notifications_body),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                                if (maxWidth < 320.dp) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Button(
                                            onClick = onAllowNotifications,
                                            colors = KeepwiseComponentStyles.primaryButtonColors(),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(48.dp)
                                                .testTag("intro_allow_notifications_button"),
                                            shape = KeepwiseComponentStyles.buttonShape(compact = true)
                                        ) {
                                            Text(stringResource(R.string.intro_notifications_enable), maxLines = 1)
                                        }
                                        OutlinedButton(
                                            onClick = onDismissNotificationIntro,
                                            colors = KeepwiseComponentStyles.outlinedButtonColors(emphasized = false),
                                            border = KeepwiseComponentStyles.outlinedButtonBorder(emphasized = false),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(48.dp)
                                                .testTag("intro_dismiss_notifications_button"),
                                            shape = KeepwiseComponentStyles.buttonShape(compact = true)
                                        ) {
                                            Text(stringResource(R.string.intro_notifications_not_now), maxLines = 1)
                                        }
                                    }
                                } else {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        OutlinedButton(
                                            onClick = onDismissNotificationIntro,
                                            colors = KeepwiseComponentStyles.outlinedButtonColors(emphasized = false),
                                            border = KeepwiseComponentStyles.outlinedButtonBorder(emphasized = false),
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(48.dp)
                                                .testTag("intro_dismiss_notifications_button"),
                                            shape = KeepwiseComponentStyles.buttonShape(compact = true)
                                        ) {
                                            Text(stringResource(R.string.intro_notifications_not_now), maxLines = 1)
                                        }
                                        Button(
                                            onClick = onAllowNotifications,
                                            colors = KeepwiseComponentStyles.primaryButtonColors(),
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(48.dp)
                                                .testTag("intro_allow_notifications_button"),
                                            shape = KeepwiseComponentStyles.buttonShape(compact = true)
                                        ) {
                                            Text(stringResource(R.string.intro_notifications_enable), maxLines = 1)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (state.allCount > 0 && attentionItems.isNotEmpty()) {
                item(key = "header_needs_attention") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = KeepwiseIcons.AlertWarning,
                            contentDescription = null,
                            tint = semanticColors.warrantyExpiring,
                            modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                        )
                        Text(
                            text = stringResource(R.string.section_needs_attention),
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                items(attentionItems, key = { "attention_${it.asset.id}" }) { item ->
                    val attentionKey = "overview_attention_${item.asset.id}"
                    SwipeToRevealDeleteContainer(
                        itemId = item.asset.id,
                        itemName = item.asset.name,
                        isRevealed = revealedSwipeKey == attentionKey,
                        onRevealChange = { revealed -> onSwipeRevealChange(attentionKey, revealed) },
                        onDeleteClick = { onRequestDeleteAsset(item.asset.id) },
                        deleteButtonTestTag = "swipe_delete_attention_${item.asset.id}"
                    ) {
                        OverviewAttentionCard(
                            item = item,
                            statusProjection = statusSnapshot.byAssetId.getValue(item.asset.id),
                            expiringThresholdDays = state.expiringThresholdDays,
                            onClick = { onAssetClick(item.asset.id) }
                        )
                    }
                }
            }

            if (state.allCount > 0) {
                item(key = "header_recently_added") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = KeepwiseIcons.HistoryLog,
                                contentDescription = null,
                                tint = LocalKeepwiseColors.current.interactiveAccent,
                                modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                            )
                            Text(
                                text = stringResource(R.string.section_recently_added),
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        TextButton(
                            onClick = onViewAllItemsClick,
                            colors = KeepwiseComponentStyles.textButtonColors()
                        ) {
                            Text(stringResource(R.string.action_all_count, state.allCount))
                        }
                    }
                }

                items(recentlyAdded, key = { it.asset.id }) { item ->
                    val recentKey = "overview_recent_${item.asset.id}"
                    SwipeToRevealDeleteContainer(
                        itemId = item.asset.id,
                        itemName = item.asset.name,
                        isRevealed = revealedSwipeKey == recentKey,
                        onRevealChange = { revealed -> onSwipeRevealChange(recentKey, revealed) },
                        onDeleteClick = { onRequestDeleteAsset(item.asset.id) },
                        deleteButtonTestTag = "swipe_delete_recent_${item.asset.id}"
                    ) {
                        ItemCard(
                            item = item,
                            statusProjection = statusSnapshot.byAssetId.getValue(item.asset.id),
                            expiringThresholdDays = state.expiringThresholdDays,
                            onClick = { onAssetClick(item.asset.id) }
                        )
                    }
                }
            }

            if (state.allCount == 0) {
                item(key = "empty_items") {
                    EmptyStateView(
                        title = stringResource(R.string.empty_items_title),
                        message = stringResource(R.string.empty_items_message),
                        actionLabel = stringResource(R.string.action_add_first_item),
                        onAction = onAddAssetClick,
                        showArtwork = true
                    )
                }
            }
        }
    }
}

@Composable
private fun OverviewAttentionCard(
    item: AssetWithDocuments,
    statusProjection: AssetStatusProjection,
    expiringThresholdDays: Int,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .testTag("needs_attention_card_${item.asset.id}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val attentionTarget = statusProjection.attentionDisplayKind(
                hasExpiryDate = item.asset.expiryDateEpochDay != null,
                hasWarrantyDate = item.asset.warrantyExpiryMillis != null
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.asset.name,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val subtitleText = when (attentionTarget) {
                    AttentionDisplayKind.EXPIRY -> item.asset.expiryDateEpochDay?.let {
                        stringResource(R.string.attention_expiry_prefix, KeepwiseFormatters.formatEpochDay(it))
                    } ?: localizedCategoryLabel(item.asset.category)
                    AttentionDisplayKind.WARRANTY -> item.asset.warrantyExpiryMillis?.let {
                        stringResource(R.string.attention_warranty_prefix, KeepwiseFormatters.formatDate(it))
                    } ?: localizedCategoryLabel(item.asset.category)
                    AttentionDisplayKind.CATEGORY -> localizedCategoryLabel(item.asset.category)
                }
                Text(
                    text = subtitleText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            when (attentionTarget) {
                AttentionDisplayKind.EXPIRY -> item.asset.expiryDateEpochDay?.let { expiryEpochDay ->
                    ExpiryStatusBadge(
                        expiryDateEpochDay = expiryEpochDay,
                        statusProjection = statusProjection
                    )
                }
                AttentionDisplayKind.WARRANTY -> item.asset.warrantyExpiryMillis?.let { warrantyMillis ->
                    WarrantyStatusBadge(
                        warrantyExpiryMillis = warrantyMillis,
                        expiringThresholdDays = expiringThresholdDays,
                        statusProjection = statusProjection
                    )
                }
                AttentionDisplayKind.CATEGORY -> Unit
            }
        }
    }
}

@Composable
private fun InventorySummaryHeroCard(
    metrics: InventoryMetrics,
    onTotalItemsClick: () -> Unit,
    onActiveClick: () -> Unit,
    onExpiringSoonClick: () -> Unit,
    onExpiredClick: () -> Unit,
    onDocumentsClick: () -> Unit
) {
    val semanticColors = LocalKeepwiseColors.current

    Surface(
        onClick = onTotalItemsClick,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("inventory_hero_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.hero_total_items),
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = metrics.totalAssets.toString(),
                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                Icon(
                    imageVector = KeepwiseIcons.ChevronRight,
                    contentDescription = stringResource(R.string.cd_view_all_items),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 1.dp)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                SummaryMetricItem(
                    label = stringResource(R.string.metric_active),
                    value = metrics.activeWarranties.toString(),
                    valueColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f).clickable(onClick = onActiveClick)
                )
                Box(
                    modifier = Modifier
                        .height(28.dp)
                        .width(1.dp)
                        .background(MaterialTheme.colorScheme.outlineVariant)
                )
                SummaryMetricItem(
                    label = stringResource(R.string.metric_expiring_soon),
                    value = metrics.expiringSoonCount.toString(),
                    valueColor = if (metrics.expiringSoonCount > 0) semanticColors.warrantyExpiring else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f).clickable(onClick = onExpiringSoonClick)
                )
                Box(
                    modifier = Modifier
                        .height(28.dp)
                        .width(1.dp)
                        .background(MaterialTheme.colorScheme.outlineVariant)
                )
                SummaryMetricItem(
                    label = stringResource(R.string.metric_expired),
                    value = metrics.expiredCount.toString(),
                    valueColor = if (metrics.expiredCount > 0) semanticColors.warrantyExpired else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f).clickable(onClick = onExpiredClick)
                )
                Box(
                    modifier = Modifier
                        .height(28.dp)
                        .width(1.dp)
                        .background(MaterialTheme.colorScheme.outlineVariant)
                )
                SummaryMetricItem(
                    label = stringResource(R.string.metric_documents),
                    value = metrics.totalDocuments.toString(),
                    valueColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f).clickable(onClick = onDocumentsClick)
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ItemsTabContent(
    state: DashboardUiState.Ready,
    revealedSwipeKey: String?,
    onSwipeRevealChange: (String, Boolean) -> Unit,
    onSearchQueryChanged: (String) -> Unit,
    onWarrantyFilterSelected: (WarrantyFilter) -> Unit,
    onCategorySelected: (String?) -> Unit,
    onClearFilters: () -> Unit,
    onDeleteExpiredClick: () -> Unit,
    onAddAssetClick: () -> Unit,
    onAssetClick: (String) -> Unit,
    onRequestDeleteAsset: (String) -> Unit
) {
    var categoryMenuExpanded by remember { mutableStateOf(false) }
    val allCategories = remember(state.availableCategories) {
        AssetCategories.sortCategories(AssetCategories.PRESETS + state.availableCategories)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        val hasActiveFilter = state.warrantyFilter != WarrantyFilter.ALL || state.selectedCategory != null || state.searchQuery.isNotBlank()
        if (hasActiveFilter) {
            item(key = "active_filter_banner") {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("active_filter_banner")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        val warrantyLabel = localizedWarrantyFilterLabel(state.warrantyFilter)
                        val categoryLabel = state.selectedCategory?.let { localizedCategoryLabel(it) }
                        val filterText = when {
                            state.warrantyFilter != WarrantyFilter.ALL && categoryLabel != null ->
                                stringResource(R.string.filter_banner_warranty_category, warrantyLabel, categoryLabel)
                            state.warrantyFilter != WarrantyFilter.ALL ->
                                stringResource(R.string.filter_banner_warranty, warrantyLabel)
                            categoryLabel != null ->
                                stringResource(R.string.filter_banner_category, categoryLabel)
                            else -> stringResource(R.string.filter_banner_search, state.searchQuery)
                        }
                        Text(
                            text = filterText,
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp)
                        )
                        if (state.warrantyFilter == WarrantyFilter.EXPIRED && state.metrics.expiredCount > 0) {
                            TextButton(
                                onClick = onDeleteExpiredClick,
                                modifier = Modifier.testTag("delete_expired_banner_btn")
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.action_delete_expired_count,
                                        state.metrics.expiredCount
                                    ),
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                    color = LocalKeepwiseColors.current.destructive
                                )
                            }
                        }
                        TextButton(
                            onClick = onClearFilters,
                            modifier = Modifier.testTag("clear_filter_banner_btn")
                        ) {
                            Text(
                                text = stringResource(R.string.action_clear_filter),
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = LocalKeepwiseColors.current.interactiveAccent
                            )
                        }
                    }
                }
            }
        }

        item(key = "assets_search_bar") {
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = onSearchQueryChanged,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("dashboard_search_input"),
                placeholder = {
                    Text(
                        text = stringResource(R.string.search_items_placeholder),
                        style = MaterialTheme.typography.bodyMedium
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = KeepwiseIcons.Search,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                    )
                },
                trailingIcon = {
                    if (state.searchQuery.isNotEmpty()) {
                        IconButton(
                            onClick = { onSearchQueryChanged("") },
                            modifier = Modifier.testTag("clear_search_button")
                        ) {
                            Icon(
                                imageVector = KeepwiseIcons.Close,
                                contentDescription = stringResource(R.string.cd_clear_search),
                                modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                            )
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(8.dp),
                colors = KeepwiseComponentStyles.textFieldColors()
            )
        }

        item(key = "warranty_filters") {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("items_status_filters_row"),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                WarrantyFilter.entries.forEach { filter ->
                    val selected = state.warrantyFilter == filter
                    val countValue = when (filter) {
                        WarrantyFilter.ALL -> state.allCount
                        WarrantyFilter.ACTIVE -> state.metrics.activeWarranties
                        WarrantyFilter.EXPIRING -> state.metrics.expiringSoonCount
                        WarrantyFilter.EXPIRED -> state.metrics.expiredCount
                        WarrantyFilter.WARRANTY -> state.metrics.warrantyCount
                    }
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = KeepwiseComponentStyles.chipContainerColor(selected),
                        border = KeepwiseComponentStyles.chipBorder(selected),
                        modifier = Modifier
                            .heightIn(min = 38.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .selectable(
                                selected = selected,
                                role = Role.Tab,
                                onClick = { onWarrantyFilterSelected(filter) }
                            )
                            .testTag("filter_chip_${filter.name.lowercase()}")
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.filter_chip_count,
                                    localizedWarrantyFilterLabel(filter),
                                    countValue
                                ),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 11.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                                ),
                                color = KeepwiseComponentStyles.chipTextColor(selected),
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        }

        item(key = "assets_category_filter_menu") {
            val selectedCategoryLabel = state.selectedCategory?.let {
                localizedCategoryLabel(it)
            } ?: stringResource(R.string.filter_all_categories)
            val isCategoryFiltered = state.selectedCategory != null

            Box(modifier = Modifier.fillMaxWidth()) {
                Surface(
                    onClick = { categoryMenuExpanded = true },
                    shape = RoundedCornerShape(8.dp),
                    color = if (isCategoryFiltered) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
                    border = BorderStroke(
                        width = if (categoryMenuExpanded || isCategoryFiltered) 1.5.dp else 1.dp,
                        color = if (categoryMenuExpanded || isCategoryFiltered) {
                            LocalKeepwiseColors.current.interactiveAccent
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        }
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 42.dp)
                        .testTag("items_category_dropdown_button")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = KeepwiseIcons.Filter,
                            contentDescription = stringResource(R.string.filter_category_menu_cd),
                            tint = if (isCategoryFiltered) {
                                LocalKeepwiseColors.current.interactiveAccent
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = if (isCategoryFiltered) {
                                stringResource(R.string.filter_category_menu_label, selectedCategoryLabel)
                            } else {
                                selectedCategoryLabel
                            },
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontWeight = if (isCategoryFiltered) FontWeight.SemiBold else FontWeight.Medium
                            ),
                            color = if (isCategoryFiltered) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Icon(
                            imageVector = if (categoryMenuExpanded) KeepwiseIcons.ChevronUp else KeepwiseIcons.ChevronDown,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }

                val categoryMenuScrollState = rememberScrollState()
                LaunchedEffect(categoryMenuExpanded) {
                    if (categoryMenuExpanded) {
                        categoryMenuScrollState.scrollTo(0)
                    }
                }
                DropdownMenu(
                    expanded = categoryMenuExpanded,
                    onDismissRequest = { categoryMenuExpanded = false },
                    scrollState = categoryMenuScrollState,
                    modifier = Modifier
                        .widthIn(min = 240.dp, max = 340.dp)
                        .heightIn(max = 360.dp)
                        .testTag("items_category_dropdown_menu")
                ) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = stringResource(R.string.filter_all_categories),
                                fontWeight = if (state.selectedCategory == null) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (state.selectedCategory == null) {
                                    LocalKeepwiseColors.current.interactiveAccent
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 2
                            )
                        },
                        trailingIcon = if (state.selectedCategory == null) {
                            {
                                Icon(
                                    imageVector = KeepwiseIcons.Save,
                                    contentDescription = null,
                                    tint = LocalKeepwiseColors.current.interactiveAccent,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        } else null,
                        onClick = {
                            onCategorySelected(null)
                            categoryMenuExpanded = false
                        },
                        modifier = Modifier.testTag("items_category_option_all")
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    allCategories.forEach { category ->
                        val isSelected = state.selectedCategory.equals(category, ignoreCase = true)
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = localizedCategoryLabel(category),
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (isSelected) {
                                        LocalKeepwiseColors.current.interactiveAccent
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 2
                                )
                            },
                            trailingIcon = if (isSelected) {
                                {
                                    Icon(
                                        imageVector = KeepwiseIcons.Save,
                                        contentDescription = null,
                                        tint = LocalKeepwiseColors.current.interactiveAccent,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            } else null,
                            onClick = {
                                onCategorySelected(category)
                                categoryMenuExpanded = false
                            },
                            modifier = Modifier.testTag("items_category_option_$category")
                        )
                    }
                }
            }
        }

        if (state.filteredAssets.isEmpty()) {
            item(key = "assets_empty_filter") {
                EmptyStateView(
                    title = stringResource(R.string.empty_filter_title),
                    message = stringResource(R.string.empty_filter_message),
                    actionLabel = stringResource(R.string.action_clear_filters),
                    onAction = onClearFilters,
                    showArtwork = false
                )
            }
        } else {
            items(state.filteredAssets, key = { it.asset.id }) { item ->
                val assetId = item.asset.id
                val swipeKey = "items_$assetId"
                SwipeToRevealDeleteContainer(
                    itemId = assetId,
                    itemName = item.asset.name,
                    isRevealed = revealedSwipeKey == swipeKey,
                    onRevealChange = { revealed -> onSwipeRevealChange(swipeKey, revealed) },
                    onDeleteClick = { onRequestDeleteAsset(assetId) },
                    deleteButtonTestTag = "swipe_delete_items_$assetId"
                ) {
                    ItemCard(
                        item = item,
                        statusProjection = state.statusSnapshot.byAssetId.getValue(item.asset.id),
                        expiringThresholdDays = state.expiringThresholdDays,
                        onClick = { onAssetClick(assetId) }
                    )
                }
            }
        }
    }
}

@Composable
private fun DatesTabContent(
    state: DashboardUiState.Ready,
    revealedSwipeKey: String?,
    onSwipeRevealChange: (String, Boolean) -> Unit,
    onDatesFilterSelected: (DatesEventFilter) -> Unit,
    onDatesDateSelected: (LocalDate) -> Unit,
    onDatesClearSelectedDate: () -> Unit,
    onDatesPrevMonth: () -> Unit,
    onDatesNextMonth: () -> Unit,
    onDatesJumpToToday: () -> Unit,
    onClearDatesFilters: () -> Unit,
    onDeleteExpiredClick: () -> Unit,
    onAssetClick: (String) -> Unit,
    onAddAssetClick: () -> Unit,
    onRequestDeleteAsset: (String) -> Unit
) {
    val semanticColors = LocalKeepwiseColors.current
    val today = state.statusSnapshot.today
    val visibleMonth = state.datesVisibleMonth
    val selectedDate = state.datesSelectedDate
    val selectedFilter = state.datesFilter
    val warrantyMarkerColor = Color(0xFF38BDF8)

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .widthIn(max = 840.dp),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Compact Data-Driven Summary Strip
        item(key = "dates_summary_strip") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("dates_summary_row"),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DatesSummaryPill(
                    label = stringResource(R.string.dates_summary_upcoming_expiries),
                    count = state.datesSummary.upcomingExpiries,
                    accentColor = semanticColors.expiryTomorrow,
                    selected = selectedFilter == DatesEventFilter.UPCOMING && selectedDate == null,
                    onClick = {
                        onDatesClearSelectedDate()
                        onDatesFilterSelected(DatesEventFilter.UPCOMING)
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("dates_summary_upcoming")
                )
                DatesSummaryPill(
                    label = stringResource(R.string.dates_summary_expired),
                    count = state.datesSummary.expiredItems,
                    accentColor = if (state.datesSummary.expiredItems > 0) {
                        semanticColors.expiryExpired
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    selected = selectedFilter == DatesEventFilter.EXPIRED && selectedDate == null,
                    onClick = {
                        onDatesClearSelectedDate()
                        onDatesFilterSelected(DatesEventFilter.EXPIRED)
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("dates_summary_expired")
                )
                DatesSummaryPill(
                    label = stringResource(R.string.dates_summary_warranties),
                    count = state.datesSummary.warrantyEvents,
                    accentColor = warrantyMarkerColor,
                    selected = selectedFilter == DatesEventFilter.WARRANTY && selectedDate == null,
                    onClick = {
                        onDatesClearSelectedDate()
                        onDatesFilterSelected(DatesEventFilter.WARRANTY)
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("dates_summary_warranties")
                )
            }
        }

        // 2. Compact Monthly Calendar Card
        item(key = "dates_calendar_card") {
            CompactDatesCalendarCard(
                visibleMonth = visibleMonth,
                today = today,
                selectedDate = selectedDate,
                daySummaries = state.datesDaySummaries,
                expiryDotColor = semanticColors.expiryTomorrow,
                expiredDotColor = semanticColors.expiryExpired,
                warrantyDotColor = warrantyMarkerColor,
                onPrevMonth = onDatesPrevMonth,
                onNextMonth = onDatesNextMonth,
                onJumpToToday = onDatesJumpToToday,
                onSelectDate = onDatesDateSelected
            )
        }

        // 3. Compact 5-Option Filter Row
        item(key = "dates_filter_chips_row") {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .testTag("dates_filter_chips_row")
            ) {
                DatesEventFilter.entries.forEach { filter ->
                    val selected = selectedFilter == filter
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = KeepwiseComponentStyles.chipContainerColor(selected),
                        border = KeepwiseComponentStyles.chipBorder(selected),
                        modifier = Modifier
                            .heightIn(min = 36.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .selectable(
                                selected = selected,
                                role = Role.Tab,
                                onClick = { onDatesFilterSelected(filter) }
                            )
                            .testTag("dates_filter_chip_${filter.name.lowercase()}")
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = localizedDatesFilterLabel(filter),
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                                ),
                                color = KeepwiseComponentStyles.chipTextColor(selected),
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        }

        // 4. Active Filter or Selected Date Context Bar
        if (selectedDate != null || selectedFilter != DatesEventFilter.ALL) {
            item(key = "dates_active_filter_banner") {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("dates_active_filter_banner")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        val bannerLabel = if (selectedDate != null) {
                            stringResource(
                                R.string.dates_selected_date_header,
                                KeepwiseFormatters.formatEpochDay(selectedDate.toEpochDay())
                            )
                        } else {
                            stringResource(
                                R.string.filter_banner_warranty,
                                localizedDatesFilterLabel(selectedFilter)
                            )
                        }
                        Text(
                            text = bannerLabel,
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (selectedFilter == DatesEventFilter.EXPIRED && state.metrics.expiredCount > 0) {
                            TextButton(
                                onClick = onDeleteExpiredClick,
                                modifier = Modifier.testTag("dates_delete_expired_btn")
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.action_delete_expired_count,
                                        state.metrics.expiredCount
                                    ),
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                    color = semanticColors.destructive
                                )
                            }
                        }
                        TextButton(
                            onClick = if (selectedDate != null) onDatesClearSelectedDate else onClearDatesFilters,
                            modifier = Modifier.testTag(
                                if (selectedDate != null) "dates_clear_selected_date" else "dates_clear_filter_btn"
                            )
                        ) {
                            Text(
                                text = stringResource(
                                    if (selectedDate != null) R.string.dates_selected_date_clear else R.string.action_clear_filter
                                ),
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = LocalKeepwiseColors.current.interactiveAccent
                            )
                        }
                    }
                }
            }
        }

        // 5. Smart Agenda / Selected Day Event List
        if (selectedDate != null) {
            val dayEvents = state.datesSelectedDateEvents
            if (dayEvents.isEmpty()) {
                item(key = "dates_empty_selected_day") {
                    EmptyStateView(
                        title = stringResource(
                            R.string.dates_empty_selected_date_title,
                            KeepwiseFormatters.formatEpochDay(selectedDate.toEpochDay())
                        ),
                        message = stringResource(R.string.dates_empty_selected_date_message),
                        actionLabel = stringResource(R.string.dates_selected_date_clear),
                        onAction = onDatesClearSelectedDate,
                        showArtwork = false
                    )
                }
            } else {
                items(
                    items = dayEvents,
                    key = { "day_${selectedDate}_${it.kind.name}_${it.assetWithDocs.asset.id}" }
                ) { event ->
                    DatesAgendaEventRow(
                        event = event,
                        warrantyMarkerColor = warrantyMarkerColor,
                        revealedSwipeKey = revealedSwipeKey,
                        onSwipeRevealChange = onSwipeRevealChange,
                        onAssetClick = onAssetClick,
                        onRequestDeleteAsset = onRequestDeleteAsset,
                        expiringThresholdDays = state.expiringThresholdDays
                    )
                }
            }
        } else if (state.datesAgendaSections.isEmpty()) {
            item(key = "dates_empty_agenda") {
                if (selectedFilter == DatesEventFilter.ALL) {
                    EmptyStateView(
                        title = stringResource(R.string.dates_empty_upcoming_title),
                        message = stringResource(R.string.dates_empty_upcoming_message),
                        actionLabel = stringResource(R.string.action_add_item),
                        onAction = onAddAssetClick,
                        showArtwork = false
                    )
                } else {
                    EmptyStateView(
                        title = stringResource(
                            R.string.dates_empty_filtered_title,
                            localizedDatesFilterLabel(selectedFilter)
                        ),
                        message = stringResource(R.string.dates_empty_filtered_message),
                        actionLabel = stringResource(R.string.action_show_all_dates),
                        onAction = onClearDatesFilters,
                        showArtwork = false
                    )
                }
            }
        } else {
            state.datesAgendaSections.forEach { section ->
                item(key = "agenda_header_${section.bucket.name}") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp, bottom = 2.dp)
                            .testTag("dates_agenda_header_${section.bucket.name.lowercase()}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = localizedAgendaBucketLabel(section.bucket),
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = if (section.bucket == AgendaBucket.EXPIRED) {
                                semanticColors.expiryExpired
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                        )
                        Text(
                            text = section.events.size.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                items(
                    items = section.events,
                    key = { "agenda_${section.bucket.name}_${it.kind.name}_${it.assetWithDocs.asset.id}" }
                ) { event ->
                    DatesAgendaEventRow(
                        event = event,
                        warrantyMarkerColor = warrantyMarkerColor,
                        revealedSwipeKey = revealedSwipeKey,
                        onSwipeRevealChange = onSwipeRevealChange,
                        onAssetClick = onAssetClick,
                        onRequestDeleteAsset = onRequestDeleteAsset,
                        expiringThresholdDays = state.expiringThresholdDays
                    )
                }
            }
        }
    }
}

@Composable
private fun DatesSummaryPill(
    label: String,
    count: Int,
    accentColor: Color,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = accentColor,
                maxLines = 1
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun CompactDatesCalendarCard(
    visibleMonth: YearMonth,
    today: LocalDate,
    selectedDate: LocalDate?,
    daySummaries: Map<LocalDate, DatesDaySummary>,
    expiryDotColor: Color,
    expiredDotColor: Color,
    warrantyDotColor: Color,
    onPrevMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onJumpToToday: () -> Unit,
    onSelectDate: (LocalDate) -> Unit
) {
    val locale = Locale.getDefault()
    val monthFormatter = remember(locale) {
        DateTimeFormatter.ofPattern("MMMM yyyy", locale)
    }
    val monthLabel = remember(visibleMonth, monthFormatter) {
        visibleMonth.atDay(1).format(monthFormatter)
    }
    val firstDayOfWeek = remember(locale) {
        WeekFields.of(locale).firstDayOfWeek
    }
    val weekdayLabels = remember(firstDayOfWeek, locale) {
        (0 until 7).map { offset ->
            firstDayOfWeek.plus(offset.toLong()).getDisplayName(TextStyle.NARROW, locale)
        }
    }
    val monthCells = remember(visibleMonth, firstDayOfWeek) {
        val firstOfMonth = visibleMonth.atDay(1)
        val leadingEmpty = (firstOfMonth.dayOfWeek.value - firstDayOfWeek.value + 7) % 7
        val totalDays = visibleMonth.lengthOfMonth()
        val totalSlots = ((leadingEmpty + totalDays + 6) / 7) * 7
        List(totalSlots) { index ->
            val dayNum = index - leadingEmpty + 1
            if (dayNum in 1..totalDays) visibleMonth.atDay(dayNum) else null
        }
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dates_calendar_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            // Month Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = onPrevMonth,
                    modifier = Modifier
                        .size(36.dp)
                        .testTag("dates_cal_prev_month")
                ) {
                    Icon(
                        imageVector = KeepwiseIcons.ChevronLeft,
                        contentDescription = stringResource(R.string.dates_calendar_prev_month),
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(18.dp)
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = monthLabel,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag("dates_cal_month_label")
                    )
                    if (visibleMonth != YearMonth.from(today) || (selectedDate != null && selectedDate != today)) {
                        Surface(
                            onClick = onJumpToToday,
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                            modifier = Modifier.testTag("dates_cal_today_button")
                        ) {
                            Text(
                                text = stringResource(R.string.dates_action_today),
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                            )
                        }
                    }
                }

                IconButton(
                    onClick = onNextMonth,
                    modifier = Modifier
                        .size(36.dp)
                        .testTag("dates_cal_next_month")
                ) {
                    Icon(
                        imageVector = KeepwiseIcons.ChevronRight,
                        contentDescription = stringResource(R.string.dates_calendar_next_month),
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            // Weekday Header Row
            Row(modifier = Modifier.fillMaxWidth()) {
                weekdayLabels.forEach { dayName ->
                    Text(
                        text = dayName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // Calendar Week Rows
            monthCells.chunked(7).forEach { week ->
                Row(modifier = Modifier.fillMaxWidth()) {
                    week.forEach { date ->
                        if (date == null) {
                            Spacer(modifier = Modifier.weight(1f).height(38.dp))
                        } else {
                            val isToday = date == today
                            val isSelected = date == selectedDate
                            val summary = daySummaries[date]
                            val dayBg = when {
                                isSelected -> MaterialTheme.colorScheme.primary
                                isToday -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                                else -> Color.Transparent
                            }
                            val dayBorder = if (isToday && !isSelected) {
                                BorderStroke(1.dp, LocalKeepwiseColors.current.interactiveAccent)
                            } else {
                                null
                            }
                            Surface(
                                onClick = { onSelectDate(date) },
                                shape = RoundedCornerShape(8.dp),
                                color = dayBg,
                                border = dayBorder,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(38.dp)
                                    .padding(1.dp)
                                    .testTag("dates_cal_day_$date")
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxSize(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Text(
                                        text = date.dayOfMonth.toString(),
                                        style = MaterialTheme.typography.labelMedium.copy(
                                            fontWeight = if (isToday || isSelected) FontWeight.Bold else FontWeight.Medium
                                        ),
                                        color = when {
                                            isSelected -> MaterialTheme.colorScheme.onPrimary
                                            isToday -> MaterialTheme.colorScheme.onPrimaryContainer
                                            else -> MaterialTheme.colorScheme.onSurface
                                        },
                                        maxLines = 1
                                    )
                                    if (summary != null) {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.height(7.dp)
                                        ) {
                                            if (summary.hasExpiry) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(5.dp)
                                                        .clip(CircleShape)
                                                        .background(
                                                            when {
                                                                isSelected -> MaterialTheme.colorScheme.onPrimary
                                                                summary.hasExpiredExpiry -> expiredDotColor
                                                                else -> expiryDotColor
                                                            }
                                                        )
                                                )
                                            }
                                            if (summary.hasWarranty) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(5.dp)
                                                        .clip(RoundedCornerShape(1.5.dp))
                                                        .background(
                                                            if (isSelected) MaterialTheme.colorScheme.onPrimary else warrantyDotColor
                                                        )
                                                )
                                            }
                                            if (summary.totalCount > 2) {
                                                Text(
                                                    text = "+",
                                                    fontSize = 8.sp,
                                                    lineHeight = 8.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = if (isSelected) {
                                                        MaterialTheme.colorScheme.onPrimary
                                                    } else {
                                                        MaterialTheme.colorScheme.onSurfaceVariant
                                                    }
                                                )
                                            }
                                        }
                                    } else {
                                        Spacer(modifier = Modifier.height(7.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Subtle Marker Legend
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(expiryDotColor)
                    )
                    Text(
                        text = stringResource(R.string.dates_legend_expiry),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(RoundedCornerShape(1.5.dp))
                            .background(warrantyDotColor)
                    )
                    Text(
                        text = stringResource(R.string.dates_legend_warranty),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun DatesAgendaEventRow(
    event: DatesEventItem,
    warrantyMarkerColor: Color,
    revealedSwipeKey: String?,
    onSwipeRevealChange: (String, Boolean) -> Unit,
    onAssetClick: (String) -> Unit,
    onRequestDeleteAsset: (String) -> Unit,
    expiringThresholdDays: Int
) {
    val asset = event.assetWithDocs.asset
    val swipePrefix = if (event.kind == DateEventKind.EXPIRY) "dates_exp_" else "dates_war_"
    val swipeKey = "$swipePrefix${asset.id}"
    val cardTag = if (event.kind == DateEventKind.EXPIRY) {
        "dates_expiry_card_${asset.id}"
    } else {
        "dates_warranty_card_${asset.id}"
    }
    val deleteTag = if (event.kind == DateEventKind.EXPIRY) {
        "swipe_delete_dates_exp_${asset.id}"
    } else {
        "swipe_delete_dates_war_${asset.id}"
    }
    val typeBg = if (event.kind == DateEventKind.EXPIRY) {
        MaterialTheme.colorScheme.surfaceVariant
    } else {
        warrantyMarkerColor.copy(alpha = 0.16f)
    }
    val typeFg = if (event.kind == DateEventKind.EXPIRY) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        warrantyMarkerColor
    }
    val typeLabel = stringResource(
        if (event.kind == DateEventKind.EXPIRY) R.string.dates_event_expiry_badge else R.string.dates_event_warranty_badge
    )

    SwipeToRevealDeleteContainer(
        itemId = asset.id,
        itemName = asset.name,
        isRevealed = revealedSwipeKey == swipeKey,
        onRevealChange = { revealed -> onSwipeRevealChange(swipeKey, revealed) },
        onDeleteClick = { onRequestDeleteAsset(asset.id) },
        deleteButtonTestTag = deleteTag
    ) {
        Surface(
            onClick = { onAssetClick(asset.id) },
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(cardTag)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = asset.name,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Surface(
                            shape = RoundedCornerShape(5.dp),
                            color = typeBg
                        ) {
                            Text(
                                text = typeLabel,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = typeFg,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                    Text(
                        text = stringResource(
                            R.string.dates_event_row_subtitle,
                            localizedCategoryLabel(asset.category),
                            KeepwiseFormatters.formatEpochDay(event.eventDate.toEpochDay())
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (event.kind == DateEventKind.EXPIRY && asset.expiryDateEpochDay != null) {
                    ExpiryStatusBadge(
                        expiryDateEpochDay = asset.expiryDateEpochDay,
                        statusProjection = event.statusProjection
                    )
                } else if (event.kind == DateEventKind.WARRANTY && asset.warrantyExpiryMillis != null) {
                    WarrantyStatusBadge(
                        warrantyExpiryMillis = asset.warrantyExpiryMillis,
                        expiringThresholdDays = expiringThresholdDays,
                        statusProjection = event.statusProjection
                    )
                }
            }
        }
    }
}

@Composable
private fun DeleteAllExpiredConfirmationDialog(
    expiredCount: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val destructive = LocalKeepwiseColors.current.destructive
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("delete_all_expired_dialog"),
        icon = {
            Icon(
                imageVector = KeepwiseIcons.Delete,
                contentDescription = null,
                tint = destructive,
                modifier = Modifier.size(KeepwiseIconSizes.Leading)
            )
        },
        title = { Text(stringResource(R.string.dialog_delete_expired_title)) },
        text = { Text(stringResource(R.string.dialog_delete_expired_body, expiredCount)) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = expiredCount > 0,
                colors = ButtonDefaults.buttonColors(
                    containerColor = destructive,
                    contentColor = Color.White
                ),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.testTag("confirm_delete_all_expired_button")
            ) {
                Text(stringResource(R.string.dialog_delete_confirm))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("cancel_delete_all_expired_button")
            ) {
                Text(stringResource(R.string.dialog_cancel))
            }
        }
    )
}

@Composable
private fun SummaryMetricItem(
    label: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .heightIn(min = 48.dp)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            color = valueColor,
            maxLines = 1
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Maintains a flat 2-level primary-tab stack with [DashboardTab.OVERVIEW] always anchored at root:
 * `[OVERVIEW]` when Overview is active, or `[OVERVIEW, activeTab]` for Items/Dates/More.
 * Switching between non-Overview main tabs never builds historical back-stack replay.
 */
internal fun applyDashboardTabSelection(
    history: MutableList<DashboardTab>,
    targetTab: DashboardTab
) {
    if (targetTab == DashboardTab.OVERVIEW) {
        if (history.size != 1 || history.firstOrNull() != DashboardTab.OVERVIEW) {
            history.clear()
            history.add(DashboardTab.OVERVIEW)
        }
        return
    }
    if (history.size != 2 || history.firstOrNull() != DashboardTab.OVERVIEW || history.lastOrNull() != targetTab) {
        history.clear()
        history.add(DashboardTab.OVERVIEW)
        history.add(targetTab)
    }
}

/**
 * Returns from any non-Overview tab directly to [DashboardTab.OVERVIEW].
 */
internal fun popNonOverviewDashboardTab(history: MutableList<DashboardTab>): DashboardTab {
    history.clear()
    history.add(DashboardTab.OVERVIEW)
    return DashboardTab.OVERVIEW
}
