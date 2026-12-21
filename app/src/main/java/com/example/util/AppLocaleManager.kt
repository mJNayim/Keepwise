package com.example.util

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import com.example.data.prefs.KeepwisePreferences
import com.example.worker.backup.BackupReminderNotificationHelper
import com.example.worker.expiry.ExpiryNotificationHelper
import com.example.worker.warranty.WarrantyNotificationHelper
import java.util.Locale

enum class AppLanguage(
    val storedValue: String,
    val languageTag: String,
    val displayLabel: String
) {
    ENGLISH(storedValue = "English (US)", languageTag = "en", displayLabel = "English"),
    BENGALI(storedValue = "বাংলা", languageTag = "bn", displayLabel = "বাংলা");

    fun toLocale(): Locale = when (this) {
        ENGLISH -> Locale.forLanguageTag("en-US")
        BENGALI -> Locale.forLanguageTag("bn-BD")
    }

    companion object {
        fun fromStored(value: String?): AppLanguage {
            val normalized = value?.trim()?.lowercase().orEmpty()
            return if (normalized == "bn" || normalized == "bn-bd" || normalized == "bengali" || normalized == "বাংলা") {
                BENGALI
            } else {
                ENGLISH
            }
        }

        fun fromLanguageTag(tag: String?): AppLanguage =
            if (tag?.trim()?.lowercase()?.startsWith("bn") == true) BENGALI else ENGLISH
    }
}

/**
 * Manages Keepwise's independent in-app language selection across API 29-36 without altering
 * the device's system language, while keeping Android 13+ per-app LocaleManager in sync.
 */
object AppLocaleManager {
    private const val PREFS_NAME = "keepwise_app_locale"
    private const val KEY_LANGUAGE_TAG = "selected_language_tag"

    @Volatile
    private var initialSystemLocale: Locale? = null

    private fun captureInitialSystemLocaleOnce(): Locale {
        val existing = initialSystemLocale
        if (existing != null) return existing
        val captured = Locale.getDefault()
        initialSystemLocale = captured
        return captured
    }

    internal fun getExplicitLanguageTag(context: Context): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val manager = runCatching { context.getSystemService(LocaleManager::class.java) }.getOrNull()
            val systemAppLocales = manager?.applicationLocales
            if (systemAppLocales != null && !systemAppLocales.isEmpty) {
                val tag = if (systemAppLocales[0]?.language == "bn") "bn" else "en"
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                if (prefs.getString(KEY_LANGUAGE_TAG, null) != tag) {
                    prefs.edit().putString(KEY_LANGUAGE_TAG, tag).apply()
                }
                return tag
            }
        }
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE_TAG, null)
            ?.takeIf { it == "en" || it == "bn" }
    }

    fun wrapContext(base: Context): Context {
        captureInitialSystemLocaleOnce()
        val tag = getExplicitLanguageTag(base) ?: return base
        val language = AppLanguage.fromLanguageTag(tag)
        val locale = if (language == AppLanguage.BENGALI) {
            language.toLocale()
        } else {
            val initial = captureInitialSystemLocaleOnce()
            if (initial.language == "bn") language.toLocale() else initial
        }
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return base.createConfigurationContext(config)
    }

    fun localizedContext(context: Context): Context {
        val tag = getExplicitLanguageTag(context) ?: return context
        val currentLocale = context.resources.configuration.locales[0]
        if (currentLocale != null && currentLocale.language == tag) {
            return context
        }
        return wrapContext(context)
    }

    fun displayLabel(context: Context, storedLanguage: String?): String {
        val explicit = getExplicitLanguageTag(context)
        if (explicit != null) {
            return AppLanguage.fromLanguageTag(explicit).displayLabel
        }
        val activeLang = context.resources.configuration.locales[0]?.language
        if (activeLang == "bn") return AppLanguage.BENGALI.displayLabel
        return AppLanguage.fromStored(storedLanguage).displayLabel
    }

    fun selectedLanguage(context: Context, storedLanguage: String?): AppLanguage {
        val explicit = getExplicitLanguageTag(context)
        if (explicit != null) {
            return AppLanguage.fromLanguageTag(explicit)
        }
        val activeLang = context.resources.configuration.locales[0]?.language
        if (activeLang == "bn") return AppLanguage.BENGALI
        return AppLanguage.fromStored(storedLanguage)
    }

    fun applyLanguage(
        context: Context,
        language: AppLanguage,
        activity: Activity? = null
    ) {
        captureInitialSystemLocaleOnce()
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANGUAGE_TAG, language.languageTag)
            .commit()

        val targetLocale = if (language == AppLanguage.BENGALI) {
            language.toLocale()
        } else {
            val initial = captureInitialSystemLocaleOnce()
            if (initial.language == "bn") language.toLocale() else initial
        }
        Locale.setDefault(targetLocale)

        val localizedApp = localizedContext(context.applicationContext)
        runCatching {
            WarrantyNotificationHelper.ensureChannel(localizedApp)
            ExpiryNotificationHelper.ensureChannel(localizedApp)
            BackupReminderNotificationHelper.ensureChannel(localizedApp)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val manager = runCatching { context.getSystemService(LocaleManager::class.java) }.getOrNull()
            if (manager != null) {
                val current = manager.applicationLocales
                val currentTag = if (!current.isEmpty) current[0]?.language else null
                if (currentTag != language.languageTag) {
                    manager.applicationLocales = LocaleList.forLanguageTags(language.languageTag)
                    return
                }
            }
        }
        activity?.recreate()
    }

    suspend fun syncPreferenceOnStartup(context: Context, preferences: KeepwisePreferences) {
        val explicit = getExplicitLanguageTag(context)
        val current = preferences.getSnapshot().language
        if (explicit == null) {
            // Preserve existing English/system defaults on upgrade; honor Bengali if restored from backup.
            if (AppLanguage.fromStored(current) == AppLanguage.BENGALI) {
                applyLanguage(context, AppLanguage.BENGALI, activity = null)
            }
            return
        }
        val expected = AppLanguage.fromLanguageTag(explicit)
        if (AppLanguage.fromStored(current) != expected) {
            preferences.setLanguage(expected.storedValue)
        }
    }
}
