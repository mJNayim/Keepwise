package com.example.ui.itemform

import android.net.Uri
import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.example.data.db.AssetEntity
import com.example.data.db.DocumentEntity
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepository
import com.example.data.storage.DocumentStorageManager
import com.example.domain.model.AssetCategories
import com.example.domain.model.BrandCatalog
import com.example.domain.model.CatalogNameSuggestion
import com.example.domain.model.DocumentType
import com.example.domain.model.KeepwiseFormatters
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ItemFormUiState(
    val isEditing: Boolean = false,
    val isLoading: Boolean = false,
    val isSaving: Boolean = false,
    val assetId: String = "",
    val createdAtMillis: Long = System.currentTimeMillis(),
    val name: String = "",
    val brand: String = "",
    val modelNumber: String = "",
    val serialNumber: String = "",
    val category: String = AssetCategories.PRESETS.first(),
    val isCustomCategory: Boolean = false,
    val customCategoryInput: String = "",
    val roomLocation: String = "",
    val purchaseDateMillis: Long? = null,
    val expiryDateEpochDay: Long? = null,
    val warrantyExpiryMillis: Long? = null,
    val quantityText: String = "1",
    val unit: String = AssetCategories.UNITS.first(),
    val purchasePriceText: String = "",
    val currencyCode: String = "BDT",
    val dateFormat: String = "dd/MM/yyyy",
    val retailer: String = "", // Displayed as "Purchased From"
    val notes: String = "",
    val nameError: String? = null,
    val categoryError: String? = null,
    val priceError: String? = null,
    val dateError: String? = null,
    val saveError: String? = null,
    val savedAssetId: String? = null,
    // Autocomplete & suggestions
    val previousNames: List<String> = emptyList(),
    val previousBrands: List<String> = emptyList(),
    val nameSuggestions: List<String> = emptyList(),
    val structuredNameSuggestions: List<CatalogNameSuggestion> = emptyList(),
    val brandSuggestions: List<String> = emptyList(),
    // Attachments
    val documents: List<DocumentEntity> = emptyList(),
    val isAttachingDocument: Boolean = false,
    val attachmentMessage: String? = null,
    val isArchived: Boolean = false,
    val externalNameVersion: Long = 0L
)

class ItemFormViewModel(
    private val repository: AssetRepository,
    private val editingAssetId: String?,
    private val fileManager: DocumentStorageManager? = null,
    private val preferences: KeepwisePreferences? = null,
    private val saveFailureMessage: String = "Unable to save item and its attachments. Please try again.",
    private val savedStateHandle: SavedStateHandle? = null
) : ViewModel() {

    private val stagedHashHolds = mutableListOf<String>()
    private val activeAttachJobs = mutableSetOf<Job>()
    private var pendingSavedAssetId: String? = null
    private var pendingAssetCreatedByDraft = false
    private var hasExplicitCurrencyOverride = false

    private val _uiState = MutableStateFlow(
        ItemFormUiState(
            isEditing = !editingAssetId.isNullOrBlank(),
            isLoading = !editingAssetId.isNullOrBlank()
        )
    )
    val uiState: StateFlow<ItemFormUiState> = _uiState.asStateFlow()

    init {
        if (!editingAssetId.isNullOrBlank()) {
            loadSuggestions()
            observeSettingsPreferences()
            loadExistingAsset(editingAssetId)
        } else {
            val restored = restoreDraftFromSavedState()
            if (!restored) {
                _uiState.update { it.copy(assetId = UUID.randomUUID().toString()) }
                persistDraftState()
            }
            loadSuggestions()
            observeSettingsPreferences()
        }
    }

    private fun observeSettingsPreferences() {
        val prefs = preferences ?: return
        viewModelScope.launch {
            prefs.settingsFlow.collect { settings ->
                val resolvedCurrency = settings.defaultCurrency.trim().ifBlank { "BDT" }.uppercase()
                val resolvedDateFormat = settings.dateFormat.trim().ifBlank { "dd/MM/yyyy" }
                _uiState.update { current ->
                    current.copy(
                        // Apply Settings currency only when creating a new item before the user picks one.
                        currencyCode = if (!current.isEditing && !hasExplicitCurrencyOverride) resolvedCurrency else current.currencyCode,
                        dateFormat = resolvedDateFormat
                    )
                }
            }
        }
    }

    private fun loadSuggestions() {
        viewModelScope.launch {
            try {
                val names = repository.getDistinctNames()
                val brands = repository.getDistinctBrands()
                _uiState.update { current ->
                    val refreshedStructured = if (current.structuredNameSuggestions.isNotEmpty() && current.name.isNotBlank()) {
                        BrandCatalog.getStructuredNameSuggestions(current.name, names, current.category)
                    } else {
                        current.structuredNameSuggestions
                    }
                    val refreshedBrands = if (current.brandSuggestions.isNotEmpty() && current.brand.isNotBlank()) {
                        BrandCatalog.getBrandSuggestions(current.category, current.brand, brands)
                    } else {
                        current.brandSuggestions
                    }
                    current.copy(
                        previousNames = names,
                        previousBrands = brands,
                        structuredNameSuggestions = refreshedStructured,
                        nameSuggestions = refreshedStructured.map { it.displayLabel },
                        brandSuggestions = refreshedBrands
                    )
                }
            } catch (_: Exception) {}
        }
    }

    private fun loadExistingAsset(assetId: String) {
        viewModelScope.launch {
            try {
                val assetWithDocs = repository.getAsset(assetId)
                val existing = assetWithDocs?.asset
                val docs = assetWithDocs?.documents ?: emptyList()
                if (existing != null) {
                    val isPreset = AssetCategories.PRESETS.any { it.equals(existing.category, ignoreCase = true) }
                    _uiState.update {
                        it.copy(
                            isEditing = true,
                            isLoading = false,
                            assetId = existing.id,
                            createdAtMillis = existing.createdAtMillis,
                            name = existing.name,
                            brand = existing.brand,
                            modelNumber = existing.modelNumber,
                            serialNumber = existing.serialNumber,
                            category = existing.category,
                            isCustomCategory = existing.category.equals("Other", ignoreCase = true),
                            customCategoryInput = if (!isPreset && !existing.category.equals("Other", ignoreCase = true)) existing.category else "",
                            roomLocation = existing.roomLocation,
                            purchaseDateMillis = existing.purchaseDateMillis,
                            expiryDateEpochDay = existing.expiryDateEpochDay,
                            warrantyExpiryMillis = existing.warrantyExpiryMillis,
                            quantityText = if (existing.quantity % 1.0 == 0.0) existing.quantity.toLong().toString() else existing.quantity.toString(),
                            unit = existing.unit.ifBlank { AssetCategories.UNITS.first() },
                            purchasePriceText = existing.purchasePrice?.let { price ->
                                if (price % 1.0 == 0.0) price.toLong().toString() else price.toString()
                            }.orEmpty(),
                            currencyCode = existing.currencyCode.trim().ifBlank { "BDT" }.uppercase(),
                            retailer = existing.retailer,
                            notes = existing.notes,
                            documents = docs,
                            isArchived = existing.isArchived,
                            externalNameVersion = it.externalNameVersion + 1L
                        )
                    }
                } else {
                    _uiState.update { it.copy(isLoading = false, saveError = "Item not found.") }
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(isLoading = false, saveError = e.message ?: "Unable to load item.")
                }
            }
        }
    }

    fun onNameChanged(value: String) {
        _uiState.update { current ->
            val structured = BrandCatalog.getStructuredNameSuggestions(
                query = value,
                previousNames = current.previousNames,
                category = current.category
            )
            current.copy(
                name = value,
                nameError = null,
                structuredNameSuggestions = structured,
                nameSuggestions = structured.map { it.displayLabel }
            )
        }
        persistDraftState()
    }

    fun onNameSuggestionSelected(suggestion: CatalogNameSuggestion) {
        _uiState.update { current ->
            val resolvedCategory = suggestion.category.takeIf { it.isNotBlank() } ?: current.category
            val isOther = resolvedCategory.equals("Other", ignoreCase = true)
            val resolvedBrand = suggestion.brandName.takeIf { it.isNotBlank() } ?: current.brand
            current.copy(
                name = suggestion.productName,
                brand = resolvedBrand,
                category = resolvedCategory,
                isCustomCategory = isOther,
                categoryError = if (suggestion.category.isNotBlank()) null else current.categoryError,
                structuredNameSuggestions = emptyList(),
                nameSuggestions = emptyList(),
                brandSuggestions = emptyList(),
                nameError = null,
                externalNameVersion = current.externalNameVersion + 1L
            )
        }
        persistDraftState()
    }

    fun onNameSuggestionSelected(name: String) {
        val matched = _uiState.value.structuredNameSuggestions
            .firstOrNull { it.displayLabel.equals(name, ignoreCase = true) }
            ?: BrandCatalog.getStructuredNameSuggestions(
                query = name,
                previousNames = _uiState.value.previousNames,
                category = _uiState.value.category
            ).firstOrNull { it.displayLabel.equals(name, ignoreCase = true) }
        if (matched != null) {
            onNameSuggestionSelected(matched)
        } else {
            _uiState.update {
                it.copy(
                    name = name,
                    structuredNameSuggestions = emptyList(),
                    nameSuggestions = emptyList(),
                    nameError = null,
                    externalNameVersion = it.externalNameVersion + 1L
                )
            }
            persistDraftState()
        }
    }

    fun onBrandChanged(value: String) {
        _uiState.update { current ->
            val suggestions = BrandCatalog.getBrandSuggestions(current.category, value, current.previousBrands)
            current.copy(brand = value, brandSuggestions = suggestions)
        }
        persistDraftState()
    }

    fun onBrandSuggestionSelected(brand: String) {
        _uiState.update { it.copy(brand = brand, brandSuggestions = emptyList()) }
        persistDraftState()
    }

    fun onModelNumberChanged(value: String) {
        _uiState.update { it.copy(modelNumber = value) }
        persistDraftState()
    }

    fun onSerialNumberChanged(value: String) {
        _uiState.update { it.copy(serialNumber = value) }
        persistDraftState()
    }

    fun onRoomLocationChanged(value: String) {
        _uiState.update { it.copy(roomLocation = value) }
        persistDraftState()
    }

    fun onRetailerChanged(value: String) {
        _uiState.update { it.copy(retailer = value) }
        persistDraftState()
    }

    fun onNotesChanged(value: String) {
        _uiState.update { it.copy(notes = value) }
        persistDraftState()
    }

    fun onCurrencySelected(code: String) {
        hasExplicitCurrencyOverride = true
        _uiState.update { it.copy(currencyCode = code) }
        persistDraftState()
    }

    fun onPriceChanged(value: String) {
        val filtered = value.filter { it.isDigit() || it == '.' }
        _uiState.update { it.copy(purchasePriceText = filtered, priceError = null) }
        persistDraftState()
    }

    fun onCategorySelected(category: String) {
        val isOther = category.equals("Other", ignoreCase = true)
        _uiState.update { current ->
            val brandSuggestions = if (current.brand.isNotBlank()) {
                BrandCatalog.getBrandSuggestions(category, current.brand, current.previousBrands)
            } else {
                emptyList()
            }
            val structuredNames = if (current.name.isNotBlank()) {
                BrandCatalog.getStructuredNameSuggestions(current.name, current.previousNames, category)
            } else {
                emptyList()
            }
            current.copy(
                category = category,
                isCustomCategory = isOther,
                categoryError = null,
                structuredNameSuggestions = structuredNames,
                nameSuggestions = structuredNames.map { it.displayLabel },
                brandSuggestions = brandSuggestions
            )
        }
        persistDraftState()
    }

    fun onCustomCategoryChanged(value: String) {
        _uiState.update { it.copy(customCategoryInput = value, categoryError = null) }
        persistDraftState()
    }

    fun onPurchaseDateSelected(millis: Long?) {
        _uiState.update { it.copy(purchaseDateMillis = millis, dateError = null) }
        persistDraftState()
    }

    fun onWarrantyExpirySelected(millis: Long?) {
        _uiState.update { it.copy(warrantyExpiryMillis = millis, dateError = null) }
        persistDraftState()
    }

    fun onExpiryEpochDaySelected(epochDay: Long?) {
        _uiState.update { it.copy(expiryDateEpochDay = epochDay) }
        persistDraftState()
    }

    fun onQuantityChanged(value: String) {
        val filtered = value.filter { it.isDigit() || it == '.' }
        _uiState.update { it.copy(quantityText = filtered) }
        persistDraftState()
    }

    fun onUnitSelected(unit: String) {
        _uiState.update { it.copy(unit = unit) }
        persistDraftState()
    }

    fun applyExpiryDaysPreset(days: Int) {
        val targetDate = LocalDate.now(ZoneId.systemDefault()).plusDays(days.toLong())
        _uiState.update { it.copy(expiryDateEpochDay = targetDate.toEpochDay()) }
        persistDraftState()
    }

    fun applyWarrantyMonthsPreset(months: Int) {
        val base = _uiState.value.purchaseDateMillis ?: System.currentTimeMillis()
        val computedExpiry = KeepwiseFormatters.addMonthsToDate(base, months)
        _uiState.update {
            it.copy(
                purchaseDateMillis = it.purchaseDateMillis ?: base,
                warrantyExpiryMillis = computedExpiry,
                dateError = null
            )
        }
        persistDraftState()
    }

    fun attachDocument(uri: Uri, docType: DocumentType, onCompleted: () -> Unit = {}) {
        val job = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            _uiState.update { it.copy(isAttachingDocument = true, attachmentMessage = null) }
            var acquiredHoldSha256: String? = null
            try {
                val current = _uiState.value
                val targetAssetId = current.assetId.ifBlank { UUID.randomUUID().toString() }
                if (current.assetId.isBlank()) {
                    _uiState.update { it.copy(assetId = targetAssetId) }
                }

                if (current.isEditing) {
                    val doc = repository.attachDocument(targetAssetId, uri, docType)
                    _uiState.update {
                        it.copy(
                            isAttachingDocument = false,
                            documents = it.documents + doc,
                            attachmentMessage = "Attached ${doc.displayName}."
                        )
                    }
                } else {
                    if (fileManager != null) {
                        val imported = fileManager.importFromUri(uri, acquireHold = true) { sha ->
                            acquiredHoldSha256 = sha
                        }
                        val stagedDoc = DocumentEntity(
                            id = UUID.randomUUID().toString(),
                            assetId = targetAssetId,
                            displayName = imported.displayName,
                            mimeType = imported.mimeType,
                            sha256 = imported.sha256,
                            sizeBytes = imported.sizeBytes,
                            docType = docType.name,
                            addedAtMillis = System.currentTimeMillis()
                        )
                        stagedHashHolds += imported.sha256
                        acquiredHoldSha256 = null
                        _uiState.update {
                            it.copy(
                                isAttachingDocument = false,
                                documents = it.documents + stagedDoc,
                                attachmentMessage = "Attached ${stagedDoc.displayName}."
                            )
                        }
                        persistDraftState()
                    } else {
                        val doc = repository.attachDocument(targetAssetId, uri, docType)
                        _uiState.update {
                            it.copy(
                                isAttachingDocument = false,
                                documents = it.documents + doc,
                                attachmentMessage = "Attached ${doc.displayName}."
                            )
                        }
                        persistDraftState()
                    }
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    _uiState.update { it.copy(isAttachingDocument = false) }
                    acquiredHoldSha256?.let { sha ->
                        fileManager?.releaseHashHold(sha)
                        runCatching { repository.cleanupOrphanAttachmentFiles(listOf(sha)) }
                    }
                }
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isAttachingDocument = false,
                        attachmentMessage = e.message ?: "Failed to attach document."
                    )
                }
            } finally {
                runCatching(onCompleted)
            }
        }
        activeAttachJobs += job
        job.invokeOnCompletion { activeAttachJobs.remove(job) }
    }

    fun removeDocument(documentId: String) {
        viewModelScope.launch {
            try {
                val current = _uiState.value
                val removed = current.documents.firstOrNull { it.id == documentId }
                if (current.isEditing) {
                    repository.deleteDocument(documentId)
                    _uiState.update {
                        it.copy(
                            documents = it.documents.filter { doc -> doc.id != documentId },
                            attachmentMessage = "Document removed."
                        )
                    }
                } else if (removed != null) {
                    _uiState.update {
                        it.copy(
                            documents = it.documents.filter { doc -> doc.id != documentId },
                            attachmentMessage = "Document removed."
                        )
                    }
                    val holdIndex = stagedHashHolds.indexOf(removed.sha256)
                    if (holdIndex >= 0) {
                        stagedHashHolds.removeAt(holdIndex)
                        fileManager?.releaseHashHold(removed.sha256)
                    }
                    persistDraftState()
                    runCatching { repository.cleanupOrphanAttachmentFiles(listOf(removed.sha256)) }
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(attachmentMessage = e.message ?: "Failed to remove document.") }
            }
        }
    }

    /** Called only for an explicit user discard/back action, never from onCleared. */
    fun discardNewItemDraft(onComplete: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            try {
                activeAttachJobs.toList().forEach { job ->
                    runCatching { job.cancelAndJoin() }
                }
                if (!_uiState.value.isEditing) {
                    val pendingId = pendingSavedAssetId
                    if (pendingAssetCreatedByDraft && pendingId != null) {
                        repository.deleteAsset(pendingId)
                    }
                    val hashes = stagedHashHolds.distinct()
                    stagedHashHolds.forEach { sha -> fileManager?.releaseHashHold(sha) }
                    stagedHashHolds.clear()
                    pendingSavedAssetId = null
                    pendingAssetCreatedByDraft = false
                    clearDraftState()
                    if (hashes.isNotEmpty()) {
                        repository.cleanupOrphanAttachmentFiles(hashes)
                    }
                }
                onComplete(true)
            } catch (e: Exception) {
                _uiState.update { it.copy(saveError = e.message ?: saveFailureMessage) }
                onComplete(false)
            }
        }
    }

    fun resolveLocalFile(sha256: String): File? {
        return try {
            fileManager?.resolveSafeStoredFile(sha256)?.takeIf { it.exists() }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun getShareableUri(sha256: String): Uri {
        return repository.getDocumentFileUri(sha256)
    }

    fun clearAttachmentMessage() {
        _uiState.update { it.copy(attachmentMessage = null) }
    }

    fun saveAsset() {
        val current = _uiState.value
        if (current.isSaving || (!current.isEditing && current.savedAssetId != null)) return
        if (current.isAttachingDocument) {
            _uiState.update { it.copy(attachmentMessage = "Please wait for attachment import to finish.") }
            return
        }
        val trimmedName = current.name.trim()
        val resolvedCategory = if (current.category.equals("Other", ignoreCase = true) && current.customCategoryInput.isNotBlank()) {
            current.customCategoryInput.trim()
        } else {
            current.category.trim()
        }

        val nameErr = if (trimmedName.isBlank()) "Item name is required" else null
        val categoryErr = if (resolvedCategory.isBlank()) "Category is required" else null

        val parsedPrice = if (current.purchasePriceText.isBlank()) {
            null
        } else {
            current.purchasePriceText.toDoubleOrNull()
        }
        val priceErr = when {
            current.purchasePriceText.isNotBlank() && parsedPrice == null -> "Enter a valid numeric amount"
            parsedPrice != null && parsedPrice < 0.0 -> "Price cannot be negative"
            else -> null
        }

        val dateErr = if (
            current.purchaseDateMillis != null &&
            current.warrantyExpiryMillis != null &&
            current.warrantyExpiryMillis < current.purchaseDateMillis
        ) {
            "Warranty expiry cannot be earlier than purchase date"
        } else {
            null
        }

        if (nameErr != null || categoryErr != null || priceErr != null || dateErr != null) {
            _uiState.update {
                it.copy(
                    nameError = nameErr,
                    categoryError = categoryErr,
                    priceError = priceErr,
                    dateError = dateErr
                )
            }
            return
        }

        _uiState.update { it.copy(isSaving = true, saveError = null) }
        viewModelScope.launch {
            try {
                var saveId = pendingSavedAssetId ?: current.assetId
                if (!current.isEditing && pendingSavedAssetId == null && repository.getAsset(saveId) != null) {
                    // A newly generated draft ID must not take ownership of a pre-existing row.
                    saveId = UUID.randomUUID().toString()
                    _uiState.update { it.copy(assetId = saveId) }
                }
                val parsedQty = current.quantityText.toDoubleOrNull() ?: 1.0
                val entity = AssetEntity(
                    id = saveId,
                    name = trimmedName,
                    brand = current.brand.trim(),
                    modelNumber = current.modelNumber.trim(),
                    serialNumber = current.serialNumber.trim(),
                    category = resolvedCategory,
                    roomLocation = current.roomLocation.trim(),
                    purchaseDateMillis = current.purchaseDateMillis,
                    expiryDateEpochDay = current.expiryDateEpochDay,
                    warrantyExpiryMillis = current.warrantyExpiryMillis,
                    quantity = if (parsedQty <= 0.0) 1.0 else parsedQty,
                    unit = current.unit.trim().ifBlank { AssetCategories.UNITS.first() },
                    isArchived = current.isArchived,
                    purchasePrice = parsedPrice,
                    currencyCode = current.currencyCode,
                    retailer = current.retailer.trim(),
                    notes = current.notes.trim(),
                    createdAtMillis = current.createdAtMillis,
                    updatedAtMillis = System.currentTimeMillis()
                )
                if (!current.isEditing) {
                    // Reserve ownership before the repository call because a later scheduling or
                    // backup callback can fail after the row itself has already been upserted.
                    pendingSavedAssetId = saveId
                    pendingAssetCreatedByDraft = true
                    persistDraftState()
                }
                val savedId = repository.saveAsset(entity.copy(id = saveId))

                // If new asset had staged documents, persist them before releasing draft holds.
                if (!current.isEditing && current.documents.isNotEmpty()) {
                    repository.upsertStagedDocuments(savedId, current.documents)
                }

                pendingSavedAssetId = null
                pendingAssetCreatedByDraft = false
                stagedHashHolds.forEach { sha -> fileManager?.releaseHashHold(sha) }
                stagedHashHolds.clear()
                clearDraftState()
                _uiState.update { it.copy(isSaving = false, savedAssetId = savedId) }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(isSaving = false, saveError = e.message ?: saveFailureMessage)
                }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        stagedHashHolds.forEach { sha -> fileManager?.releaseHashHold(sha) }
        stagedHashHolds.clear()
    }

    private fun persistDraftState() {
        val handle = savedStateHandle ?: return
        val current = _uiState.value
        if (current.isEditing) return
        val docBundles = ArrayList<Bundle>(current.documents.size).apply {
            current.documents.forEach { doc ->
                add(
                    Bundle().apply {
                        putString("id", doc.id)
                        putString("assetId", doc.assetId)
                        putString("displayName", doc.displayName)
                        putString("mimeType", doc.mimeType)
                        putString("sha256", doc.sha256)
                        putLong("sizeBytes", doc.sizeBytes)
                        putString("docType", doc.docType)
                        putLong("addedAtMillis", doc.addedAtMillis)
                    }
                )
            }
        }
        handle[KEY_DRAFT_BUNDLE] = Bundle().apply {
            putString("assetId", current.assetId)
            putLong("createdAtMillis", current.createdAtMillis)
            putString("pendingSavedAssetId", pendingSavedAssetId)
            putBoolean("pendingAssetCreatedByDraft", pendingAssetCreatedByDraft)
            putBoolean("hasExplicitCurrencyOverride", hasExplicitCurrencyOverride)
            putString("name", current.name)
            putString("brand", current.brand)
            putString("modelNumber", current.modelNumber)
            putString("serialNumber", current.serialNumber)
            putString("category", current.category)
            putBoolean("isCustomCategory", current.isCustomCategory)
            putString("customCategoryInput", current.customCategoryInput)
            putString("roomLocation", current.roomLocation)
            current.purchaseDateMillis?.let { putLong("purchaseDateMillis", it) }
            current.expiryDateEpochDay?.let { putLong("expiryDateEpochDay", it) }
            current.warrantyExpiryMillis?.let { putLong("warrantyExpiryMillis", it) }
            putString("quantityText", current.quantityText)
            putString("unit", current.unit)
            putString("purchasePriceText", current.purchasePriceText)
            putString("currencyCode", current.currencyCode)
            putString("retailer", current.retailer)
            putString("notes", current.notes)
            putParcelableArrayList("documents", docBundles)
        }
    }

    private fun restoreDraftFromSavedState(): Boolean {
        val bundle = savedStateHandle?.get<Bundle>(KEY_DRAFT_BUNDLE) ?: return false
        val restoredAssetId = bundle.getString("assetId")?.takeIf { it.isNotBlank() } ?: return false
        @Suppress("DEPRECATION")
        val rawDocs = bundle.getParcelableArrayList<Bundle>("documents").orEmpty()
        val restoredDocs = buildList {
            for (docBundle in rawDocs) {
                val sha = docBundle.getString("sha256") ?: continue
                val heldOnDisk = fileManager?.acquireHashHoldIfFileExists(sha) ?: true
                if (!heldOnDisk) continue
                val entity = DocumentEntity(
                    id = docBundle.getString("id") ?: UUID.randomUUID().toString(),
                    assetId = docBundle.getString("assetId") ?: restoredAssetId,
                    displayName = docBundle.getString("displayName") ?: "document",
                    mimeType = docBundle.getString("mimeType") ?: "application/octet-stream",
                    sha256 = sha,
                    sizeBytes = docBundle.getLong("sizeBytes"),
                    docType = docBundle.getString("docType") ?: DocumentType.RECEIPT.name,
                    addedAtMillis = docBundle.getLong("addedAtMillis")
                )
                stagedHashHolds += sha
                add(entity)
            }
        }
        pendingSavedAssetId = bundle.getString("pendingSavedAssetId")
        pendingAssetCreatedByDraft = bundle.getBoolean("pendingAssetCreatedByDraft", false)
        hasExplicitCurrencyOverride = bundle.getBoolean("hasExplicitCurrencyOverride", false)
        _uiState.update {
            it.copy(
                assetId = restoredAssetId,
                createdAtMillis = bundle.getLong("createdAtMillis", it.createdAtMillis),
                name = bundle.getString("name", ""),
                brand = bundle.getString("brand", ""),
                modelNumber = bundle.getString("modelNumber", ""),
                serialNumber = bundle.getString("serialNumber", ""),
                category = bundle.getString("category", AssetCategories.PRESETS.first()),
                isCustomCategory = bundle.getBoolean("isCustomCategory", false),
                customCategoryInput = bundle.getString("customCategoryInput", ""),
                roomLocation = bundle.getString("roomLocation", ""),
                purchaseDateMillis = if (bundle.containsKey("purchaseDateMillis")) bundle.getLong("purchaseDateMillis") else null,
                expiryDateEpochDay = if (bundle.containsKey("expiryDateEpochDay")) bundle.getLong("expiryDateEpochDay") else null,
                warrantyExpiryMillis = if (bundle.containsKey("warrantyExpiryMillis")) bundle.getLong("warrantyExpiryMillis") else null,
                quantityText = bundle.getString("quantityText", "1"),
                unit = bundle.getString("unit", AssetCategories.UNITS.first()),
                purchasePriceText = bundle.getString("purchasePriceText", ""),
                currencyCode = bundle.getString("currencyCode", it.currencyCode),
                retailer = bundle.getString("retailer", ""),
                notes = bundle.getString("notes", ""),
                documents = restoredDocs,
                externalNameVersion = it.externalNameVersion + 1L
            )
        }
        return true
    }

    private fun clearDraftState() {
        savedStateHandle?.remove<Bundle>(KEY_DRAFT_BUNDLE)
    }

    companion object {
        private const val KEY_DRAFT_BUNDLE = "item_form_new_draft"

        fun factory(
            repository: AssetRepository,
            editingAssetId: String? = null,
            fileManager: DocumentStorageManager? = null,
            preferences: KeepwisePreferences? = null,
            saveFailureMessage: String = "Unable to save item and its attachments. Please try again."
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
                val handle = runCatching { extras.createSavedStateHandle() }.getOrNull()
                @Suppress("UNCHECKED_CAST")
                return ItemFormViewModel(
                    repository = repository,
                    editingAssetId = editingAssetId,
                    fileManager = fileManager,
                    preferences = preferences,
                    saveFailureMessage = saveFailureMessage,
                    savedStateHandle = handle
                ) as T
            }

            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return ItemFormViewModel(
                    repository = repository,
                    editingAssetId = editingAssetId,
                    fileManager = fileManager,
                    preferences = preferences,
                    saveFailureMessage = saveFailureMessage
                ) as T
            }
        }
    }
}
