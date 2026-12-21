package com.example.ui.detail

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.db.AssetWithDocuments
import com.example.data.db.DocumentEntity
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepository
import com.example.data.storage.DocumentStorageManager
import com.example.data.storage.IntegrityCheckResult
import com.example.domain.model.DocumentType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import java.io.File

sealed interface ItemDetailUiState {
    data object Loading : ItemDetailUiState
    data object NotFound : ItemDetailUiState
    data class Error(val message: String) : ItemDetailUiState
    data class Ready(
        val assetWithDocuments: AssetWithDocuments,
        val expiringThresholdDays: Int,
        val integrityResults: Map<String, IntegrityCheckResult>,
        val isAttaching: Boolean,
        val statusMessage: String?,
        val assetDeleted: Boolean
    ) : ItemDetailUiState
}

private data class DetailTransientState(
    val integrityResults: Map<String, IntegrityCheckResult> = emptyMap(),
    val isAttaching: Boolean = false,
    val statusMessage: String? = null,
    val assetDeleted: Boolean = false
)

class ItemDetailViewModel(
    private val assetId: String,
    private val repository: AssetRepository,
    private val fileManager: DocumentStorageManager,
    private val preferences: KeepwisePreferences
) : ViewModel() {

    private val transientState = MutableStateFlow(DetailTransientState())

    val uiState: StateFlow<ItemDetailUiState> = combine(
        repository.observeAsset(assetId),
        preferences.settingsFlow,
        transientState
    ) { assetWithDocs, settings, transient ->
        if (transient.assetDeleted) {
            ItemDetailUiState.NotFound
        } else if (assetWithDocs == null) {
            ItemDetailUiState.NotFound
        } else {
            ItemDetailUiState.Ready(
                assetWithDocuments = assetWithDocs,
                expiringThresholdDays = settings.alertLeadDays,
                integrityResults = transient.integrityResults,
                isAttaching = transient.isAttaching,
                statusMessage = transient.statusMessage,
                assetDeleted = transient.assetDeleted
            )
        }
    }
        .catch { e ->
            emit(ItemDetailUiState.Error(e.message ?: "Unable to load item details."))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = ItemDetailUiState.Loading
        )

    init {
        viewModelScope.launch {
            repository.observeAsset(assetId).collect { assetWithDocs ->
                if (assetWithDocs != null) {
                    for (doc in assetWithDocs.documents) {
                        if (!transientState.value.integrityResults.containsKey(doc.id)) {
                            val result = repository.verifyDocumentIntegrity(doc)
                            transientState.update {
                                it.copy(integrityResults = it.integrityResults + (doc.id to result))
                            }
                        }
                    }
                }
            }
        }
    }

    fun attachDocument(uri: Uri, docType: DocumentType, onCompleted: () -> Unit = {}) {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            transientState.update { it.copy(isAttaching = true, statusMessage = null) }
            try {
                val doc = repository.attachDocument(assetId, uri, docType)
                transientState.update {
                    it.copy(
                        isAttaching = false,
                        integrityResults = it.integrityResults + (
                            doc.id to IntegrityCheckResult.Verified(doc.sha256, doc.sizeBytes)
                        ),
                        statusMessage = "Attached ${doc.displayName} (SHA-256 verified)"
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                transientState.update {
                    it.copy(
                        isAttaching = false,
                        statusMessage = e.message ?: "Unable to attach selected file."
                    )
                }
            } finally {
                runCatching(onCompleted)
            }
        }
    }

    fun verifyDocumentIntegrity(document: DocumentEntity) {
        viewModelScope.launch {
            val result = repository.verifyDocumentIntegrity(document)
            val feedback = when (result) {
                is IntegrityCheckResult.Verified -> "Integrity verified: SHA-256 matches."
                is IntegrityCheckResult.Missing -> "Warning: file missing from app storage."
                is IntegrityCheckResult.HashMismatch -> "Warning: SHA-256 mismatch detected!"
                is IntegrityCheckResult.SizeMismatch -> "Warning: file size mismatch detected!"
            }
            transientState.update {
                it.copy(
                    integrityResults = it.integrityResults + (document.id to result),
                    statusMessage = feedback
                )
            }
        }
    }

    fun deleteDocument(documentId: String) {
        viewModelScope.launch {
            try {
                repository.deleteDocument(documentId)
                transientState.update {
                    it.copy(
                        integrityResults = it.integrityResults - documentId,
                        statusMessage = "Document removed."
                    )
                }
            } catch (e: Exception) {
                transientState.update {
                    it.copy(statusMessage = e.message ?: "Failed to delete document.")
                }
            }
        }
    }

    fun deleteAsset(onDeleted: () -> Unit) {
        viewModelScope.launch {
            try {
                transientState.update { it.copy(assetDeleted = true) }
                repository.deleteAsset(assetId)
                onDeleted()
            } catch (e: Exception) {
                transientState.update {
                    it.copy(
                        assetDeleted = false,
                        statusMessage = e.message ?: "Failed to delete item."
                    )
                }
            }
        }
    }

    fun resolveLocalFile(sha256: String): File? {
        return try {
            fileManager.resolveSafeStoredFile(sha256).takeIf { it.exists() }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun getShareableUri(sha256: String): Uri {
        return repository.getDocumentFileUri(sha256)
    }

    fun consumeStatusMessage() {
        transientState.update { it.copy(statusMessage = null) }
    }

    companion object {
        fun factory(
            assetId: String,
            repository: AssetRepository,
            fileManager: DocumentStorageManager,
            preferences: KeepwisePreferences
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return ItemDetailViewModel(assetId, repository, fileManager, preferences) as T
            }
        }
    }
}
