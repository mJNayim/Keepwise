package com.example.ui.components

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.example.R
import com.example.domain.model.CategoryFieldConfig
import com.example.domain.model.DocumentType
import com.example.ui.dashboard.AgendaBucket
import com.example.ui.dashboard.DashboardTab
import com.example.ui.dashboard.DatesEventFilter
import com.example.ui.dashboard.WarrantyFilter

@Composable
internal fun localizedTabLabel(tab: DashboardTab): String = when (tab) {
    DashboardTab.OVERVIEW -> stringResource(R.string.tab_overview)
    DashboardTab.ITEMS -> stringResource(R.string.tab_items)
    DashboardTab.DATES -> stringResource(R.string.tab_dates)
    DashboardTab.MORE -> stringResource(R.string.tab_more)
}

@Composable
internal fun localizedWarrantyFilterLabel(filter: WarrantyFilter): String = when (filter) {
    WarrantyFilter.ALL -> stringResource(R.string.filter_all)
    WarrantyFilter.ACTIVE -> stringResource(R.string.filter_active)
    WarrantyFilter.EXPIRING -> stringResource(R.string.filter_expiring)
    WarrantyFilter.EXPIRED -> stringResource(R.string.filter_expired)
    WarrantyFilter.WARRANTY -> stringResource(R.string.filter_warranty)
}

@Composable
internal fun localizedDatesFilterLabel(filter: DatesEventFilter): String = when (filter) {
    DatesEventFilter.ALL -> stringResource(R.string.filter_all)
    DatesEventFilter.EXPIRY -> stringResource(R.string.dates_filter_expiry)
    DatesEventFilter.WARRANTY -> stringResource(R.string.dates_filter_warranty)
    DatesEventFilter.UPCOMING -> stringResource(R.string.dates_filter_upcoming)
    DatesEventFilter.EXPIRED -> stringResource(R.string.filter_expired)
}

@Composable
internal fun localizedAgendaBucketLabel(bucket: AgendaBucket): String = when (bucket) {
    AgendaBucket.TODAY -> stringResource(R.string.dates_agenda_today)
    AgendaBucket.TOMORROW -> stringResource(R.string.dates_agenda_tomorrow)
    AgendaBucket.THIS_WEEK -> stringResource(R.string.dates_agenda_this_week)
    AgendaBucket.LATER_THIS_MONTH -> stringResource(R.string.dates_agenda_later_this_month)
    AgendaBucket.NEXT_MONTH -> stringResource(R.string.dates_agenda_next_month)
    AgendaBucket.LATER -> stringResource(R.string.dates_agenda_later)
    AgendaBucket.EXPIRED -> stringResource(R.string.dates_agenda_expired)
}

@Composable
internal fun localizedCategoryLabel(category: String): String = when (category.trim()) {
    "Food & Pantry" -> stringResource(R.string.category_food_pantry)
    "Medicine & Health" -> stringResource(R.string.category_medicine_health)
    "Cosmetics & Skincare" -> stringResource(R.string.category_cosmetics_skincare)
    "Personal Care" -> stringResource(R.string.category_personal_care)
    "Household Supplies" -> stringResource(R.string.category_household_supplies)
    "Home & Furniture" -> stringResource(R.string.category_home_furniture)
    "Electronics & Appliances" -> stringResource(R.string.category_electronics_appliances)
    "Other" -> stringResource(R.string.category_other)
    else -> category
}

internal fun localizedCategoryLabel(context: Context, category: String): String = when (category.trim()) {
    "Food & Pantry" -> context.getString(R.string.category_food_pantry)
    "Medicine & Health" -> context.getString(R.string.category_medicine_health)
    "Cosmetics & Skincare" -> context.getString(R.string.category_cosmetics_skincare)
    "Personal Care" -> context.getString(R.string.category_personal_care)
    "Household Supplies" -> context.getString(R.string.category_household_supplies)
    "Home & Furniture" -> context.getString(R.string.category_home_furniture)
    "Electronics & Appliances" -> context.getString(R.string.category_electronics_appliances)
    "Other" -> context.getString(R.string.category_other)
    else -> category
}

@Composable
internal fun localizedUnitLabel(unit: String): String = when (unit.trim()) {
    "Pieces" -> stringResource(R.string.unit_pieces)
    "Packs" -> stringResource(R.string.unit_packs)
    "Bottles" -> stringResource(R.string.unit_bottles)
    "Boxes" -> stringResource(R.string.unit_boxes)
    "Tubes" -> stringResource(R.string.unit_tubes)
    "Kilograms" -> stringResource(R.string.unit_kilograms)
    "Grams" -> stringResource(R.string.unit_grams)
    "Litres" -> stringResource(R.string.unit_litres)
    "Millilitres" -> stringResource(R.string.unit_millilitres)
    "Sets" -> stringResource(R.string.unit_sets)
    else -> unit
}

@Composable
internal fun localizedDocumentTypeLabel(docType: DocumentType): String = when (docType) {
    DocumentType.RECEIPT -> stringResource(R.string.doc_type_receipt)
    DocumentType.WARRANTY_CARD -> stringResource(R.string.doc_type_warranty_card)
    DocumentType.INVOICE -> stringResource(R.string.doc_type_invoice)
    DocumentType.MANUAL -> stringResource(R.string.doc_type_manual)
    DocumentType.PHOTO -> stringResource(R.string.doc_type_photo)
    DocumentType.OTHER -> stringResource(R.string.doc_type_other)
}

@Composable
internal fun localizedDocumentTypeLabel(docTypeName: String): String =
    localizedDocumentTypeLabel(DocumentType.fromNameOrDefault(docTypeName))

@Composable
internal fun localizedThemeLabel(themeKey: String): String = when (themeKey) {
    "SYSTEM" -> stringResource(R.string.theme_system)
    "LIGHT" -> stringResource(R.string.theme_light)
    "DARK" -> stringResource(R.string.theme_dark)
    "AMOLED" -> stringResource(R.string.theme_amoled)
    else -> themeKey
}

@Composable
internal fun localizedCurrencyName(code: String, fallbackName: String): String = when (code.uppercase()) {
    "BDT" -> stringResource(R.string.currency_bdt)
    "USD" -> stringResource(R.string.currency_usd)
    "EUR" -> stringResource(R.string.currency_eur)
    "GBP" -> stringResource(R.string.currency_gbp)
    "CAD" -> stringResource(R.string.currency_cad)
    "AUD" -> stringResource(R.string.currency_aud)
    "INR" -> stringResource(R.string.currency_inr)
    "JPY" -> stringResource(R.string.currency_jpy)
    else -> fallbackName
}

@Composable
internal fun localizedFieldConfig(category: String): CategoryFieldConfig = when (category.trim()) {
    "Food & Pantry" -> CategoryFieldConfig(
        brandLabel = stringResource(R.string.form_label_brand),
        primaryFieldLabel = stringResource(R.string.form_field_variant_size),
        primaryFieldPlaceholder = stringResource(R.string.form_placeholder_variant_food),
        secondaryFieldLabel = stringResource(R.string.form_field_batch_lot),
        secondaryFieldPlaceholder = stringResource(R.string.form_placeholder_batch_food)
    )
    "Medicine & Health" -> CategoryFieldConfig(
        brandLabel = stringResource(R.string.form_label_brand),
        primaryFieldLabel = stringResource(R.string.form_field_strength_variant),
        primaryFieldPlaceholder = stringResource(R.string.form_placeholder_variant_medicine),
        secondaryFieldLabel = stringResource(R.string.form_field_batch_lot),
        secondaryFieldPlaceholder = stringResource(R.string.form_placeholder_batch_medicine)
    )
    "Cosmetics & Skincare" -> CategoryFieldConfig(
        brandLabel = stringResource(R.string.form_label_brand),
        primaryFieldLabel = stringResource(R.string.form_field_variant_size),
        primaryFieldPlaceholder = stringResource(R.string.form_placeholder_variant_cosmetics),
        secondaryFieldLabel = stringResource(R.string.form_field_batch_lot),
        secondaryFieldPlaceholder = stringResource(R.string.form_placeholder_batch_cosmetics)
    )
    "Personal Care" -> CategoryFieldConfig(
        brandLabel = stringResource(R.string.form_label_brand),
        primaryFieldLabel = stringResource(R.string.form_field_variant_size),
        primaryFieldPlaceholder = stringResource(R.string.form_placeholder_variant_personal),
        secondaryFieldLabel = null
    )
    "Household Supplies" -> CategoryFieldConfig(
        brandLabel = stringResource(R.string.form_label_brand),
        primaryFieldLabel = stringResource(R.string.form_field_variant_size),
        primaryFieldPlaceholder = stringResource(R.string.form_placeholder_variant_household),
        secondaryFieldLabel = null
    )
    "Electronics & Appliances" -> CategoryFieldConfig(
        brandLabel = stringResource(R.string.form_label_brand),
        primaryFieldLabel = stringResource(R.string.form_field_model),
        primaryFieldPlaceholder = stringResource(R.string.form_placeholder_model_electronics),
        secondaryFieldLabel = stringResource(R.string.form_field_serial_number),
        secondaryFieldPlaceholder = stringResource(R.string.form_placeholder_serial_electronics)
    )
    "Home & Furniture" -> CategoryFieldConfig(
        brandLabel = stringResource(R.string.form_label_brand),
        primaryFieldLabel = stringResource(R.string.form_field_model_code),
        primaryFieldPlaceholder = stringResource(R.string.form_placeholder_model_furniture),
        secondaryFieldLabel = null
    )
    else -> CategoryFieldConfig(
        brandLabel = stringResource(R.string.form_label_brand),
        primaryFieldLabel = stringResource(R.string.form_field_variant_identifier),
        primaryFieldPlaceholder = stringResource(R.string.form_placeholder_variant_other),
        secondaryFieldLabel = null
    )
}

@Composable
internal fun localizedExpiryCountdownDays(days: Long?): String = when {
    days == null -> stringResource(R.string.expiry_none)
    days < -1L -> stringResource(R.string.expiry_expired_days_ago, -days)
    days == -1L -> stringResource(R.string.expiry_expired_yesterday)
    days == 0L -> stringResource(R.string.expiry_expires_today)
    days == 1L -> stringResource(R.string.expiry_expires_tomorrow)
    else -> stringResource(R.string.expiry_expires_in_days, days)
}

@Composable
internal fun localizedStatusMessage(raw: String): String =
    localizedStatusMessage(androidx.compose.ui.platform.LocalContext.current, raw)

internal fun localizedStatusMessage(context: Context, raw: String): String = when {
    raw == "Document removed." -> context.getString(R.string.msg_document_removed)
    raw == "Please wait for attachment import to finish." -> context.getString(R.string.msg_wait_attachment_import)
    raw == "Unable to attach selected file." -> context.getString(R.string.msg_attach_failed)
    raw == "Failed to delete document." -> context.getString(R.string.msg_delete_doc_failed)
    raw == "Failed to delete item." -> context.getString(R.string.msg_delete_item_failed)
    raw == "Integrity verified: SHA-256 matches." -> context.getString(R.string.msg_integrity_verified)
    raw == "Warning: file missing from app storage." -> context.getString(R.string.msg_integrity_missing)
    raw == "Warning: SHA-256 mismatch detected!" -> context.getString(R.string.msg_integrity_hash_mismatch)
    raw == "Warning: file size mismatch detected!" -> context.getString(R.string.msg_integrity_size_mismatch)
    raw == "Item not found." -> context.getString(R.string.msg_item_not_found)
    raw == "Unable to load item details." || raw == "Unable to load item." -> context.getString(R.string.msg_item_load_failed)
    raw == "Unable to open local item database." -> context.getString(R.string.msg_db_open_failed)
    raw.startsWith("Attached ") && raw.endsWith(" (SHA-256 verified)") -> {
        val fileName = raw.removePrefix("Attached ").removeSuffix(" (SHA-256 verified)")
        context.getString(R.string.msg_attached_verified, fileName)
    }
    raw.startsWith("Attached ") && raw.endsWith(".") -> {
        val fileName = raw.removePrefix("Attached ").removeSuffix(".")
        context.getString(R.string.msg_attached_file, fileName)
    }
    else -> raw
}
