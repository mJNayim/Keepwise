package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.db.AssetWithDocuments
import com.example.domain.model.ExpiryStatus
import com.example.domain.model.KeepwiseFormatters
import com.example.domain.model.WarrantyStatus
import com.example.domain.model.AssetStatusProjection
import com.example.domain.model.AssetStatusProjector
import com.example.ui.theme.KeepwiseIcons
import com.example.ui.theme.KeepwiseMonoMedium
import com.example.ui.theme.LocalKeepwiseColors
import java.time.Instant
import java.time.ZoneId

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ItemCard(
    item: AssetWithDocuments,
    expiringThresholdDays: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    statusProjection: AssetStatusProjection? = null
) {
    val asset = item.asset
    val semanticColors = LocalKeepwiseColors.current
    val cardShape = RoundedCornerShape(10.dp)
    val dateStatus = statusProjection ?: run {
        val nowMillis = System.currentTimeMillis()
        AssetStatusProjector.project(
            expiryDateEpochDay = asset.expiryDateEpochDay,
            warrantyExpiryMillis = asset.warrantyExpiryMillis,
            today = Instant.ofEpochMilli(nowMillis).atZone(ZoneId.systemDefault()).toLocalDate(),
            nowMillis = nowMillis,
            warrantyExpiringThresholdDays = expiringThresholdDays
        )
    }
    val status = dateStatus.warrantyStatus
    val expiryStatus = dateStatus.expiryStatus
    val accentStripColor = when {
        expiryStatus == ExpiryStatus.EXPIRED -> semanticColors.expiryExpired
        status == WarrantyStatus.EXPIRED -> semanticColors.warrantyExpired
        expiryStatus == ExpiryStatus.EXPIRING_TODAY -> semanticColors.expiryToday
        expiryStatus == ExpiryStatus.EXPIRING_TOMORROW -> semanticColors.expiryTomorrow
        expiryStatus == ExpiryStatus.EXPIRING_SOON -> semanticColors.expiryExpiringSoon
        status == WarrantyStatus.EXPIRING_SOON -> semanticColors.warrantyExpiring
        expiryStatus == ExpiryStatus.SAFE -> semanticColors.expirySafe
        status == WarrantyStatus.ACTIVE -> semanticColors.warrantyActive
        else -> MaterialTheme.colorScheme.outline
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .clickable(onClick = onClick)
            .testTag("asset_card_${asset.id}"),
        shape = cardShape,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
        ) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .background(accentStripColor)
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = categoryIconFor(asset.category),
                            contentDescription = localizedCategoryLabel(asset.category),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = asset.name,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val categoryDisplay = localizedCategoryLabel(asset.category)
                        val subtitleParts = buildList {
                            if (asset.brand.isNotBlank()) add(asset.brand)
                            if (asset.modelNumber.isNotBlank()) add(asset.modelNumber)
                            if (isEmpty()) add(categoryDisplay)
                        }
                        Text(
                            text = subtitleParts.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (asset.purchasePrice != null) {
                        Text(
                            text = KeepwiseFormatters.formatCurrency(asset.purchasePrice, asset.currencyCode),
                            style = KeepwiseMonoMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                if (asset.warrantyExpiryMillis != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier
                            .padding(bottom = 6.dp)
                            .testTag("item_warranty_date_${asset.id}")
                    ) {
                        Icon(
                            imageVector = KeepwiseIcons.Warranty,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = stringResource(
                                R.string.item_warranty_date_line,
                                KeepwiseFormatters.formatDate(asset.warrantyExpiryMillis)
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FlowRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (asset.expiryDateEpochDay != null) {
                            ExpiryStatusBadge(
                                expiryDateEpochDay = asset.expiryDateEpochDay,
                                statusProjection = dateStatus
                            )
                        }
                        if (asset.warrantyExpiryMillis != null) {
                            WarrantyStatusBadge(
                                warrantyExpiryMillis = asset.warrantyExpiryMillis,
                                expiringThresholdDays = expiringThresholdDays,
                                statusProjection = dateStatus,
                                showWarrantyPrefix = true
                            )
                        }
                        if (asset.expiryDateEpochDay == null && asset.warrantyExpiryMillis == null) {
                            WarrantyStatusBadge(
                                warrantyExpiryMillis = null,
                                expiringThresholdDays = expiringThresholdDays,
                                statusProjection = dateStatus
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (asset.roomLocation.isNotBlank()) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = KeepwiseIcons.LocationPin,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = asset.roomLocation,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = 110.dp)
                                )
                            }
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .padding(horizontal = 7.dp, vertical = 4.dp)
                        ) {
                            Icon(
                                imageVector = KeepwiseIcons.AttachFile,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = item.documents.size.toString(),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

fun categoryIconFor(category: String): ImageVector = KeepwiseIcons.categoryIconFor(category)

@Composable
fun DeleteItemConfirmationDialog(
    itemName: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dialog_delete_item_title)) },
        text = {
            Text(
                text = stringResource(R.string.dialog_delete_item_message, itemName),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("cancel_delete_item_button")
            ) {
                Text(stringResource(R.string.dialog_cancel))
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = LocalKeepwiseColors.current.destructive,
                    contentColor = Color.White
                ),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.testTag("confirm_delete_item_button")
            ) {
                Text(stringResource(R.string.dialog_delete_confirm))
            }
        }
    )
}
