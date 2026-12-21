package com.example.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.data.backup.PortableSettingsSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

// Retained DataStore filename to preserve user preferences across upgrades
private val Context.keepwiseDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "home_vault_preferences"
)

@Serializable
data class DriveBackupHistoryEntry(
    val exportedAtMillis: Long,
    val fileName: String,
    val itemCount: Int,
    val sizeBytes: Long
)

enum class BackupReminderFrequency(val label: String) {
    OFF("Off"),
    WEEKLY("Weekly"),
    MONTHLY("Monthly");

    companion object {
        fun fromStored(value: String?): BackupReminderFrequency =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: OFF
    }
}

data class KeepwiseSettingsState(
    // Expiry notification system
    val expiryAlertsEnabled: Boolean = true,
    val expiryStage30Days: Boolean = true,
    val expiryStage14Days: Boolean = true,
    val expiryStage7Days: Boolean = true,
    val expiryStage3Days: Boolean = true,
    val expiryStage0Day: Boolean = true,

    // Warranty notification system (explicit opt-in for existing installs)
    val warrantyAlertsEnabled: Boolean = false,
    val warrantyStage30Days: Boolean = true,
    val warrantyStage14Days: Boolean = true,
    val warrantyStage7Days: Boolean = true,

    // Deprecated 1-day fields preserved for backwards binary compatibility
    @Deprecated("Replaced with 14-day stage in v1.4")
    val expiryStage1Day: Boolean = false,
    @Deprecated("Replaced with 14-day stage in v1.4")
    val warrantyStage1Day: Boolean = false,

    // General & Appearance Settings
    val theme: String = "SYSTEM", // "DARK", "LIGHT", "SYSTEM", "AMOLED"
    val useDynamicColor: Boolean = true,
    val dateFormat: String = "dd/MM/yyyy",
    val defaultCurrency: String = "BDT",
    val language: String = "English (US)",
    val hasSeenNotificationIntro: Boolean = false,
    val hasCompletedOnboarding: Boolean = false,

    // Legacy fields preserved for backward compatibility
    val alertsEnabled: Boolean = false,
    val alertLeadDays: Int = 30,
    val lastWarrantyCheckMillis: Long? = null,
    val lastBackupMillis: Long? = null,

    // Google Drive SAF inventory-only backup metadata (stored strictly on device)
    val lastDriveInventoryBackupMillis: Long? = null,
    val driveBackupHistory: List<DriveBackupHistoryEntry> = emptyList(),
    val backupReminderFrequency: BackupReminderFrequency = BackupReminderFrequency.OFF,
    // Device-local update check timestamp (never synced via portable backups)
    val lastUpdateCheckMillis: Long? = null
)

class KeepwisePreferences(private val context: Context) {

    @Volatile
    private var beforePortableSettingsChangedListener: (() -> Unit)? = null

    @Volatile
    private var portableSettingsChangedListener: (suspend () -> Unit)? = null

    @Volatile
    private var portableMutationCoordinator: (suspend (suspend () -> Unit) -> Unit)? = null

    fun setOnBeforePortableSettingsChangedListener(listener: (() -> Unit)?) {
        beforePortableSettingsChangedListener = listener
    }

    fun setOnPortableSettingsChangedListener(listener: (suspend () -> Unit)?) {
        portableSettingsChangedListener = listener
    }

    fun setPortableMutationCoordinator(coordinator: (suspend (suspend () -> Unit) -> Unit)?) {
        portableMutationCoordinator = coordinator
    }

    private fun notifyBeforePortableSettingsChanged() {
        beforePortableSettingsChangedListener?.invoke()
    }

    private suspend fun notifyPortableSettingsChanged() {
        portableSettingsChangedListener?.invoke()
    }

    private suspend fun editPortableSetting(transform: (MutablePreferences) -> Unit) {
        val action: suspend () -> Unit = {
            notifyBeforePortableSettingsChanged()
            withContext(Dispatchers.IO) {
                context.keepwiseDataStore.edit { transform(it) }
            }
            notifyPortableSettingsChanged()
        }
        val coordinator = portableMutationCoordinator
        if (coordinator != null) {
            coordinator(action)
        } else {
            action()
        }
    }

    val settingsFlow: Flow<KeepwiseSettingsState> = context.keepwiseDataStore.data.map { prefs ->
        val isInitialized = prefs[KEY_INITIALIZED_NOTIFICATIONS] ?: false
        val isExistingInstall = prefs.contains(KEY_LAST_BACKUP) ||
            prefs.contains(KEY_LAST_WARRANTY_CHECK) ||
            prefs.contains(KEY_ALERTS_ENABLED) ||
            prefs.contains(KEY_EXPIRY_STAGE_7D) ||
            prefs.contains(KEY_HAS_SEEN_NOTIFICATION_INTRO) ||
            prefs.contains(KEY_THEME) ||
            prefs.contains(KEY_DEFAULT_CURRENCY) ||
            prefs.contains(KEY_DATE_FORMAT) ||
            prefs.contains(KEY_DRIVE_BACKUP_HISTORY_JSON) ||
            isInitialized

        val defaultOnboardingCompleted = if (isExistingInstall) true else (prefs[KEY_HAS_COMPLETED_ONBOARDING] ?: false)

        val defaultExpiryStage30Days = if (prefs.contains(KEY_EXPIRY_STAGE_30D)) {
            prefs[KEY_EXPIRY_STAGE_30D] ?: true
        } else if (isExistingInstall) {
            false
        } else {
            true
        }

        val defaultWarrantyEnabled = if (isInitialized) {
            prefs[KEY_WARRANTY_ALERTS_ENABLED] ?: false
        } else if (isExistingInstall) {
            false
        } else {
            true
        }

        val defaultExpiryEnabled = if (isInitialized) {
            prefs[KEY_EXPIRY_ALERTS_ENABLED] ?: true
        } else {
            prefs[KEY_EXPIRY_ALERTS_ENABLED] ?: true
        }

        val warrantyEnabled = prefs[KEY_WARRANTY_ALERTS_ENABLED] ?: defaultWarrantyEnabled
        val expiryEnabled = prefs[KEY_EXPIRY_ALERTS_ENABLED] ?: defaultExpiryEnabled

        val defaultIntroSeen = if (isExistingInstall) true else (prefs[KEY_HAS_SEEN_NOTIFICATION_INTRO] ?: false)

        val expiry14Days = if (prefs.contains(KEY_EXPIRY_STAGE_14D)) {
            prefs[KEY_EXPIRY_STAGE_14D] ?: true
        } else if (prefs.contains(KEY_EXPIRY_STAGE_1D)) {
            prefs[KEY_EXPIRY_STAGE_1D] ?: true
        } else {
            true
        }

        val warranty14Days = if (prefs.contains(KEY_WARRANTY_STAGE_14D)) {
            prefs[KEY_WARRANTY_STAGE_14D] ?: true
        } else if (prefs.contains(KEY_WARRANTY_STAGE_1D)) {
            prefs[KEY_WARRANTY_STAGE_1D] ?: true
        } else {
            true
        }

        KeepwiseSettingsState(
            expiryAlertsEnabled = expiryEnabled,
            expiryStage30Days = prefs[KEY_EXPIRY_STAGE_30D] ?: defaultExpiryStage30Days,
            expiryStage14Days = expiry14Days,
            expiryStage7Days = prefs[KEY_EXPIRY_STAGE_7D] ?: true,
            expiryStage3Days = prefs[KEY_EXPIRY_STAGE_3D] ?: true,
            expiryStage1Day = prefs[KEY_EXPIRY_STAGE_1D] ?: false,
            expiryStage0Day = prefs[KEY_EXPIRY_STAGE_0D] ?: true,
            warrantyAlertsEnabled = warrantyEnabled,
            warrantyStage30Days = prefs[KEY_WARRANTY_STAGE_30D] ?: true,
            warrantyStage14Days = warranty14Days,
            warrantyStage7Days = prefs[KEY_WARRANTY_STAGE_7D] ?: true,
            warrantyStage1Day = prefs[KEY_WARRANTY_STAGE_1D] ?: false,
            theme = prefs[KEY_THEME] ?: "SYSTEM",
            useDynamicColor = prefs[KEY_USE_DYNAMIC_COLOR] ?: true,
            dateFormat = prefs[KEY_DATE_FORMAT] ?: "dd/MM/yyyy",
            defaultCurrency = prefs[KEY_DEFAULT_CURRENCY] ?: "BDT",
            language = prefs[KEY_LANGUAGE] ?: "English (US)",
            hasSeenNotificationIntro = prefs[KEY_HAS_SEEN_NOTIFICATION_INTRO] ?: defaultIntroSeen,
            hasCompletedOnboarding = prefs[KEY_HAS_COMPLETED_ONBOARDING] ?: defaultOnboardingCompleted,
            alertsEnabled = warrantyEnabled,
            alertLeadDays = prefs[KEY_ALERT_LEAD_DAYS] ?: 30,
            lastWarrantyCheckMillis = prefs[KEY_LAST_WARRANTY_CHECK],
            lastBackupMillis = prefs[KEY_LAST_BACKUP],
            lastDriveInventoryBackupMillis = prefs[KEY_LAST_DRIVE_INVENTORY_BACKUP],
            driveBackupHistory = decodeHistory(prefs[KEY_DRIVE_BACKUP_HISTORY_JSON]),
            backupReminderFrequency = BackupReminderFrequency.fromStored(
                prefs[KEY_BACKUP_REMINDER_FREQUENCY]
            ),
            lastUpdateCheckMillis = prefs[KEY_LAST_UPDATE_CHECK]
        )
    }

    suspend fun getSnapshot(): KeepwiseSettingsState = settingsFlow.first()

    suspend fun setExpiryAlertsEnabled(enabled: Boolean) {
        editPortableSetting {
            it[KEY_INITIALIZED_NOTIFICATIONS] = true
            it[KEY_EXPIRY_ALERTS_ENABLED] = enabled
        }
    }

    suspend fun setExpiryStageEnabled(stageDays: Long, enabled: Boolean) {
        editPortableSetting {
            it[KEY_INITIALIZED_NOTIFICATIONS] = true
            when (stageDays) {
                30L -> it[KEY_EXPIRY_STAGE_30D] = enabled
                14L -> it[KEY_EXPIRY_STAGE_14D] = enabled
                7L -> it[KEY_EXPIRY_STAGE_7D] = enabled
                3L -> it[KEY_EXPIRY_STAGE_3D] = enabled
                1L -> it[KEY_EXPIRY_STAGE_1D] = enabled
                0L -> it[KEY_EXPIRY_STAGE_0D] = enabled
            }
        }
    }

    suspend fun setWarrantyAlertsEnabled(enabled: Boolean) {
        editPortableSetting {
            it[KEY_INITIALIZED_NOTIFICATIONS] = true
            it[KEY_WARRANTY_ALERTS_ENABLED] = enabled
            it[KEY_ALERTS_ENABLED] = enabled
        }
    }

    suspend fun setWarrantyStageEnabled(stageDays: Long, enabled: Boolean) {
        editPortableSetting {
            it[KEY_INITIALIZED_NOTIFICATIONS] = true
            when (stageDays) {
                30L -> it[KEY_WARRANTY_STAGE_30D] = enabled
                14L -> it[KEY_WARRANTY_STAGE_14D] = enabled
                7L -> it[KEY_WARRANTY_STAGE_7D] = enabled
                1L -> it[KEY_WARRANTY_STAGE_1D] = enabled
            }
        }
    }

    suspend fun setAlertsEnabled(enabled: Boolean) {
        setWarrantyAlertsEnabled(enabled)
    }

    suspend fun setAlertLeadDays(days: Int) {
        val clamped = days.coerceIn(1, 365)
        editPortableSetting { it[KEY_ALERT_LEAD_DAYS] = clamped }
    }

    suspend fun setTheme(theme: String) {
        editPortableSetting { it[KEY_THEME] = theme }
    }

    suspend fun setUseDynamicColor(enabled: Boolean) {
        editPortableSetting { it[KEY_USE_DYNAMIC_COLOR] = enabled }
    }

    suspend fun setDateFormat(format: String) {
        editPortableSetting { it[KEY_DATE_FORMAT] = format }
    }

    suspend fun setDefaultCurrency(currency: String) {
        editPortableSetting { it[KEY_DEFAULT_CURRENCY] = currency }
    }

    suspend fun setLanguage(language: String) {
        editPortableSetting { it[KEY_LANGUAGE] = language }
    }

    /**
     * Applies restored portable preferences without re-triggering cloud backup sync
     * and without modifying device-local history or notification intro flags.
     */
    suspend fun applyPortableSettings(snapshot: PortableSettingsSnapshot) {
        withContext(Dispatchers.IO) {
            context.keepwiseDataStore.edit { prefs ->
                prefs[KEY_INITIALIZED_NOTIFICATIONS] = true
                prefs[KEY_EXPIRY_ALERTS_ENABLED] = snapshot.expiryAlertsEnabled
                prefs[KEY_EXPIRY_STAGE_30D] = snapshot.expiryStage30Days
                prefs[KEY_EXPIRY_STAGE_14D] = snapshot.expiryStage14Days
                prefs[KEY_EXPIRY_STAGE_7D] = snapshot.expiryStage7Days
                prefs[KEY_EXPIRY_STAGE_3D] = snapshot.expiryStage3Days
                prefs[KEY_EXPIRY_STAGE_0D] = snapshot.expiryStage0Day
                prefs[KEY_WARRANTY_ALERTS_ENABLED] = snapshot.warrantyAlertsEnabled
                prefs[KEY_ALERTS_ENABLED] = snapshot.warrantyAlertsEnabled
                prefs[KEY_WARRANTY_STAGE_30D] = snapshot.warrantyStage30Days
                prefs[KEY_WARRANTY_STAGE_14D] = snapshot.warrantyStage14Days
                prefs[KEY_WARRANTY_STAGE_7D] = snapshot.warrantyStage7Days
                prefs[KEY_THEME] = snapshot.theme
                prefs[KEY_USE_DYNAMIC_COLOR] = snapshot.useDynamicColor
                prefs[KEY_DATE_FORMAT] = snapshot.dateFormat
                prefs[KEY_DEFAULT_CURRENCY] = snapshot.defaultCurrency
                prefs[KEY_LANGUAGE] = snapshot.language
                prefs[KEY_ALERT_LEAD_DAYS] = snapshot.alertLeadDays.coerceIn(1, 365)
            }
        }
    }

    suspend fun setHasSeenNotificationIntro(seen: Boolean) {
        withContext(Dispatchers.IO) {
            context.keepwiseDataStore.edit { it[KEY_HAS_SEEN_NOTIFICATION_INTRO] = seen }
        }
    }

    suspend fun setHasCompletedOnboarding(completed: Boolean) {
        withContext(Dispatchers.IO) {
            context.keepwiseDataStore.edit { it[KEY_HAS_COMPLETED_ONBOARDING] = completed }
        }
    }

    suspend fun recordWarrantyCheck(timestampMillis: Long = System.currentTimeMillis()) {
        withContext(Dispatchers.IO) {
            context.keepwiseDataStore.edit { it[KEY_LAST_WARRANTY_CHECK] = timestampMillis }
        }
    }

    suspend fun recordBackupExport(timestampMillis: Long = System.currentTimeMillis()) {
        withContext(Dispatchers.IO) {
            context.keepwiseDataStore.edit { it[KEY_LAST_BACKUP] = timestampMillis }
        }
    }

    suspend fun recordDriveInventoryExport(entry: DriveBackupHistoryEntry) {
        withContext(Dispatchers.IO) {
            context.keepwiseDataStore.edit { prefs ->
                val current = decodeHistory(prefs[KEY_DRIVE_BACKUP_HISTORY_JSON])
                val updated = (listOf(entry) + current).take(MAX_DRIVE_HISTORY_ENTRIES)
                prefs[KEY_DRIVE_BACKUP_HISTORY_JSON] = historyJson.encodeToString(updated)
                prefs[KEY_LAST_DRIVE_INVENTORY_BACKUP] = entry.exportedAtMillis
            }
        }
    }

    suspend fun setBackupReminderFrequency(frequency: BackupReminderFrequency) {
        withContext(Dispatchers.IO) {
            context.keepwiseDataStore.edit { it[KEY_BACKUP_REMINDER_FREQUENCY] = frequency.name }
        }
    }

    suspend fun recordUpdateCheck(timestampMillis: Long = System.currentTimeMillis()) {
        withContext(Dispatchers.IO) {
            context.keepwiseDataStore.edit { it[KEY_LAST_UPDATE_CHECK] = timestampMillis }
        }
    }

    suspend fun clear() {
        withContext(Dispatchers.IO) {
            context.keepwiseDataStore.edit { it.clear() }
        }
    }

    private fun decodeHistory(raw: String?): List<DriveBackupHistoryEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            historyJson.decodeFromString<List<DriveBackupHistoryEntry>>(raw)
                .take(MAX_DRIVE_HISTORY_ENTRIES)
        }.getOrDefault(emptyList())
    }

    companion object {
        const val MAX_DRIVE_HISTORY_ENTRIES = 6
        private val historyJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        private val KEY_INITIALIZED_NOTIFICATIONS = booleanPreferencesKey("initialized_notifications_v2")

        private val KEY_EXPIRY_ALERTS_ENABLED = booleanPreferencesKey("expiry_alerts_enabled")
        private val KEY_EXPIRY_STAGE_30D = booleanPreferencesKey("expiry_stage_30d")
        private val KEY_EXPIRY_STAGE_14D = booleanPreferencesKey("expiry_stage_14d")
        private val KEY_EXPIRY_STAGE_7D = booleanPreferencesKey("expiry_stage_7d")
        private val KEY_EXPIRY_STAGE_3D = booleanPreferencesKey("expiry_stage_3d")
        private val KEY_EXPIRY_STAGE_1D = booleanPreferencesKey("expiry_stage_1d")
        private val KEY_EXPIRY_STAGE_0D = booleanPreferencesKey("expiry_stage_0d")

        private val KEY_WARRANTY_ALERTS_ENABLED = booleanPreferencesKey("warranty_alerts_enabled")
        private val KEY_WARRANTY_STAGE_30D = booleanPreferencesKey("warranty_stage_30d")
        private val KEY_WARRANTY_STAGE_14D = booleanPreferencesKey("warranty_stage_14d")
        private val KEY_WARRANTY_STAGE_7D = booleanPreferencesKey("warranty_stage_7d")
        private val KEY_WARRANTY_STAGE_1D = booleanPreferencesKey("warranty_stage_1d")

        private val KEY_THEME = stringPreferencesKey("app_theme")
        private val KEY_USE_DYNAMIC_COLOR = booleanPreferencesKey("app_use_dynamic_color")
        private val KEY_DATE_FORMAT = stringPreferencesKey("app_date_format")
        private val KEY_DEFAULT_CURRENCY = stringPreferencesKey("app_default_currency")
        private val KEY_LANGUAGE = stringPreferencesKey("app_language")
        private val KEY_HAS_SEEN_NOTIFICATION_INTRO = booleanPreferencesKey("has_seen_notification_intro")
        private val KEY_HAS_COMPLETED_ONBOARDING = booleanPreferencesKey("has_completed_onboarding_v1")

        // Legacy keys preserved
        private val KEY_ALERTS_ENABLED = booleanPreferencesKey("alerts_enabled")
        private val KEY_ALERT_LEAD_DAYS = intPreferencesKey("alert_lead_days")
        private val KEY_LAST_WARRANTY_CHECK = longPreferencesKey("last_warranty_check_millis")
        private val KEY_LAST_BACKUP = longPreferencesKey("last_backup_millis")
        private val KEY_LAST_DRIVE_INVENTORY_BACKUP = longPreferencesKey("last_drive_inventory_backup_millis")
        private val KEY_DRIVE_BACKUP_HISTORY_JSON = stringPreferencesKey("drive_inventory_backup_history_json")
        private val KEY_BACKUP_REMINDER_FREQUENCY = stringPreferencesKey("drive_backup_reminder_frequency")
        private val KEY_LAST_UPDATE_CHECK = longPreferencesKey("last_update_check_millis")
    }
}
