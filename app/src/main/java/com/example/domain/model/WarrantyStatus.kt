package com.example.domain.model

import androidx.compose.runtime.Immutable
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

enum class ExpiryStatus {
    SAFE,
    EXPIRING_SOON,
    EXPIRING_TOMORROW,
    EXPIRING_TODAY,
    EXPIRED,
    NONE
}

enum class WarrantyStatus {
    ACTIVE,
    EXPIRING_SOON,
    EXPIRED,
    NONE
}

enum class DocumentType(val label: String) {
    RECEIPT("Receipt"),
    WARRANTY_CARD("Warranty Card"),
    INVOICE("Invoice"),
    MANUAL("User Manual"),
    PHOTO("Item Photo"),
    OTHER("Document");

    companion object {
        fun fromNameOrDefault(name: String): DocumentType =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: OTHER
    }
}

object AssetCategories {
    val PRESETS = listOf(
        "Food & Pantry",
        "Medicine & Health",
        "Cosmetics & Skincare",
        "Personal Care",
        "Household Supplies",
        "Home & Furniture",
        "Electronics & Appliances",
        "Other"
    )

    fun getFormCategoryOptions(currentCategory: String? = null): List<String> {
        val nonOther = PRESETS.filter { !it.equals("Other", ignoreCase = true) }
        val custom = if (!currentCategory.isNullOrBlank() && !PRESETS.any { it.equals(currentCategory, ignoreCase = true) }) {
            listOf(currentCategory.trim())
        } else {
            emptyList()
        }
        return nonOther + custom + listOf("Other")
    }

    fun sortCategories(categories: Collection<String>): List<String> {
        val distinct = categories.filter { it.isNotBlank() }.distinct()
        val nonOtherPresets = PRESETS.filter { !it.equals("Other", ignoreCase = true) }
        val matchedPresets = nonOtherPresets.filter { preset -> distinct.any { it.equals(preset, ignoreCase = true) } }
        val customs = distinct.filter { item ->
            !PRESETS.any { it.equals(item, ignoreCase = true) }
        }.sorted()
        val hasOther = distinct.any { it.equals("Other", ignoreCase = true) }
        return matchedPresets + customs + (if (hasOther) listOf("Other") else emptyList())
    }

    @Immutable
    data class CurrencyOption(
        val code: String,
        val symbol: String,
        val name: String
    )

    val CURRENCIES = listOf(
        "BDT",
        "USD",
        "EUR",
        "GBP",
        "INR",
        "AUD",
        "CAD",
        "JPY"
    )

    val SETTINGS_CURRENCY_OPTIONS = listOf(
        CurrencyOption("BDT", "৳", "Bangladeshi Taka"),
        CurrencyOption("USD", "$", "US Dollar"),
        CurrencyOption("EUR", "€", "Euro"),
        CurrencyOption("GBP", "£", "British Pound"),
        CurrencyOption("CAD", "C$", "Canadian Dollar"),
        CurrencyOption("AUD", "A$", "Australian Dollar"),
        CurrencyOption("INR", "₹", "Indian Rupee"),
        CurrencyOption("JPY", "¥", "Japanese Yen")
    )

    val UNITS = listOf(
        "Pieces",
        "Packs",
        "Bottles",
        "Boxes",
        "Tubes",
        "Kilograms",
        "Grams",
        "Litres",
        "Millilitres",
        "Sets"
    )
}

object KeepwiseFormatters {
    private const val DAY_MS = 24L * 60L * 60L * 1000L
    private const val DEFAULT_DATE_PATTERN = "dd/MM/yyyy"
    private const val DEFAULT_DATE_TIME_PATTERN = "dd MMM yyyy, HH:mm"

    // DateTimeFormatter is immutable and thread-safe; caching avoids repeated pattern parsing on every frame.
    private val dateFormatterCache = ConcurrentHashMap<String, DateTimeFormatter>()
    private val numberFormatPerThread = ThreadLocal<Pair<String, NumberFormat>?>()

    private fun cachedDateFormatter(pattern: String, locale: Locale): DateTimeFormatter {
        val key = "${locale.toLanguageTag()}|$pattern"
        return dateFormatterCache.computeIfAbsent(key) {
            DateTimeFormatter.ofPattern(pattern, locale)
        }
    }

    private fun cachedNumberFormat(locale: Locale): NumberFormat {
        val tag = locale.toLanguageTag()
        val cached = numberFormatPerThread.get()
        if (cached != null && cached.first == tag) {
            return cached.second
        }
        val created = NumberFormat.getNumberInstance(locale)
        numberFormatPerThread.set(tag to created)
        return created
    }

    fun daysUntilExpiry(
        expiryDateEpochDay: Long?,
        nowLocalDate: LocalDate = LocalDate.now(ZoneId.systemDefault())
    ): Long? {
        val expiry = expiryDateEpochDay ?: return null
        return expiry - nowLocalDate.toEpochDay()
    }

    fun expiryStatus(
        expiryDateEpochDay: Long?,
        nowLocalDate: LocalDate = LocalDate.now(ZoneId.systemDefault()),
        expiringSoonDays: Int = 7
    ): ExpiryStatus = expiryStatusFromDays(
        daysUntilExpiry(expiryDateEpochDay, nowLocalDate),
        expiringSoonDays
    )

    fun expiryStatusFromDays(days: Long?, expiringSoonDays: Int = 7): ExpiryStatus {
        if (days == null) return ExpiryStatus.NONE
        return when {
            days < 0L -> ExpiryStatus.EXPIRED
            days == 0L -> ExpiryStatus.EXPIRING_TODAY
            days == 1L -> ExpiryStatus.EXPIRING_TOMORROW
            days <= expiringSoonDays -> ExpiryStatus.EXPIRING_SOON
            else -> ExpiryStatus.SAFE
        }
    }

    fun formatExpiryCountdown(
        expiryDateEpochDay: Long?,
        nowLocalDate: LocalDate = LocalDate.now(ZoneId.systemDefault())
    ): String {
        val days = daysUntilExpiry(expiryDateEpochDay, nowLocalDate) ?: return "No expiry"
        return formatExpiryCountdownDays(days)
    }

    fun formatExpiryCountdownDays(days: Long?): String {
        if (days == null) return "No expiry"
        return when {
            days < -1L -> "Expired ${-days}d ago"
            days == -1L -> "Expired yesterday"
            days == 0L -> "Expires today"
            days == 1L -> "Expires tomorrow"
            else -> "Expires in $days days"
        }
    }

    fun formatEpochDay(epochDay: Long?, pattern: String = "dd/MM/yyyy"): String {
        if (epochDay == null) return "Not set"
        val date = LocalDate.ofEpochDay(epochDay)
        val locale = Locale.getDefault()
        return try {
            date.format(cachedDateFormatter(pattern, locale))
        } catch (_: Exception) {
            date.format(cachedDateFormatter(DEFAULT_DATE_PATTERN, locale))
        }
    }

    fun warrantyStatus(
        warrantyExpiryMillis: Long?,
        nowMillis: Long = System.currentTimeMillis(),
        expiringThresholdDays: Int = 30
    ): WarrantyStatus = warrantyStatusFromDays(
        warrantyExpiryMillis?.let { daysUntil(it, nowMillis) },
        expiringThresholdDays
    )

    fun warrantyStatusFromDays(daysLeft: Long?, expiringThresholdDays: Int = 30): WarrantyStatus {
        if (daysLeft == null) return WarrantyStatus.NONE
        return when {
            daysLeft < 0 -> WarrantyStatus.EXPIRED
            daysLeft <= expiringThresholdDays -> WarrantyStatus.EXPIRING_SOON
            else -> WarrantyStatus.ACTIVE
        }
    }

    fun daysUntil(targetMillis: Long, nowMillis: Long = System.currentTimeMillis()): Long {
        val diff = targetMillis - nowMillis
        return if (diff >= 0) {
            TimeUnit.MILLISECONDS.toDays(diff)
        } else {
            -ceil((-diff).toDouble() / DAY_MS.toDouble()).toLong()
        }
    }

    fun warrantyProgress(
        purchaseDateMillis: Long?,
        warrantyExpiryMillis: Long?,
        nowMillis: Long = System.currentTimeMillis()
    ): Float? {
        if (purchaseDateMillis == null || warrantyExpiryMillis == null) return null
        val total = warrantyExpiryMillis - purchaseDateMillis
        if (total <= 0L) return if (nowMillis >= warrantyExpiryMillis) 1f else 0f
        val elapsed = (nowMillis - purchaseDateMillis).coerceIn(0L, total)
        return elapsed.toFloat() / total.toFloat()
    }

    fun addMonthsToDate(baseMillis: Long, months: Int): Long {
        val cal = Calendar.getInstance().apply {
            timeInMillis = baseMillis
            add(Calendar.MONTH, months)
        }
        return cal.timeInMillis
    }

    fun formatDate(epochMillis: Long?, pattern: String = "dd/MM/yyyy"): String {
        if (epochMillis == null) return "Not set"
        val locale = Locale.getDefault()
        val zoned = Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault())
        return try {
            zoned.format(cachedDateFormatter(pattern, locale))
        } catch (_: Exception) {
            zoned.format(cachedDateFormatter(DEFAULT_DATE_PATTERN, locale))
        }
    }

    fun formatDateTime(epochMillis: Long?): String {
        if (epochMillis == null) return "Never"
        val zoned = Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault())
        return zoned.format(cachedDateFormatter(DEFAULT_DATE_TIME_PATTERN, Locale.getDefault()))
    }

    fun currencySymbol(currencyCode: String): String = when (currencyCode.uppercase(Locale.US)) {
        "BDT" -> "৳"
        "USD" -> "$"
        "EUR" -> "€"
        "GBP" -> "£"
        "INR" -> "₹"
        "AUD" -> "A$"
        "CAD" -> "C$"
        "JPY" -> "¥"
        else -> "$currencyCode "
    }

    fun formatCurrency(amount: Double?, currencyCode: String): String {
        if (amount == null) return "—"
        val symbol = currencySymbol(currencyCode)
        val nf = cachedNumberFormat(Locale.getDefault()).apply {
            minimumFractionDigits = if (amount % 1.0 == 0.0) 0 else 2
            maximumFractionDigits = 2
        }
        return "$symbol${nf.format(amount)}"
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.2f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }
}

data class CategoryFieldConfig(
    val brandLabel: String = "Brand",
    val primaryFieldLabel: String = "Model",
    val primaryFieldPlaceholder: String = "",
    val secondaryFieldLabel: String? = "Serial Number",
    val secondaryFieldPlaceholder: String = ""
)

object CategoryFields {
    fun getFieldConfig(category: String): CategoryFieldConfig {
        return when (category.trim()) {
            "Food & Pantry" -> CategoryFieldConfig(
                brandLabel = "Brand",
                primaryFieldLabel = "Variant / Size",
                primaryFieldPlaceholder = "e.g., 500g, Family Pack, Zero Sugar",
                secondaryFieldLabel = "Batch / Lot Number",
                secondaryFieldPlaceholder = "e.g., B2401-A"
            )
            "Medicine & Health" -> CategoryFieldConfig(
                brandLabel = "Brand",
                primaryFieldLabel = "Strength / Variant",
                primaryFieldPlaceholder = "e.g., 500mg, Extra Strength, Syrup",
                secondaryFieldLabel = "Batch / Lot Number",
                secondaryFieldPlaceholder = "e.g., LOT-9821"
            )
            "Cosmetics & Skincare" -> CategoryFieldConfig(
                brandLabel = "Brand",
                primaryFieldLabel = "Variant / Size",
                primaryFieldPlaceholder = "e.g., 50ml, SPF 50+, Shade 210",
                secondaryFieldLabel = "Batch / Lot Number",
                secondaryFieldPlaceholder = "e.g., B7290"
            )
            "Personal Care" -> CategoryFieldConfig(
                brandLabel = "Brand",
                primaryFieldLabel = "Variant / Size",
                primaryFieldPlaceholder = "e.g., 200ml, Charcoal, Soft Bristle",
                secondaryFieldLabel = null
            )
            "Household Supplies" -> CategoryFieldConfig(
                brandLabel = "Brand",
                primaryFieldLabel = "Variant / Size",
                primaryFieldPlaceholder = "e.g., 1L, Lemon Scent, Refill",
                secondaryFieldLabel = null
            )
            "Electronics & Appliances" -> CategoryFieldConfig(
                brandLabel = "Brand",
                primaryFieldLabel = "Model",
                primaryFieldPlaceholder = "e.g., WH-1000XM5, OLED55C3",
                secondaryFieldLabel = "Serial Number",
                secondaryFieldPlaceholder = "e.g., SN-XXXX-XXXX"
            )
            "Home & Furniture" -> CategoryFieldConfig(
                brandLabel = "Brand",
                primaryFieldLabel = "Model / Product Code",
                primaryFieldPlaceholder = "e.g., BILLY Bookcase, 102.178.22",
                secondaryFieldLabel = null
            )
            else -> CategoryFieldConfig(
                brandLabel = "Brand",
                primaryFieldLabel = "Variant / Identifier",
                primaryFieldPlaceholder = "e.g., Edition, Color, Code",
                secondaryFieldLabel = null
            )
        }
    }
}
