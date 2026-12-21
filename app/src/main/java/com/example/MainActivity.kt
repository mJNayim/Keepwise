package com.example

import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.backup.CloudBackupLocalStateStore
import com.example.data.prefs.KeepwiseSettingsState
import com.example.ui.navigation.KeepwiseNavDisplay
import com.example.ui.onboarding.KeepwiseAppIconVisual
import com.example.ui.onboarding.WelcomeEntryScreen
import com.example.ui.theme.KeepwiseTheme
import com.example.util.AppLocaleManager
import com.example.worker.backup.BackupReminderNotificationHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class SafeStartupOutcome(
    val reconciliationSucceeded: Boolean,
    val reconciliationError: Throwable? = null,
    val schedulingSucceeded: Boolean,
    val schedulingError: Throwable? = null
)

internal suspend fun executeSafeAppStartup(
    reconcile: suspend () -> Unit,
    initializeScheduling: suspend () -> Unit,
    onReconciliationFailure: (Throwable) -> Unit = {},
    onSchedulingFailure: (Throwable) -> Unit = {}
): SafeStartupOutcome {
    var recError: Throwable? = null
    try {
        reconcile()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        recError = t
        onReconciliationFailure(t)
    }

    var schedError: Throwable? = null
    try {
        initializeScheduling()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        schedError = t
        onSchedulingFailure(t)
    }

    return SafeStartupOutcome(
        reconciliationSucceeded = recError == null,
        reconciliationError = recError,
        schedulingSucceeded = schedError == null,
        schedulingError = schedError
    )
}

class MainActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocaleManager.wrapContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as KeepwiseApplication
        val appContainer = app.container
        val openBackupRestoreOnLaunch = intent?.getBooleanExtra(
            BackupReminderNotificationHelper.EXTRA_OPEN_BACKUP_RESTORE,
            false
        ) == true
        setContent {
            val scope = rememberCoroutineScope()
            val settings by appContainer.preferences.settingsFlow.collectAsStateWithLifecycle(
                initialValue = KeepwiseSettingsState()
            )
            var startupReady by remember {
                mutableStateOf(false)
            }
            var showWelcomeEntry by remember { mutableStateOf(false) }
            var launchIntoRestore by remember { mutableStateOf(openBackupRestoreOnLaunch) }

            LaunchedEffect(appContainer) {
                if (!startupReady) {
                    executeSafeAppStartup(
                        reconcile = {
                            withContext(Dispatchers.IO) {
                                appContainer.cloudBackupManager.reconcileOnStartup(appContainer.repository)
                            }
                        },
                        initializeScheduling = {
                            withContext(Dispatchers.IO) {
                                app.ensureBackgroundSchedulingInitialized()
                                appContainer.driveBackupRepository.ensureAutoBackupScheduled()
                                val prefSnap = appContainer.preferences.getSnapshot()
                                val hasExistingData = prefSnap.hasCompletedOnboarding ||
                                    openBackupRestoreOnLaunch ||
                                    appContainer.repository.getAllAssetsSnapshot().isNotEmpty() ||
                                    appContainer.driveBackupRepository.getSnapshot().let { drive ->
                                        !drive.connectedEmail.isNullOrBlank() || drive.lastBackupMillis != null
                                    }
                                if (hasExistingData && !prefSnap.hasCompletedOnboarding) {
                                    appContainer.preferences.setHasCompletedOnboarding(true)
                                }
                                AppLocaleManager.syncPreferenceOnStartup(applicationContext, appContainer.preferences)
                                showWelcomeEntry = !hasExistingData
                            }
                        },
                        onReconciliationFailure = { error ->
                            Log.e(STARTUP_LOG_TAG, "Cloud backup startup reconciliation failed", error)
                            runCatching {
                                CloudBackupLocalStateStore(applicationContext).recordStartupReconciliationOutcome(
                                    error.message?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName
                                )
                            }
                        },
                        onSchedulingFailure = { error ->
                            Log.e(STARTUP_LOG_TAG, "Background scheduling initialization failed", error)
                        }
                    )
                    startupReady = true
                }
            }

            KeepwiseTheme(
                themeMode = settings.theme,
                useDynamicColor = settings.useDynamicColor
            ) {
                when {
                    !startupReady -> {
                        Surface(
                            color = MaterialTheme.colorScheme.background,
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("startup_splash_screen")
                        ) {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center
                            ) {
                                KeepwiseAppIconVisual(size = 96.dp)
                            }
                        }
                    }
                    showWelcomeEntry -> {
                        WelcomeEntryScreen(
                            onRestoreBackupClick = {
                                launchIntoRestore = true
                                showWelcomeEntry = false
                                scope.launch(Dispatchers.IO) {
                                    appContainer.preferences.setHasCompletedOnboarding(true)
                                }
                            },
                            onContinueClick = {
                                launchIntoRestore = false
                                showWelcomeEntry = false
                                scope.launch(Dispatchers.IO) {
                                    appContainer.preferences.setHasCompletedOnboarding(true)
                                }
                            }
                        )
                    }
                    else -> {
                        KeepwiseNavDisplay(
                            container = appContainer,
                            openBackupRestoreOnLaunch = launchIntoRestore
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (com.example.worker.expiry.ExpiryNotificationHelper.hasNotificationPermission(this)) {
            com.example.worker.expiry.ExpiryAlertScheduler.enqueueReconciliation(this)
        }
    }

    companion object {
        private const val STARTUP_LOG_TAG = "KeepwiseStartup"
    }
}
