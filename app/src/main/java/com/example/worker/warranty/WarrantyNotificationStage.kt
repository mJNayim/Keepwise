package com.example.worker.warranty

enum class WarrantyNotificationStage(
    val daysBefore: Long,
    val stageKey: String,
    val description: String
) {
    WARRANTY_THIRTY_DAYS(30L, "WARRANTY_THIRTY_DAYS", "30 days before expiration"),
    WARRANTY_FOURTEEN_DAYS(14L, "WARRANTY_FOURTEEN_DAYS", "14 days before expiration"),
    WARRANTY_SEVEN_DAYS(7L, "WARRANTY_SEVEN_DAYS", "7 days before expiration");

    fun formatTitle(itemName: String): String {
        return when (this) {
            WARRANTY_THIRTY_DAYS -> "$itemName warranty expires in 30 days"
            WARRANTY_FOURTEEN_DAYS -> "$itemName warranty expires in 14 days"
            WARRANTY_SEVEN_DAYS -> "$itemName warranty expires in 7 days"
        }
    }

    fun formatContent(itemName: String, retailer: String, roomLocation: String): String {
        val metaParts = mutableListOf<String>()
        if (retailer.isNotBlank()) metaParts.add("Purchased from $retailer")
        if (roomLocation.isNotBlank()) metaParts.add(roomLocation)
        val metaPrefix = if (metaParts.isNotEmpty()) "${metaParts.joinToString(" • ")}. " else ""

        return when (this) {
            WARRANTY_THIRTY_DAYS -> "${metaPrefix}Warranty coverage ends in 30 days. Review claims or schedule maintenance."
            WARRANTY_FOURTEEN_DAYS -> "${metaPrefix}Warranty coverage ends in 14 days. File any pending warranty claims soon."
            WARRANTY_SEVEN_DAYS -> "${metaPrefix}Final week of warranty coverage. File any pending warranty claims soon."
        }
    }

    companion object {
        fun fromKey(key: String): WarrantyNotificationStage? =
            values().firstOrNull { it.stageKey.equals(key, ignoreCase = true) }
    }
}
