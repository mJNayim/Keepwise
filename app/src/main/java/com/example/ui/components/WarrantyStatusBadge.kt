package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.domain.model.ExpiryStatus
import com.example.domain.model.KeepwiseFormatters
import com.example.domain.model.WarrantyStatus
import com.example.domain.model.AssetStatusProjection
import com.example.domain.model.AssetStatusProjector
import com.example.ui.theme.KeepwiseIcons
import com.example.ui.theme.LocalKeepwiseColors
import java.time.Instant
import java.time.ZoneId

@Composable
fun WarrantyStatusBadge(
    warrantyExpiryMillis: Long?,
    modifier: Modifier = Modifier,
    expiringThresholdDays: Int = 30,
    showDaysCountdown: Boolean = true,
    statusProjection: AssetStatusProjection? = null,
    showWarrantyPrefix: Boolean = false
) {
    val semanticColors = LocalKeepwiseColors.current
    val dateStatus = statusProjection ?: run {
        val nowMillis = System.currentTimeMillis()
        AssetStatusProjector.project(
            expiryDateEpochDay = null,
            warrantyExpiryMillis = warrantyExpiryMillis,
            today = Instant.ofEpochMilli(nowMillis).atZone(ZoneId.systemDefault()).toLocalDate(),
            nowMillis = nowMillis,
            warrantyExpiringThresholdDays = expiringThresholdDays
        )
    }
    val status = dateStatus.warrantyStatus
    val days = dateStatus.warrantyDaysRemaining

    val (fg, bg, icon, baseLabel) = when (status) {
        WarrantyStatus.ACTIVE -> BadgeStyle(
            fg = semanticColors.warrantyActive,
            bg = semanticColors.warrantyActiveContainer,
            icon = KeepwiseIcons.SuccessCircle,
            label = stringResource(R.string.status_warranty_active)
        )
        WarrantyStatus.EXPIRING_SOON -> BadgeStyle(
            fg = semanticColors.warrantyExpiring,
            bg = semanticColors.warrantyExpiringContainer,
            icon = KeepwiseIcons.ExpiryClock,
            label = stringResource(R.string.status_warranty_expiring)
        )
        WarrantyStatus.EXPIRED -> BadgeStyle(
            fg = semanticColors.warrantyExpired,
            bg = semanticColors.warrantyExpiredContainer,
            icon = KeepwiseIcons.AlertError,
            label = stringResource(R.string.status_warranty_expired)
        )
        WarrantyStatus.NONE -> BadgeStyle(
            fg = semanticColors.warrantyNone,
            bg = semanticColors.warrantyNoneContainer,
            icon = KeepwiseIcons.NoWarrantyCircle,
            label = stringResource(R.string.status_warranty_none)
        )
    }

    val text = when {
        !showDaysCountdown || days == null -> baseLabel
        status == WarrantyStatus.ACTIVE -> stringResource(R.string.status_days_pair, baseLabel, days)
        status == WarrantyStatus.EXPIRING_SOON -> if (days == 0L) {
            stringResource(R.string.status_expires_today)
        } else {
            stringResource(R.string.status_days_pair, baseLabel, days)
        }
        status == WarrantyStatus.EXPIRED -> stringResource(R.string.status_expired_days_ago, -days)
        else -> baseLabel
    }
    val displayText = if (showWarrantyPrefix && status != WarrantyStatus.NONE) {
        stringResource(R.string.attention_warranty_prefix, text)
    } else {
        text
    }

    StatusPillContent(
        text = displayText,
        fg = fg,
        bg = bg,
        icon = icon,
        modifier = modifier
    )
}

@Composable
private fun StatusPillContent(
    text: String,
    fg: Color,
    bg: Color,
    icon: ImageVector,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(12.dp)
        )
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
            color = fg
        )
    }
}

private data class BadgeStyle(
    val fg: Color,
    val bg: Color,
    val icon: ImageVector,
    val label: String
)

@Composable
fun ExpiryStatusBadge(
    expiryDateEpochDay: Long?,
    modifier: Modifier = Modifier,
    expiringThresholdDays: Int = 7,
    statusProjection: AssetStatusProjection? = null
) {
    if (expiryDateEpochDay == null) return
    val semanticColors = LocalKeepwiseColors.current
    val dateStatus = statusProjection ?: run {
        val nowMillis = System.currentTimeMillis()
        AssetStatusProjector.project(
            expiryDateEpochDay = expiryDateEpochDay,
            warrantyExpiryMillis = null,
            today = Instant.ofEpochMilli(nowMillis).atZone(ZoneId.systemDefault()).toLocalDate(),
            nowMillis = nowMillis,
            expiringSoonDays = expiringThresholdDays
        )
    }
    val status = dateStatus.expiryStatus
    val text = localizedExpiryCountdownDays(dateStatus.expiryDaysRemaining)

    val (fg, bg, icon) = when (status) {
        ExpiryStatus.EXPIRED -> Triple(semanticColors.expiryExpired, semanticColors.expiryExpiredContainer, KeepwiseIcons.AlertError)
        ExpiryStatus.EXPIRING_TODAY -> Triple(semanticColors.expiryToday, semanticColors.expiryTodayContainer, KeepwiseIcons.ExpiryClock)
        ExpiryStatus.EXPIRING_TOMORROW -> Triple(semanticColors.expiryTomorrow, semanticColors.expiryTomorrowContainer, KeepwiseIcons.ExpiryClock)
        ExpiryStatus.EXPIRING_SOON -> Triple(semanticColors.expiryExpiringSoon, semanticColors.expiryExpiringSoonContainer, KeepwiseIcons.ExpiryClock)
        ExpiryStatus.SAFE -> Triple(semanticColors.expirySafe, semanticColors.expirySafeContainer, KeepwiseIcons.SuccessCircle)
        ExpiryStatus.NONE -> return
    }

    StatusPillContent(
        text = text,
        fg = fg,
        bg = bg,
        icon = icon,
        modifier = modifier
    )
}
