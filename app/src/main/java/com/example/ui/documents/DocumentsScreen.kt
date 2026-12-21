package com.example.ui.documents

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.example.R
import com.example.data.storage.DocumentStorageManager
import com.example.domain.model.KeepwiseFormatters
import com.example.ui.components.EmptyStateView
import com.example.ui.components.ErrorStateView
import com.example.ui.components.KeepwiseTopBar
import com.example.ui.components.LoadingStateView
import com.example.ui.components.localizedDocumentTypeLabel
import com.example.ui.dashboard.DashboardUiState
import com.example.ui.dashboard.DashboardViewModel
import com.example.ui.dashboard.documentIconFor
import com.example.ui.theme.KeepwiseIcons

@Composable
fun DocumentsScreen(
    viewModel: DashboardViewModel,
    onNavigateBack: () -> Unit,
    onItemClick: (String) -> Unit,
    fileManager: DocumentStorageManager? = null
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val storageManager = remember(fileManager, context) { fileManager ?: DocumentStorageManager(context) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            KeepwiseTopBar(
                title = stringResource(R.string.documents_title),
                subtitle = stringResource(R.string.documents_subtitle),
                onNavigateBack = onNavigateBack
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
                is DashboardUiState.Loading -> LoadingStateView(message = stringResource(R.string.documents_loading))
                is DashboardUiState.Error -> ErrorStateView(message = state.message)
                is DashboardUiState.Ready -> {
                    val allDocs = state.rawAssets.flatMap { item ->
                        item.documents.map { doc -> doc to item.asset }
                    }
                    val totalBytes = allDocs.sumOf { it.first.sizeBytes }

                    LazyColumn(
                        modifier = Modifier
                            .widthIn(max = 720.dp)
                            .fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        item(key = "docs_summary") {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("documents_summary_card")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(16.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(end = 12.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text(
                                            text = stringResource(R.string.documents_section_header),
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Text(
                                            text = stringResource(R.string.documents_file_count, allDocs.size),
                                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(MaterialTheme.colorScheme.surfaceVariant)
                                            .padding(horizontal = 10.dp, vertical = 6.dp)
                                    ) {
                                        Text(
                                            text = KeepwiseFormatters.formatFileSize(totalBytes),
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                        }

                        if (allDocs.isEmpty()) {
                            item(key = "empty_docs") {
                                EmptyStateView(
                                    title = stringResource(R.string.documents_empty_title),
                                    message = stringResource(R.string.documents_empty_message),
                                    showArtwork = false
                                )
                            }
                        } else {
                            items(allDocs, key = { it.first.id }) { (doc, parentAsset) ->
                                Surface(
                                    onClick = { onItemClick(parentAsset.id) },
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surface,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("doc_item_${doc.id}")
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        val isImage = doc.mimeType.startsWith("image/", ignoreCase = true)
                                        val isPdf = doc.mimeType.equals("application/pdf", ignoreCase = true)
                                        val localFile = remember(doc.sha256) {
                                            storageManager.resolveSafeStoredFile(doc.sha256).takeIf { it.exists() }
                                        }
                                        var thumbnailFailed by remember(doc.sha256, localFile) { mutableStateOf(false) }
                                        val showImageThumbnail = isImage && localFile != null && !thumbnailFailed
                                        val thumbShape = RoundedCornerShape(8.dp)
                                        Box(
                                            modifier = Modifier
                                                .size(44.dp)
                                                .clip(thumbShape)
                                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                                .testTag(
                                                    if (showImageThumbnail) "doc_thumbnail_image_${doc.id}"
                                                    else "doc_thumbnail_icon_${doc.id}"
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (showImageThumbnail) {
                                                AsyncImage(
                                                    model = localFile,
                                                    contentDescription = doc.displayName,
                                                    contentScale = ContentScale.Crop,
                                                    onError = { thumbnailFailed = true },
                                                    modifier = Modifier.fillMaxSize()
                                                )
                                            } else {
                                                Icon(
                                                    imageVector = if (isPdf) KeepwiseIcons.Pdf else documentIconFor(doc.docType),
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.size(20.dp)
                                                )
                                            }
                                        }

                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = doc.displayName,
                                                style = MaterialTheme.typography.titleMedium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = "${parentAsset.name} · ${KeepwiseFormatters.formatFileSize(doc.sizeBytes)} · ${KeepwiseFormatters.formatDate(doc.addedAtMillis)}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }

                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(MaterialTheme.colorScheme.primaryContainer)
                                                .padding(horizontal = 7.dp, vertical = 3.dp)
                                        ) {
                                            Text(
                                                text = localizedDocumentTypeLabel(doc.docType),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                maxLines = 1
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
