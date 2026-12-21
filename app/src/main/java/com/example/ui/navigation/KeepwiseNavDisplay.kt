package com.example.ui.navigation

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.example.KeepwiseAppContainer
import com.example.R
import com.example.ui.dashboard.DashboardScreen
import com.example.ui.dashboard.DashboardTab
import com.example.ui.dashboard.DashboardViewModel
import com.example.ui.detail.ItemDetailScreen
import com.example.ui.detail.ItemDetailViewModel
import com.example.ui.documents.DocumentsScreen
import com.example.ui.itemform.AddEditItemScreen
import com.example.ui.itemform.ItemFormViewModel
import com.example.ui.notifications.NotificationsScreen
import com.example.ui.notifications.NotificationsViewModel
import com.example.ui.settings.BackupRestoreScreen
import com.example.ui.settings.SettingsScreen
import com.example.ui.settings.SettingsViewModel
import com.example.ui.updates.UpdateScreen
import com.example.ui.updates.UpdateViewModel
import com.example.util.AppLocaleManager

private fun DashboardTab.toRoute(): KeepwiseRoute = when (this) {
    DashboardTab.OVERVIEW -> KeepwiseRoute.Overview
    DashboardTab.ITEMS -> KeepwiseRoute.Items
    DashboardTab.DATES -> KeepwiseRoute.Dates
    DashboardTab.MORE -> KeepwiseRoute.More
}

private fun NavDestination?.isPrimaryTab(): Boolean =
    this?.hasRoute<KeepwiseRoute.Overview>() == true ||
        this?.hasRoute<KeepwiseRoute.Items>() == true ||
        this?.hasRoute<KeepwiseRoute.Dates>() == true ||
        this?.hasRoute<KeepwiseRoute.More>() == true

@Composable
fun KeepwiseNavDisplay(
    container: KeepwiseAppContainer,
    navController: NavHostController = rememberNavController(),
    openBackupRestoreOnLaunch: Boolean = false
) {
    // Shared across Overview, Items, Dates, More, and Documents so searches/filters stay intact
    // across tab switches and child subsection navigation.
    val dashboardViewModel: DashboardViewModel = viewModel(
        factory = DashboardViewModel.factory(
            repository = container.repository,
            preferences = container.preferences
        )
    )
    var dashboardSnackbarMessage by rememberSaveable { mutableStateOf<String?>(null) }

    fun navigateSingleTop(route: KeepwiseRoute) {
        navController.navigate(route) {
            launchSingleTop = true
        }
    }

    LaunchedEffect(openBackupRestoreOnLaunch) {
        if (openBackupRestoreOnLaunch) {
            navigateSingleTop(KeepwiseRoute.BackupRestore)
        }
    }

    fun selectPrimaryTab(tab: DashboardTab) {
        when (tab) {
            DashboardTab.OVERVIEW -> {
                navController.popBackStack<KeepwiseRoute.Overview>(inclusive = false)
            }
            DashboardTab.ITEMS,
            DashboardTab.DATES,
            DashboardTab.MORE -> {
                val targetRoute = tab.toRoute()
                val currentDest = navController.currentBackStackEntry?.destination
                if (currentDest?.hasRoute(targetRoute::class) == true) return
                navController.navigate(targetRoute) {
                    popUpTo<KeepwiseRoute.Overview> {
                        inclusive = false
                        saveState = true
                    }
                    launchSingleTop = true
                    restoreState = true
                }
            }
        }
    }

    // Pop only if the triggering child destination is still on top, preventing rapid double-taps
    // on top-bar Back buttons from popping the parent screen underneath during exit transitions.
    fun popDestination(entry: NavBackStackEntry) {
        if (navController.currentBackStackEntry?.id == entry.id &&
            navController.previousBackStackEntry != null
        ) {
            navController.popBackStack()
        }
    }

    @Composable
    fun PrimaryTabDestination(tab: DashboardTab) {
        DashboardScreen(
            viewModel = dashboardViewModel,
            selectedTab = tab,
            onTabSelected = ::selectPrimaryTab,
            snackbarMessage = dashboardSnackbarMessage,
            onClearSnackbarMessage = { dashboardSnackbarMessage = null },
            onAddAssetClick = { navigateSingleTop(KeepwiseRoute.AddItem) },
            onAssetClick = { assetId -> navigateSingleTop(KeepwiseRoute.ItemDetail(assetId)) },
            onSettingsClick = { navigateSingleTop(KeepwiseRoute.Settings) },
            onNotificationsClick = { navigateSingleTop(KeepwiseRoute.Notifications) },
            onDocumentsClick = { navigateSingleTop(KeepwiseRoute.Documents) },
            onBackupClick = { navigateSingleTop(KeepwiseRoute.BackupRestore) },
            onImportClick = { navigateSingleTop(KeepwiseRoute.BackupRestore) },
            onBackupRestoreClick = { navigateSingleTop(KeepwiseRoute.BackupRestore) },
            onUpdatesClick = { navigateSingleTop(KeepwiseRoute.Updates) },
            backupProgressFlow = container.driveBackupRepository.backupProgressFlow
        )
    }

    val animDuration = 240
    NavHost(
        navController = navController,
        startDestination = KeepwiseRoute.Overview,
        enterTransition = {
            if (initialState.destination.isPrimaryTab() && targetState.destination.isPrimaryTab()) {
                fadeIn(animationSpec = tween(110))
            } else {
                slideIntoContainer(
                    towards = AnimatedContentTransitionScope.SlideDirection.Start,
                    animationSpec = tween(animDuration)
                ) + fadeIn(animationSpec = tween((animDuration * 0.8f).toInt()))
            }
        },
        exitTransition = {
            if (initialState.destination.isPrimaryTab() && targetState.destination.isPrimaryTab()) {
                fadeOut(animationSpec = tween(90))
            } else {
                fadeOut(animationSpec = tween((animDuration * 0.75f).toInt()))
            }
        },
        popEnterTransition = {
            if (initialState.destination.isPrimaryTab() && targetState.destination.isPrimaryTab()) {
                fadeIn(animationSpec = tween(110))
            } else {
                fadeIn(animationSpec = tween((animDuration * 0.8f).toInt()))
            }
        },
        popExitTransition = {
            if (initialState.destination.isPrimaryTab() && targetState.destination.isPrimaryTab()) {
                fadeOut(animationSpec = tween(90))
            } else {
                slideOutOfContainer(
                    towards = AnimatedContentTransitionScope.SlideDirection.End,
                    animationSpec = tween(animDuration)
                ) + fadeOut(animationSpec = tween((animDuration * 0.75f).toInt()))
            }
        }
    ) {
        composable<KeepwiseRoute.Overview> {
            PrimaryTabDestination(DashboardTab.OVERVIEW)
        }

        composable<KeepwiseRoute.Items> {
            PrimaryTabDestination(DashboardTab.ITEMS)
        }

        composable<KeepwiseRoute.Dates> {
            PrimaryTabDestination(DashboardTab.DATES)
        }

        composable<KeepwiseRoute.More> {
            PrimaryTabDestination(DashboardTab.MORE)
        }

        composable<KeepwiseRoute.Notifications> { backStackEntry ->
            val viewModel: NotificationsViewModel = viewModel(
                factory = NotificationsViewModel.factory(
                    preferences = container.preferences,
                    repository = container.repository,
                    expiryScheduler = container.expiryScheduler,
                    warrantyScheduler = container.warrantyScheduler
                )
            )
            NotificationsScreen(
                viewModel = viewModel,
                onNavigateBack = { popDestination(backStackEntry) }
            )
        }

        composable<KeepwiseRoute.Documents> { backStackEntry ->
            DocumentsScreen(
                viewModel = dashboardViewModel,
                onNavigateBack = { popDestination(backStackEntry) },
                onItemClick = { assetId -> navigateSingleTop(KeepwiseRoute.ItemDetail(assetId)) },
                fileManager = container.fileManager
            )
        }

        composable<KeepwiseRoute.AddItem> { backStackEntry ->
            val viewModel: ItemFormViewModel = viewModel(
                factory = ItemFormViewModel.factory(
                    repository = container.repository,
                    editingAssetId = null,
                    fileManager = container.fileManager,
                    preferences = container.preferences,
                    saveFailureMessage = AppLocaleManager.localizedContext(container.applicationContext)
                        .getString(R.string.item_save_with_attachments_failed)
                )
            )
            AddEditItemScreen(
                viewModel = viewModel,
                onNavigateBack = { popDestination(backStackEntry) },
                onSaved = { _ ->
                    if (navController.currentBackStackEntry?.id == backStackEntry.id) {
                        dashboardSnackbarMessage = AppLocaleManager.localizedContext(container.applicationContext)
                            .getString(R.string.item_added_successfully)
                        selectPrimaryTab(DashboardTab.ITEMS)
                    }
                }
            )
        }

        composable<KeepwiseRoute.EditItem> { backStackEntry ->
            val route = backStackEntry.toRoute<KeepwiseRoute.EditItem>()
            val viewModel: ItemFormViewModel = viewModel(
                factory = ItemFormViewModel.factory(
                    repository = container.repository,
                    editingAssetId = route.assetId,
                    fileManager = container.fileManager,
                    preferences = container.preferences,
                    saveFailureMessage = AppLocaleManager.localizedContext(container.applicationContext)
                        .getString(R.string.item_save_with_attachments_failed)
                )
            )
            AddEditItemScreen(
                viewModel = viewModel,
                onNavigateBack = { popDestination(backStackEntry) },
                onSaved = { popDestination(backStackEntry) }
            )
        }

        composable<KeepwiseRoute.ItemDetail> { backStackEntry ->
            val route = backStackEntry.toRoute<KeepwiseRoute.ItemDetail>()
            val viewModel: ItemDetailViewModel = viewModel(
                factory = ItemDetailViewModel.factory(
                    assetId = route.assetId,
                    repository = container.repository,
                    fileManager = container.fileManager,
                    preferences = container.preferences
                )
            )
            ItemDetailScreen(
                viewModel = viewModel,
                onNavigateBack = { popDestination(backStackEntry) },
                onEditAssetClick = { id -> navigateSingleTop(KeepwiseRoute.EditItem(id)) }
            )
        }

        composable<KeepwiseRoute.BackupRestore> { backStackEntry ->
            val viewModel: SettingsViewModel = viewModel(
                factory = SettingsViewModel.factory(
                    repository = container.repository,
                    preferences = container.preferences,
                    backupManager = container.backupManager,
                    warrantyScheduler = container.warrantyScheduler,
                    cryptoKeyManager = container.cryptoKeyManager,
                    backupReminderScheduler = container.backupReminderScheduler,
                    cloudBackupManager = container.cloudBackupManager,
                    driveBackupRepository = container.driveBackupRepository,
                    appContext = container.applicationContext
                )
            )
            BackupRestoreScreen(
                viewModel = viewModel,
                onNavigateBack = { popDestination(backStackEntry) }
            )
        }

        composable<KeepwiseRoute.Settings> { backStackEntry ->
            val viewModel: SettingsViewModel = viewModel(
                factory = SettingsViewModel.factory(
                    repository = container.repository,
                    preferences = container.preferences,
                    backupManager = container.backupManager,
                    warrantyScheduler = container.warrantyScheduler,
                    cryptoKeyManager = container.cryptoKeyManager,
                    appContext = container.applicationContext
                )
            )
            SettingsScreen(
                viewModel = viewModel,
                onNavigateBack = { popDestination(backStackEntry) },
                onNotificationsClick = { navigateSingleTop(KeepwiseRoute.Notifications) }
            )
        }

        composable<KeepwiseRoute.Updates> { backStackEntry ->
            val viewModel: UpdateViewModel = viewModel(
                factory = UpdateViewModel.factory(container.updateRepository)
            )
            UpdateScreen(
                viewModel = viewModel,
                onNavigateBack = { popDestination(backStackEntry) }
            )
        }
    }
}
