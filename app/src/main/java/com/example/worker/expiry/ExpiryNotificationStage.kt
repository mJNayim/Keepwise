package com.example.worker.expiry

enum class ExpiryNotificationStage(
    val daysBefore: Long,
    val stageKey: String,
    val description: String
) {
    THIRTY_DAYS(30L, "THIRTY_DAYS", "30 days before expiry"),
    FOURTEEN_DAYS(14L, "FOURTEEN_DAYS", "14 days before expiry"),
    SEVEN_DAYS(7L, "SEVEN_DAYS", "7 days before expiry"),
    THREE_DAYS(3L, "THREE_DAYS", "3 days before expiry"),
    EXPIRY_DAY(0L, "EXPIRY_DAY", "Day of expiry");

    fun formatTitle(productName: String): String {
        return when (this) {
            THIRTY_DAYS -> "$productName expires in 30 days"
            FOURTEEN_DAYS -> "$productName expires in 14 days"
            SEVEN_DAYS -> "$productName expires in 7 days"
            THREE_DAYS -> "$productName expires in 3 days"
            EXPIRY_DAY -> "$productName expires today"
        }
    }

    fun formatContent(productName: String, category: String, roomLocation: String): String {
        val metaParts = mutableListOf<String>()
        if (category.isNotBlank()) metaParts.add(category)
        if (roomLocation.isNotBlank()) metaParts.add(roomLocation)
        val metaPrefix = if (metaParts.isNotEmpty()) "${metaParts.joinToString(" • ")}. " else ""

        return when (this) {
            THIRTY_DAYS -> "${metaPrefix}This item expires in 30 days. Plan your usage or replenishment."
            FOURTEEN_DAYS -> "${metaPrefix}This item expires in 14 days. Review condition or plan usage."
            SEVEN_DAYS -> "${metaPrefix}This item is approaching its expiry date. Plan to use it soon."
            THREE_DAYS -> "${metaPrefix}This item expires in 3 days. Check item condition and prepare for use."
            EXPIRY_DAY -> "${metaPrefix}This item reaches its expiry date today."
        }
    }

    companion object {
        fun fromKey(key: String): ExpiryNotificationStage? =
            values().firstOrNull { it.stageKey.equals(key, ignoreCase = true) }
    }
}
