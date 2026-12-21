package com.example.ui.notifications

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.prefs.KeepwisePreferences
import com.example.data.prefs.KeepwiseSettingsState
import com.example.data.repository.AssetRepository
import com.example.worker.expiry.ExpiryAlertScheduler
import com.example.worker.expiry.ExpiryNotificationHelper
import com.example.worker.warranty.WarrantyAlertScheduler
import com.example.worker.warranty.WarrantyNotificationHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class NotificationsUiState(
    val settings: KeepwiseSettingsState = KeepwiseSettingsState(),
    val isAppNotificationPermissionGranted: Boolean = true,
    val isExpiryChannelEnabled: Boolean = true,
    val isWarrantyChannelEnabled: Boolean = true,
    val feedbackMessage: String? = null
)

private data class SystemNotificationStatus(
    val permissionGranted: Boolean = true,
    val expiryChannelEnabled: Boolean = true,
    val warrantyChannelEnabled: Boolean = true
)

class NotificationsViewModel(
    private val preferences: KeepwisePreferences,
    private val repository: AssetRepository,
    private val expiryScheduler: ExpiryAlertScheduler,
    private val warrantyScheduler: WarrantyAlertScheduler
) : ViewModel() {

    private val systemStatus = MutableStateFlow(SystemNotificationStatus())
    private val feedback = MutableStateFlow<String?>(null)

    val uiState: StateFlow<NotificationsUiState> = combine(
        preferences.settingsFlow,
        systemStatus,
        feedback
    ) { settings, sys, fb ->
        NotificationsUiState(
            settings = settings,
            isAppNotificationPermissionGranted = sys.permissionGranted,
            isExpiryChannelEnabled = sys.expiryChannelEnabled,
            isWarrantyChannelEnabled = sys.warrantyChannelEnabled,
            feedbackMessage = fb
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = NotificationsUiState()
    )

    fun refreshSystemStatus(context: Context) {
        val perm = ExpiryNotificationHelper.hasNotificationPermission(context)
        val expChan = ExpiryNotificationHelper.isChannelEnabled(context)
        val warChan = WarrantyNotificationHelper.isChannelEnabled(context)
        systemStatus.value = SystemNotificationStatus(
            permissionGranted = perm,
            expiryChannelEnabled = expChan,
            warrantyChannelEnabled = warChan
        )
    }

    fun setExpiryAlertsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setExpiryAlertsEnabled(enabled)
            val settings = preferences.getSnapshot()
            val assets = repository.getAllAssetsSnapshot()
            if (enabled) {
                expiryScheduler.scheduleRemindersForAllAssets(assets, settings)
                feedback.value = "Product expiry reminders enabled."
            } else {
                expiryScheduler.cancelAllExpiryReminders()
                feedback.value = "Product expiry reminders paused."
            }
        }
    }

    fun setExpiryStageEnabled(days: Long, enabled: Boolean) {
        viewModelScope.launch {
            preferences.setExpiryStageEnabled(days, enabled)
            val settings = preferences.getSnapshot()
            if (settings.expiryAlertsEnabled) {
                val assets = repository.getAllAssetsSnapshot()
                expiryScheduler.scheduleRemindersForAllAssets(assets, settings)
            }
        }
    }

    fun setWarrantyAlertsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setWarrantyAlertsEnabled(enabled)
            val settings = preferences.getSnapshot()
            val assets = repository.getAllAssetsSnapshot()
            if (enabled) {
                warrantyScheduler.scheduleRemindersForAllAssets(assets, settings)
                feedback.value = "Warranty reminders enabled."
            } else {
                warrantyScheduler.cancelAllWarrantyReminders()
                feedback.value = "Warranty reminders paused."
            }
        }
    }

    fun setWarrantyStageEnabled(days: Long, enabled: Boolean) {
        viewModelScope.launch {
            preferences.setWarrantyStageEnabled(days, enabled)
            val settings = preferences.getSnapshot()
            if (settings.warrantyAlertsEnabled) {
                val assets = repository.getAllAssetsSnapshot()
                warrantyScheduler.scheduleRemindersForAllAssets(assets, settings)
            }
        }
    }

    fun clearFeedback() {
        feedback.value = null
    }

    companion object {
        fun factory(
            preferences: KeepwisePreferences,
            repository: AssetRepository,
            expiryScheduler: ExpiryAlertScheduler,
            warrantyScheduler: WarrantyAlertScheduler
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return NotificationsViewModel(
                    preferences = preferences,
                    repository = repository,
                    expiryScheduler = expiryScheduler,
                    warrantyScheduler = warrantyScheduler
                ) as T
            }
        }
    }
}
