package com.example.ui.detail

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import com.example.ui.theme.KeepwiseIconSizes
import com.example.ui.theme.KeepwiseIcons
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.example.R
import com.example.data.db.AssetEntity
import com.example.data.db.DocumentEntity
import com.example.data.storage.IntegrityCheckResult
import com.example.domain.model.DocumentType
import com.example.domain.model.KeepwiseFormatters
import com.example.ui.components.DeleteItemConfirmationDialog
import com.example.ui.components.EmptyStateView
import com.example.ui.components.ErrorStateView
import com.example.ui.components.ExpiryStatusBadge
import com.example.ui.components.KeepwiseTopBar
import com.example.ui.components.LoadingStateView
import com.example.ui.components.WarrantyStatusBadge
import com.example.ui.components.categoryIconFor
import com.example.ui.components.localizedCategoryLabel
import com.example.ui.components.localizedDocumentTypeLabel
import com.example.ui.components.localizedExpiryCountdownDays
import com.example.ui.theme.KeepwiseComponentStyles
import com.example.ui.components.localizedFieldConfig
import com.example.ui.components.localizedStatusMessage
import com.example.ui.components.localizedUnitLabel
import com.example.ui.camera.CameraCaptureFiles
import com.example.ui.theme.LocalKeepwiseColors
import com.example.ui.theme.KeepwiseMonoLarge
import com.example.ui.theme.KeepwiseMonoMedium
import com.example.ui.theme.KeepwiseMonoSmall
import java.io.File
import kotlinx.coroutines.launch

internal fun resolveSafeExternalMimeType(rawMime: String): String {
    val normalized = rawMime.substringBefore(';').trim().lowercase()
    return when {
        normalized == "application/pdf" -> normalized
        normalized == "text/plain" -> normalized
        normalized.startsWith("image/") && normalized != "image/svg+xml" -> normalized
        else -> "application/octet-stream"
    }
}

@Composable
fun ItemDetailScreen(
    viewModel: ItemDetailViewModel,
    onNavigateBack: () -> Unit,
    onEditAssetClick: (String) -> Unit
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    var selectedDocType by remember { mutableStateOf(DocumentType.RECEIPT) }
    var showDeleteAssetDialog by remember { mutableStateOf(false) }
    var documentPendingDeletion by remember { mutableStateOf<DocumentEntity?>(null) }
    var inspectedDocument by remember { mutableStateOf<DocumentEntity?>(null) }

    val safDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.attachDocument(uri, selectedDocType)
        }
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            viewModel.attachDocument(uri, selectedDocType)
        }
    }

    var pendingCameraPath by rememberSaveable { mutableStateOf<String?>(null) }
    val takePhotoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        runCatching {
            CameraCaptureFiles.consumeResult(
                context, pendingCameraPath, success, { pendingCameraPath = null }
            ) { uri, onCompleted ->
                viewModel.attachDocument(uri, DocumentType.PHOTO, onCompleted)
            }
        }.onFailure {
            scope.launch {
                snackbarHostState.showSnackbar(context.getString(R.string.camera_launch_failed))
            }
        }
    }

    val launchCamera: () -> Unit = {
        val currentlyAttaching = (uiState as? ItemDetailUiState.Ready)?.isAttaching == true
        if (pendingCameraPath == null && !currentlyAttaching) {
            try {
                CameraCaptureFiles.launch(context) { capture ->
                    pendingCameraPath = capture.path
                    takePhotoLauncher.launch(capture.contentUri)
                }
            } catch (_: Exception) {
                pendingCameraPath = null
                scope.launch {
                    snackbarHostState.showSnackbar(context.getString(R.string.camera_launch_failed))
                }
            }
        }
    }

    val openExternal: (DocumentEntity) -> Unit = { doc ->
        scope.launch {
            try {
                val fileUri = viewModel.getShareableUri(doc.sha256)
                val safeMime = resolveSafeExternalMimeType(doc.mimeType)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(fileUri, safeMime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(intent, "Open ${doc.displayName}"))
            } catch (_: ActivityNotFoundException) {
                snackbarHostState.showSnackbar(context.getString(R.string.detail_no_app_open_mime, doc.mimeType))
            } catch (e: Exception) {
                snackbarHostState.showSnackbar(
                    e.message ?: context.getString(R.string.detail_open_doc_failed)
                )
            }
        }
    }

    val readyState = uiState as? ItemDetailUiState.Ready
    val detailContext = LocalContext.current
    LaunchedEffect(readyState?.statusMessage) {
        val msg = readyState?.statusMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(localizedStatusMessage(detailContext, msg))
            viewModel.consumeStatusMessage()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            KeepwiseTopBar(
                title = readyState?.assetWithDocuments?.asset?.name
                    ?: stringResource(R.string.item_detail_title),
                subtitle = readyState?.assetWithDocuments?.asset?.category?.let { localizedCategoryLabel(it) },
                onNavigateBack = onNavigateBack,
                actions = {
                    if (readyState != null) {
                        IconButton(
                            onClick = { onEditAssetClick(readyState.assetWithDocuments.asset.id) },
                            modifier = Modifier.testTag("edit_asset_button")
                        ) {
                            Icon(
                                imageVector = KeepwiseIcons.Edit,
                                contentDescription = stringResource(R.string.action_edit_item),
                                modifier = Modifier.size(KeepwiseIconSizes.Inline)
                            )
                        }
                        Button(
                            onClick = { showDeleteAssetDialog = true },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = LocalKeepwiseColors.current.destructive,
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier
                                .padding(end = 8.dp)
                                .heightIn(min = 36.dp)
                                .testTag("delete_asset_button")
                        ) {
                            Icon(
                                imageVector = KeepwiseIcons.Delete,
                                contentDescription = stringResource(R.string.action_delete_item),
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.dialog_delete_confirm),
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            when (val state = uiState) {
                is ItemDetailUiState.Loading -> LoadingStateView(message = stringResource(R.string.detail_loading))
                is ItemDetailUiState.Error -> ErrorStateView(message = localizedStatusMessage(state.message))
                is ItemDetailUiState.NotFound -> EmptyStateView(
                    title = stringResource(R.string.detail_unavailable_title),
                    message = stringResource(R.string.detail_unavailable_message),
                    showArtwork = false
                )
                is ItemDetailUiState.Ready -> {
                    val asset = state.assetWithDocuments.asset
                    val documents = state.assetWithDocuments.documents

                    LazyColumn(
                        modifier = Modifier
                            .widthIn(max = 720.dp)
                            .fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        item(key = "hero_asset") {
                            AssetHeroDetailCard(
                                asset = asset,
                                expiringThresholdDays = state.expiringThresholdDays
                            )
                        }

                        item(key = "specs_card") {
                            AssetSpecificationsCard(
                                asset = asset,
                                onCopySerial = { serial ->
                                    clipboard.setText(AnnotatedString(serial))
                                    scope.launch {
                                        snackbarHostState.showSnackbar(context.getString(R.string.detail_serial_copied))
                                    }
                                }
                            )
                        }

                        item(key = "docs_controls") {
                            DocumentAttachControlsCard(
                                selectedDocType = selectedDocType,
                                onSelectDocType = { selectedDocType = it },
                                isAttaching = state.isAttaching,
                                isCameraPending = pendingCameraPath != null,
                                documentCount = documents.size,
                                onTakePhoto = launchCamera,
                                onAttachSafFile = {
                                    safDocumentLauncher.launch(
                                        arrayOf("application/pdf", "image/*", "text/plain", "*/*")
                                    )
                                },
                                onAttachPhoto = {
                                    photoPickerLauncher.launch(
                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                    )
                                }
                            )
                        }

                        if (documents.isEmpty()) {
                            item(key = "no_docs") {
                                Surface(
                                    shape = MaterialTheme.shapes.medium,
                                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier.padding(20.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            imageVector = KeepwiseIcons.AttachFile,
                                            contentDescription = null,
                                            tint = KeepwiseComponentStyles.accentColor,
                                            modifier = Modifier.size(KeepwiseIconSizes.Leading)
                                        )
                                        Text(
                                            text = stringResource(R.string.detail_no_docs_title),
                                            style = MaterialTheme.typography.titleSmall
                                        )
                                        Text(
                                            text = stringResource(R.string.detail_no_docs_desc),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        } else {
                            items(documents, key = { it.id }) { doc ->
                                StoredDocumentCard(
                                    document = doc,
                                    localFile = viewModel.resolveLocalFile(doc.sha256),
                                    integrityResult = state.integrityResults[doc.id],
                                    onInspect = { inspectedDocument = doc },
                                    onVerify = { viewModel.verifyDocumentIntegrity(doc) },
                                    onOpenExternal = { openExternal(doc) },
                                    onRequestDelete = { documentPendingDeletion = doc }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showDeleteAssetDialog && readyState != null) {
        val asset = readyState.assetWithDocuments.asset
        DeleteItemConfirmationDialog(
            itemName = asset.name,
            onConfirm = {
                showDeleteAssetDialog = false
                viewModel.deleteAsset(onDeleted = onNavigateBack)
            },
            onDismiss = { showDeleteAssetDialog = false }
        )
    }

    documentPendingDeletion?.let { doc ->
        AlertDialog(
            onDismissRequest = { documentPendingDeletion = null },
            title = { Text(stringResource(R.string.dialog_remove_doc_title)) },
            text = {
                Text(stringResource(R.string.dialog_remove_doc_message, doc.displayName))
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteDocument(doc.id)
                        documentPendingDeletion = null
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = LocalKeepwiseColors.current.destructive,
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(stringResource(R.string.action_remove))
                }
            },
            dismissButton = {
                TextButton(onClick = { documentPendingDeletion = null }) {
                    Text(stringResource(R.string.dialog_cancel))
                }
            }
        )
    }

    inspectedDocument?.let { doc ->
        val localFile = viewModel.resolveLocalFile(doc.sha256)
        val integrity = readyState?.integrityResults?.get(doc.id)
        DocumentInspectDialog(
            document = doc,
            localFile = localFile,
            integrityResult = integrity,
            onDismiss = { inspectedDocument = null },
            onVerify = { viewModel.verifyDocumentIntegrity(doc) },
            onCopyHash = {
                clipboard.setText(AnnotatedString(doc.sha256))
                scope.launch { snackbarHostState.showSnackbar(context.getString(R.string.detail_serial_copied)) }
            },
            onOpenExternal = { openExternal(doc) }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AssetHeroDetailCard(
    asset: AssetEntity,
    expiringThresholdDays: Int
) {
    val progress = KeepwiseFormatters.warrantyProgress(
        purchaseDateMillis = asset.purchaseDateMillis,
        warrantyExpiryMillis = asset.warrantyExpiryMillis
    )

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = categoryIconFor(asset.category),
                        contentDescription = localizedCategoryLabel(asset.category),
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(28.dp)
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = asset.name,
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    val categoryDisplay = localizedCategoryLabel(asset.category)
                    val subtitle = listOf(asset.brand, asset.modelNumber)
                        .filter { it.isNotBlank() }
                        .joinToString(" · ")
                        .ifBlank { categoryDisplay }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FlowRow(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (asset.expiryDateEpochDay != null) {
                        ExpiryStatusBadge(expiryDateEpochDay = asset.expiryDateEpochDay)
                    }
                    if (asset.warrantyExpiryMillis != null || asset.expiryDateEpochDay == null) {
                        WarrantyStatusBadge(
                            warrantyExpiryMillis = asset.warrantyExpiryMillis,
                            expiringThresholdDays = expiringThresholdDays
                        )
                    }
                }

                if (asset.purchasePrice != null) {
                    Text(
                        text = KeepwiseFormatters.formatCurrency(asset.purchasePrice, asset.currencyCode),
                        style = KeepwiseMonoLarge,
                        color = KeepwiseComponentStyles.accentColor,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }

            if (progress != null) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.detail_purchased_on, KeepwiseFormatters.formatDate(asset.purchaseDateMillis)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = stringResource(R.string.detail_ends_on, KeepwiseFormatters.formatDate(asset.warrantyExpiryMillis)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(7.dp)
                            .clip(RoundedCornerShape(999.dp)),
                        color = if (progress >= 1f) {
                            LocalKeepwiseColors.current.warrantyExpired
                        } else {
                            KeepwiseComponentStyles.accentColor
                        },
                        trackColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun AssetSpecificationsCard(
    asset: AssetEntity,
    onCopySerial: (String) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = stringResource(R.string.detail_section_specs),
                style = MaterialTheme.typography.labelMedium,
                color = KeepwiseComponentStyles.accentColor
            )

            val fieldConfig = localizedFieldConfig(asset.category)
            SpecRow(label = stringResource(R.string.form_label_category), value = localizedCategoryLabel(asset.category))
            if (asset.expiryDateEpochDay != null) {
                val countdownDays = KeepwiseFormatters.daysUntilExpiry(asset.expiryDateEpochDay)
                SpecRow(
                    label = stringResource(R.string.form_label_expiry_date),
                    value = "${KeepwiseFormatters.formatEpochDay(asset.expiryDateEpochDay)} (${localizedExpiryCountdownDays(countdownDays)})"
                )
            }
            if (asset.quantity > 0.0) {
                val qtyStr = if (asset.quantity % 1.0 == 0.0) asset.quantity.toLong().toString() else asset.quantity.toString()
                SpecRow(label = stringResource(R.string.form_label_quantity), value = "$qtyStr ${localizedUnitLabel(asset.unit)}")
            }
            if (asset.roomLocation.isNotBlank()) {
                SpecRow(label = stringResource(R.string.form_label_location), value = asset.roomLocation)
            }
            if (asset.modelNumber.isNotBlank()) {
                SpecRow(label = fieldConfig.primaryFieldLabel, value = asset.modelNumber)
            }
            if (asset.serialNumber.isNotBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = fieldConfig.secondaryFieldLabel ?: stringResource(R.string.detail_serial_fallback),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = asset.serialNumber,
                            style = KeepwiseMonoMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    IconButton(onClick = { onCopySerial(asset.serialNumber) }) {
                        Icon(
                            imageVector = KeepwiseIcons.Copy,
                            contentDescription = stringResource(R.string.cd_copy_serial),
                            tint = KeepwiseComponentStyles.accentColor,
                            modifier = Modifier.size(KeepwiseIconSizes.Inline)
                        )
                    }
                }
            }
            if (asset.retailer.isNotBlank()) {
                SpecRow(label = stringResource(R.string.form_label_purchased_from), value = asset.retailer)
            }
            SpecRow(
                label = stringResource(R.string.form_label_purchase_date),
                value = asset.purchaseDateMillis?.let { KeepwiseFormatters.formatDate(it) } ?: stringResource(R.string.date_not_set)
            )
            SpecRow(
                label = stringResource(R.string.form_label_warranty_expiry),
                value = asset.warrantyExpiryMillis?.let { KeepwiseFormatters.formatDate(it) } ?: stringResource(R.string.date_not_set)
            )
            if (asset.notes.isNotBlank()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text(
                    text = stringResource(R.string.form_label_notes),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = asset.notes,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun SpecRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .weight(0.42f)
                .padding(end = 12.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(0.58f)
        )
    }
}

@Composable
private fun DocumentAttachControlsCard(
    selectedDocType: DocumentType,
    onSelectDocType: (DocumentType) -> Unit,
    isAttaching: Boolean,
    isCameraPending: Boolean = false,
    documentCount: Int,
    onTakePhoto: () -> Unit,
    onAttachSafFile: () -> Unit,
    onAttachPhoto: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.detail_attached_docs_header, documentCount),
                    style = MaterialTheme.typography.labelMedium,
                    color = KeepwiseComponentStyles.accentColor
                )
                if (isAttaching) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp
                    )
                }
            }

            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                items(DocumentType.entries) { type ->
                    FilterChip(
                        selected = selectedDocType == type,
                        onClick = { onSelectDocType(type) },
                        label = { Text(localizedDocumentTypeLabel(type)) },
                        colors = KeepwiseComponentStyles.filterChipColors()
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onTakePhoto,
                    enabled = !isAttaching && !isCameraPending,
                    colors = KeepwiseComponentStyles.outlinedButtonColors(),
                    border = KeepwiseComponentStyles.outlinedButtonBorder(enabled = !isAttaching && !isCameraPending),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("attach_camera_button"),
                    shape = KeepwiseComponentStyles.buttonShape(compact = true),
                    contentPadding = PaddingValues(horizontal = 4.dp)
                ) {
                    Icon(
                        imageVector = KeepwiseIcons.Camera,
                        contentDescription = null,
                        tint = KeepwiseComponentStyles.accentColor,
                        modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                    )
                    Spacer(modifier = Modifier.size(4.dp))
                    Text(stringResource(R.string.action_camera), maxLines = 1)
                }

                OutlinedButton(
                    onClick = onAttachPhoto,
                    enabled = !isAttaching,
                    colors = KeepwiseComponentStyles.outlinedButtonColors(),
                    border = KeepwiseComponentStyles.outlinedButtonBorder(enabled = !isAttaching),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("attach_photo_button"),
                    shape = KeepwiseComponentStyles.buttonShape(compact = true),
                    contentPadding = PaddingValues(horizontal = 4.dp)
                ) {
                    Icon(
                        imageVector = KeepwiseIcons.PhotoLibrary,
                        contentDescription = null,
                        tint = KeepwiseComponentStyles.accentColor,
                        modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                    )
                    Spacer(modifier = Modifier.size(4.dp))
                    Text(stringResource(R.string.action_gallery), maxLines = 1)
                }

                Button(
                    onClick = onAttachSafFile,
                    enabled = !isAttaching,
                    colors = KeepwiseComponentStyles.primaryButtonColors(),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("attach_saf_button"),
                    shape = KeepwiseComponentStyles.buttonShape(compact = true),
                    contentPadding = PaddingValues(horizontal = 4.dp)
                ) {
                    Icon(
                        imageVector = KeepwiseIcons.AttachFile,
                        contentDescription = null,
                        modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                    )
                    Spacer(modifier = Modifier.size(4.dp))
                    Text(stringResource(R.string.action_doc_short), maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun StoredDocumentCard(
    document: DocumentEntity,
    localFile: File?,
    integrityResult: IntegrityCheckResult?,
    onInspect: () -> Unit,
    onVerify: () -> Unit,
    onOpenExternal: () -> Unit,
    onRequestDelete: () -> Unit
) {
    val isImage = document.mimeType.startsWith("image/", ignoreCase = true)
    val isPdf = document.mimeType.equals("application/pdf", ignoreCase = true)
    val docType = DocumentType.fromNameOrDefault(document.docType)
    val semanticColors = LocalKeepwiseColors.current
    val thumbSize = 56.dp

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onInspect)
            .testTag("document_card_${document.id}"),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isImage && localFile != null) {
                    AsyncImage(
                        model = localFile,
                        contentDescription = document.displayName,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(thumbSize)
                            .clip(RoundedCornerShape(10.dp))
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(thumbSize)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.secondaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (isPdf) KeepwiseIcons.Pdf else KeepwiseIcons.Document,
                            contentDescription = document.displayName,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = document.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${localizedDocumentTypeLabel(docType)} · ${KeepwiseFormatters.formatFileSize(document.sizeBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(R.string.detail_doc_added_format, KeepwiseFormatters.formatDate(document.addedAtMillis)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (integrityResult != null && integrityResult !is IntegrityCheckResult.Verified) {
                    Icon(
                        imageVector = KeepwiseIcons.Warning,
                        contentDescription = stringResource(R.string.cd_damaged_file),
                        tint = semanticColors.warrantyExpired,
                        modifier = Modifier.size(KeepwiseIconSizes.Leading)
                    )
                }
            }

            val isDamagedOrMissing = integrityResult is IntegrityCheckResult.Missing ||
                integrityResult is IntegrityCheckResult.HashMismatch ||
                integrityResult is IntegrityCheckResult.SizeMismatch

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isDamagedOrMissing) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.testTag("verify_doc_${document.id}")
                    ) {
                        Icon(
                            imageVector = KeepwiseIcons.Warning,
                            contentDescription = stringResource(R.string.cd_warning),
                            tint = semanticColors.warrantyExpired,
                            modifier = Modifier.size(KeepwiseIconSizes.Small)
                        )
                        Text(
                            text = stringResource(
                                if (integrityResult is IntegrityCheckResult.Missing) {
                                    R.string.detail_doc_file_missing
                                } else {
                                    R.string.detail_doc_file_damaged
                                }
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = semanticColors.warrantyExpired
                        )
                    }
                }

                Spacer(modifier = Modifier.weight(1f))

                TextButton(
                    onClick = onOpenExternal,
                    enabled = !isDamagedOrMissing,
                    modifier = Modifier.testTag("open_doc_${document.id}")
                ) {
                    Icon(
                        imageVector = KeepwiseIcons.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(KeepwiseIconSizes.Small)
                    )
                    Spacer(modifier = Modifier.size(4.dp))
                    Text(stringResource(R.string.detail_doc_open))
                }

                IconButton(
                    onClick = onRequestDelete,
                    modifier = Modifier.testTag("delete_doc_${document.id}")
                ) {
                    Icon(
                        imageVector = KeepwiseIcons.Delete,
                        contentDescription = stringResource(R.string.cd_delete_document),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(KeepwiseIconSizes.Inline)
                    )
                }
            }
        }
    }
}

@Composable
private fun DocumentInspectDialog(
    document: DocumentEntity,
    localFile: File?,
    integrityResult: IntegrityCheckResult?,
    onDismiss: () -> Unit,
    onVerify: () -> Unit,
    onCopyHash: () -> Unit,
    onOpenExternal: () -> Unit
) {
    val isImage = document.mimeType.startsWith("image/", ignoreCase = true)
    val semanticColors = LocalKeepwiseColors.current
    val isDamagedOrMissing = integrityResult is IntegrityCheckResult.Missing ||
        integrityResult is IntegrityCheckResult.HashMismatch ||
        integrityResult is IntegrityCheckResult.SizeMismatch

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = document.displayName,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (isImage && localFile != null) {
                    AsyncImage(
                        model = localFile,
                        contentDescription = document.displayName,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 240.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                    )
                }

                SpecRow(stringResource(R.string.inspect_doc_type), localizedDocumentTypeLabel(DocumentType.fromNameOrDefault(document.docType)))
                SpecRow(stringResource(R.string.inspect_doc_mime), document.mimeType)
                SpecRow(stringResource(R.string.inspect_doc_size), KeepwiseFormatters.formatFileSize(document.sizeBytes))
                SpecRow(stringResource(R.string.inspect_doc_added), KeepwiseFormatters.formatDateTime(document.addedAtMillis))

                if (isDamagedOrMissing) {
                    val label = when (integrityResult) {
                        is IntegrityCheckResult.Missing -> stringResource(R.string.inspect_doc_missing_disk)
                        is IntegrityCheckResult.HashMismatch -> stringResource(R.string.inspect_doc_corrupted)
                        is IntegrityCheckResult.SizeMismatch -> stringResource(R.string.inspect_doc_size_mismatch)
                    }
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        color = semanticColors.warrantyExpired
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onOpenExternal,
                enabled = !isDamagedOrMissing
            ) {
                Text(stringResource(R.string.action_open_external))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.about_close))
            }
        }
    )
}
