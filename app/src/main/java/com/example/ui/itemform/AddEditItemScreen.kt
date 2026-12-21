package com.example.ui.itemform

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.ViewCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.example.R
import com.example.data.db.DocumentEntity
import com.example.domain.model.AssetCategories
import com.example.domain.model.DocumentType
import com.example.domain.model.KeepwiseFormatters
import com.example.ui.camera.CameraCaptureFiles
import com.example.ui.components.KeepwiseTopBar
import com.example.ui.components.LoadingStateView
import com.example.ui.components.localizedCategoryLabel
import com.example.ui.components.localizedDocumentTypeLabel
import com.example.ui.components.localizedFieldConfig
import com.example.ui.components.localizedStatusMessage
import com.example.ui.components.localizedUnitLabel
import com.example.ui.theme.KeepwiseComponentStyles
import com.example.ui.theme.KeepwiseIconSizes
import com.example.ui.theme.KeepwiseIcons
import com.example.ui.theme.KeepwiseMonoMedium
import com.example.ui.theme.LocalKeepwiseColors
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

private enum class ActiveDatePicker {
    PURCHASE,
    EXPIRY,
    WARRANTY_EXPIRY
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddEditItemScreen(
    viewModel: ItemFormViewModel,
    onNavigateBack: () -> Unit,
    onSaved: (String) -> Unit,
    isImeVisibleOverride: Boolean? = null
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    var isDiscarding by remember { mutableStateOf(false) }
    val discardAndNavigateBack: () -> Unit = {
        if (!isDiscarding && !state.isSaving) {
            isDiscarding = true
            viewModel.discardNewItemDraft { discarded ->
                isDiscarding = false
                if (discarded) onNavigateBack()
            }
        }
    }
    BackHandler(enabled = !state.isSaving && !isDiscarding) {
        discardAndNavigateBack()
    }
    var activeDatePicker by remember { mutableStateOf<ActiveDatePicker?>(null) }
    var pendingCameraPath by rememberSaveable { mutableStateOf<String?>(null) }
    var cameraLaunchError by remember { mutableStateOf<String?>(null) }
    var nameDropdownExpanded by remember { mutableStateOf(false) }
    var brandDropdownExpanded by remember { mutableStateOf(false) }
    val nameFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    var hasRequestedInitialNameFocus by rememberSaveable { mutableStateOf(false) }
    var nameFieldValue by remember {
        mutableStateOf(TextFieldValue(state.name, TextRange(state.name.length)))
    }
    var isNameFieldFocused by remember { mutableStateOf(false) }
    // Sync only on external state changes (load/restore/suggestion) or unfocused programmatic updates
    // so rapid IME long-press Backspace repeats are never clobbered mid-edit.
    LaunchedEffect(state.externalNameVersion) {
        if (nameFieldValue.text != state.name) {
            nameFieldValue = TextFieldValue(state.name, TextRange(state.name.length))
        }
    }
    LaunchedEffect(state.name, isNameFieldFocused) {
        if (!isNameFieldFocused && nameFieldValue.text != state.name) {
            nameFieldValue = TextFieldValue(state.name, TextRange(state.name.length))
        }
    }

    // Focus Item Name once after initial frame commit for new items; never re-open keyboard after dismissal or during edit.
    LaunchedEffect(state.isEditing) {
        if (!state.isEditing && !hasRequestedInitialNameFocus) {
            withFrameNanos { }
            nameFocusRequester.requestFocus()
            keyboardController?.show()
            hasRequestedInitialNameFocus = true
        }
    }

    LaunchedEffect(state.savedAssetId) {
        val savedId = state.savedAssetId
        if (!savedId.isNullOrBlank()) {
            onSaved(savedId)
        }
    }

    LaunchedEffect(state.attachmentMessage) {
        state.attachmentMessage?.let { msg ->
            snackbarHostState.showSnackbar(localizedStatusMessage(context, msg))
            viewModel.clearAttachmentMessage()
        }
    }

    LaunchedEffect(cameraLaunchError) {
        cameraLaunchError?.let { message ->
            snackbarHostState.showSnackbar(message)
            cameraLaunchError = null
        }
    }

    // Camera launcher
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
            cameraLaunchError = context.getString(R.string.camera_launch_failed)
        }
    }

    // Photo picker launcher
    val pickPhotoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            viewModel.attachDocument(uri, DocumentType.PHOTO)
        }
    }

    // SAF Document picker launcher
    val attachDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.attachDocument(uri, DocumentType.RECEIPT)
        }
    }

    fun launchCameraCapture() {
        if (pendingCameraPath != null || state.isAttachingDocument || state.isSaving || isDiscarding) return
        try {
            CameraCaptureFiles.launch(context) { capture ->
                pendingCameraPath = capture.path
                takePhotoLauncher.launch(capture.contentUri)
            }
        } catch (_: Exception) {
            pendingCameraPath = null
            cameraLaunchError = context.getString(R.string.camera_launch_failed)
        }
    }

    val view = LocalView.current
    LaunchedEffect(view) {
        ViewCompat.requestApplyInsets(view)
    }

    val fieldConfig = localizedFieldConfig(state.category)
    val screenConfig = LocalConfiguration.current
    val maxAutocompleteMenuHeight = (screenConfig.screenHeightDp.dp * 0.28f)
        .coerceIn(160.dp, 216.dp)
    val maxAutocompleteMenuWidth = (screenConfig.screenWidthDp.dp - 32.dp)
        .coerceIn(200.dp, 360.dp)

    val onSaveClick = remember(viewModel) {
        { viewModel.saveAsset() }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            // Exclude IME from Scaffold insets so Scaffold never stalls FAB placement during keyboard animations.
            contentWindowInsets = WindowInsets.safeDrawing.exclude(WindowInsets.ime),
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                KeepwiseTopBar(
                    title = stringResource(
                        if (state.isEditing) R.string.edit_item_title else R.string.add_item_title
                    ),
                    subtitle = stringResource(
                        if (state.isEditing) R.string.form_subtitle_edit else R.string.form_subtitle_new
                    ),
                    onNavigateBack = discardAndNavigateBack
                )
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.TopCenter
            ) {
                if (state.isLoading) {
                    LoadingStateView(message = stringResource(R.string.form_loading))
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .widthIn(max = 680.dp)
                            .fillMaxSize()
                            .imePadding()
                            .testTag("add_edit_asset_form_list"),
                        contentPadding = PaddingValues(start = 12.dp, top = 6.dp, end = 12.dp, bottom = 84.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (!state.saveError.isNullOrBlank()) {
                            item(key = "error_banner") {
                                Surface(
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    shape = MaterialTheme.shapes.medium,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = localizedStatusMessage(state.saveError!!),
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier.padding(10.dp)
                                    )
                                }
                            }
                        }

                        // 1. Product Details Section (Prominent full-width Item Name, paired standard-height Brand & Category)
                        item(key = "section_name") {
                            FormSectionCard(title = stringResource(R.string.form_section_product_details)) {
                                ExposedDropdownMenuBox(
                                    expanded = nameDropdownExpanded && state.nameSuggestions.isNotEmpty(),
                                    onExpandedChange = { },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    OutlinedTextField(
                                        value = nameFieldValue,
                                        onValueChange = { updated ->
                                            val textChanged = updated.text != nameFieldValue.text
                                            nameFieldValue = updated
                                            if (textChanged) {
                                                viewModel.onNameChanged(updated.text)
                                                nameDropdownExpanded = true
                                            }
                                        },
                                        label = {
                                            Text(
                                                text = stringResource(R.string.form_label_item_name_required),
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        },
                                        placeholder = {
                                            Text(
                                                text = stringResource(R.string.form_placeholder_item_name),
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        },
                                        isError = state.nameError != null,
                                        supportingText = state.nameError?.let { errorMsg ->
                                            { Text(localizedValidationError(errorMsg)) }
                                        },
                                        singleLine = true,
                                        textStyle = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                                        modifier = Modifier
                                            .focusRequester(nameFocusRequester)
                                            .menuAnchor(MenuAnchorType.PrimaryEditable, enabled = true)
                                            .fillMaxWidth()
                                            .defaultMinSize(minHeight = 58.dp)
                                            .onFocusChanged { focusState ->
                                                isNameFieldFocused = focusState.isFocused
                                                if (!focusState.isFocused) {
                                                    nameDropdownExpanded = false
                                                }
                                            }
                                            .testTag("asset_name_input")
                                    )

                                    ExposedDropdownMenu(
                                        expanded = nameDropdownExpanded && state.structuredNameSuggestions.isNotEmpty(),
                                        onDismissRequest = { nameDropdownExpanded = false },
                                        matchTextFieldWidth = false,
                                        containerColor = MaterialTheme.colorScheme.surface,
                                        modifier = Modifier
                                            .widthIn(min = 160.dp, max = maxAutocompleteMenuWidth)
                                            .heightIn(max = maxAutocompleteMenuHeight)
                                            .testTag("name_suggestions_menu")
                                    ) {
                                        state.structuredNameSuggestions.forEach { suggestion ->
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        text = suggestion.displayLabel,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                },
                                                onClick = {
                                                    viewModel.onNameSuggestionSelected(suggestion)
                                                    nameDropdownExpanded = false
                                                },
                                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                                modifier = Modifier
                                                    .heightIn(min = 44.dp)
                                                    .testTag("name_suggestion_item_${suggestion.displayLabel}")
                                            )
                                        }
                                    }
                                }

                                ResponsiveFieldPair(
                                    twoColumnMinWidth = 340.dp,
                                    maxFontScaleForTwoColumns = 1.15f,
                                    firstWeight = 0.38f,
                                    secondWeight = 0.62f,
                                    first = { pairModifier ->
                                        ExposedDropdownMenuBox(
                                            expanded = brandDropdownExpanded && state.brandSuggestions.isNotEmpty(),
                                            onExpandedChange = { },
                                            modifier = pairModifier
                                        ) {
                                            StandardOutlinedTextField(
                                                value = state.brand,
                                                onValueChange = {
                                                    viewModel.onBrandChanged(it)
                                                    brandDropdownExpanded = true
                                                },
                                                label = fieldConfig.brandLabel,
                                                placeholder = stringResource(R.string.form_placeholder_brand),
                                                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                                                modifier = Modifier
                                                    .menuAnchor(MenuAnchorType.PrimaryEditable, enabled = true)
                                                    .fillMaxWidth()
                                                    .onFocusChanged { focusState ->
                                                        if (!focusState.isFocused) {
                                                            brandDropdownExpanded = false
                                                        }
                                                    }
                                                    .testTag("asset_brand_input")
                                            )

                                            ExposedDropdownMenu(
                                                expanded = brandDropdownExpanded && state.brandSuggestions.isNotEmpty(),
                                                onDismissRequest = { brandDropdownExpanded = false },
                                                matchTextFieldWidth = false,
                                                containerColor = MaterialTheme.colorScheme.surface,
                                                modifier = Modifier
                                                    .widthIn(min = 140.dp, max = maxAutocompleteMenuWidth)
                                                    .heightIn(max = maxAutocompleteMenuHeight)
                                                    .testTag("brand_suggestions_menu")
                                            ) {
                                                state.brandSuggestions.forEach { suggestion ->
                                                    DropdownMenuItem(
                                                        text = {
                                                            Text(
                                                                text = suggestion,
                                                                maxLines = 2,
                                                                overflow = TextOverflow.Ellipsis
                                                            )
                                                        },
                                                        onClick = {
                                                            viewModel.onBrandSuggestionSelected(suggestion)
                                                            brandDropdownExpanded = false
                                                        },
                                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                                        modifier = Modifier
                                                            .heightIn(min = 44.dp)
                                                            .testTag("brand_suggestion_item_$suggestion")
                                                    )
                                                }
                                            }
                                        }
                                    },
                                    second = { pairModifier ->
                                        var dropdownExpanded by remember { mutableStateOf(false) }
                                        val dynamicOptions = remember(state.category) {
                                            AssetCategories.getFormCategoryOptions(state.category)
                                        }

                                        ExposedDropdownMenuBox(
                                            expanded = dropdownExpanded,
                                            onExpandedChange = { dropdownExpanded = !dropdownExpanded },
                                            modifier = pairModifier.testTag("category_dropdown_box")
                                        ) {
                                            CompactDropdownSelectorField(
                                                value = localizedCategoryLabel(state.category),
                                                label = stringResource(R.string.form_label_category),
                                                expanded = dropdownExpanded,
                                                isError = state.categoryError != null && !state.isCustomCategory,
                                                modifier = Modifier
                                                    .menuAnchor(MenuAnchorType.PrimaryNotEditable, enabled = true)
                                                    .fillMaxWidth()
                                                    .testTag("category_dropdown_input")
                                            )

                                            ExposedDropdownMenu(
                                                expanded = dropdownExpanded,
                                                onDismissRequest = { dropdownExpanded = false },
                                                matchTextFieldWidth = false,
                                                modifier = Modifier
                                                    .widthIn(min = 180.dp, max = maxAutocompleteMenuWidth)
                                                    .testTag("category_dropdown_menu")
                                            ) {
                                                dynamicOptions.forEach { cat ->
                                                    DropdownMenuItem(
                                                        text = {
                                                            Text(
                                                                text = localizedCategoryLabel(cat),
                                                                maxLines = 2,
                                                                overflow = TextOverflow.Ellipsis
                                                            )
                                                        },
                                                        onClick = {
                                                            viewModel.onCategorySelected(cat)
                                                            dropdownExpanded = false
                                                        },
                                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                                        modifier = Modifier.testTag("category_item_$cat")
                                                    )
                                                }
                                            }
                                        }
                                    }
                                )

                                if (state.isCustomCategory) {
                                    StandardOutlinedTextField(
                                        value = state.customCategoryInput,
                                        onValueChange = viewModel::onCustomCategoryChanged,
                                        label = stringResource(R.string.form_label_custom_category_required),
                                        placeholder = stringResource(R.string.form_placeholder_custom_category),
                                        isError = state.categoryError != null,
                                        supportingText = state.categoryError?.let { localizedValidationError(it) },
                                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("asset_custom_category_input")
                                    )
                                }
                            }
                        }

                        // 2. Product Expiration Section (Full-width Expiry Date + 5 compact presets in one row)
                        item(key = "section_expiry") {
                            FormSectionCard(title = stringResource(R.string.form_section_expiration)) {
                                DateFieldRow(
                                    label = stringResource(R.string.form_label_expiry_date),
                                    value = state.expiryDateEpochDay?.let {
                                        KeepwiseFormatters.formatEpochDay(it, state.dateFormat)
                                    } ?: stringResource(R.string.date_not_set),
                                    hasValue = state.expiryDateEpochDay != null,
                                    onPick = { activeDatePicker = ActiveDatePicker.EXPIRY },
                                    onClear = { viewModel.onExpiryEpochDaySelected(null) },
                                    testTag = "pick_expiry_date_button"
                                )

                                CompactPresetRow(
                                    options = listOf(
                                        Triple(3, stringResource(R.string.preset_days_3), "+3d"),
                                        Triple(7, stringResource(R.string.preset_days_7), "+7d"),
                                        Triple(14, stringResource(R.string.preset_days_14), "+14d"),
                                        Triple(30, stringResource(R.string.preset_days_30), "+30d"),
                                        Triple(90, stringResource(R.string.preset_days_90), "+90d")
                                    ),
                                    onSelect = { days -> viewModel.applyExpiryDaysPreset(days) },
                                    rowTestTag = "expiry_presets_row",
                                    itemTagPrefix = "expiry_preset"
                                )
                            }
                        }

                        // 3. Quantity & Inventory Section (Reduced ~48dp compact height; ~38% Quantity / ~62% Unit)
                        item(key = "section_quantity") {
                            FormSectionCard(title = stringResource(R.string.form_section_quantity)) {
                                ResponsiveFieldPair(
                                    twoColumnMinWidth = 280.dp,
                                    maxFontScaleForTwoColumns = 1.25f,
                                    firstWeight = 0.38f,
                                    secondWeight = 0.62f,
                                    first = { pairModifier ->
                                        CompactQuantityField(
                                            value = state.quantityText,
                                            onValueChange = viewModel::onQuantityChanged,
                                            label = stringResource(R.string.form_label_quantity),
                                            placeholder = "1",
                                            textStyle = KeepwiseMonoMedium,
                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                            modifier = pairModifier.testTag("asset_quantity_input")
                                        )
                                    },
                                    second = { pairModifier ->
                                        var unitDropdownExpanded by remember { mutableStateOf(false) }
                                        ExposedDropdownMenuBox(
                                            expanded = unitDropdownExpanded,
                                            onExpandedChange = { unitDropdownExpanded = !unitDropdownExpanded },
                                            modifier = pairModifier
                                        ) {
                                            CompactQuantityField(
                                                value = localizedUnitLabel(state.unit),
                                                onValueChange = {},
                                                readOnly = true,
                                                label = stringResource(R.string.form_label_unit),
                                                trailingIcon = {
                                                    Box(
                                                        modifier = Modifier.size(28.dp),
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        ExposedDropdownMenuDefaults.TrailingIcon(expanded = unitDropdownExpanded)
                                                    }
                                                },
                                                modifier = Modifier
                                                    .menuAnchor(MenuAnchorType.PrimaryNotEditable, enabled = true)
                                                    .fillMaxWidth()
                                                    .testTag("asset_unit_selector")
                                            )

                                            ExposedDropdownMenu(
                                                expanded = unitDropdownExpanded,
                                                onDismissRequest = { unitDropdownExpanded = false }
                                            ) {
                                                AssetCategories.UNITS.forEach { unit ->
                                                    DropdownMenuItem(
                                                        text = { Text(localizedUnitLabel(unit)) },
                                                        onClick = {
                                                            viewModel.onUnitSelected(unit)
                                                            unitDropdownExpanded = false
                                                        },
                                                        contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding
                                                    )
                                                }
                                            }
                                        }
                                    }
                                )
                            }
                        }

                        // 4. Purchase Details Section (Paired Retailer & dynamic Settings-currency Price, full-width Purchase Date)
                        item(key = "section_purchase") {
                            FormSectionCard(title = stringResource(R.string.form_section_purchase)) {
                                ResponsiveFieldPair(
                                    twoColumnMinWidth = 340.dp,
                                    maxFontScaleForTwoColumns = 1.15f,
                                    first = { pairModifier ->
                                        StandardOutlinedTextField(
                                            value = state.retailer,
                                            onValueChange = viewModel::onRetailerChanged,
                                            label = stringResource(R.string.form_label_purchased_from),
                                            placeholder = stringResource(R.string.form_placeholder_purchased_from),
                                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                                            modifier = pairModifier.testTag("asset_retailer_input")
                                        )
                                    },
                                    second = { pairModifier ->
                                        StandardOutlinedTextField(
                                            value = state.purchasePriceText,
                                            onValueChange = viewModel::onPriceChanged,
                                            label = stringResource(R.string.form_label_price_with_currency, state.currencyCode),
                                            placeholder = "0.00",
                                            textStyle = KeepwiseMonoMedium,
                                            isError = state.priceError != null,
                                            supportingText = state.priceError?.let { localizedValidationError(it) },
                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                            modifier = pairModifier.testTag("asset_price_input")
                                        )
                                    }
                                )

                                DateFieldRow(
                                    label = stringResource(R.string.form_label_purchase_date),
                                    value = state.purchaseDateMillis?.let {
                                        KeepwiseFormatters.formatDate(it, state.dateFormat)
                                    } ?: stringResource(R.string.date_not_set),
                                    hasValue = state.purchaseDateMillis != null,
                                    onPick = { activeDatePicker = ActiveDatePicker.PURCHASE },
                                    onClear = { viewModel.onPurchaseDateSelected(null) },
                                    testTag = "pick_purchase_date_button"
                                )
                            }
                        }

                        // 5. Warranty Details Section (Separate from Expiry, 5 compact presets in one row)
                        item(key = "section_warranty") {
                            FormSectionCard(title = stringResource(R.string.form_section_warranty)) {
                                DateFieldRow(
                                    label = stringResource(R.string.form_label_warranty_expiry),
                                    value = state.warrantyExpiryMillis?.let {
                                        KeepwiseFormatters.formatDate(it, state.dateFormat)
                                    } ?: stringResource(R.string.date_not_set),
                                    hasValue = state.warrantyExpiryMillis != null,
                                    onPick = { activeDatePicker = ActiveDatePicker.WARRANTY_EXPIRY },
                                    onClear = { viewModel.onWarrantyExpirySelected(null) },
                                    testTag = "pick_warranty_date_button"
                                )

                                if (state.dateError != null) {
                                    Text(
                                        text = localizedValidationError(state.dateError!!),
                                        color = MaterialTheme.colorScheme.error,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }

                                CompactPresetRow(
                                    options = listOf(
                                        Triple(6, stringResource(R.string.preset_months_6), "+6mo"),
                                        Triple(12, stringResource(R.string.preset_months_12), "+1yr"),
                                        Triple(24, stringResource(R.string.preset_months_24), "+2yr"),
                                        Triple(36, stringResource(R.string.preset_months_36), "+3yr"),
                                        Triple(60, stringResource(R.string.preset_months_60), "+5yr")
                                    ),
                                    onSelect = { months -> viewModel.applyWarrantyMonthsPreset(months) },
                                    rowTestTag = "warranty_presets_row",
                                    itemTagPrefix = "warranty_preset"
                                )
                            }
                        }

                        // 6. Notes Section
                        item(key = "section_notes") {
                            FormSectionCard(title = stringResource(R.string.form_section_notes)) {
                                StandardOutlinedTextField(
                                    value = state.notes,
                                    onValueChange = viewModel::onNotesChanged,
                                    label = stringResource(R.string.form_label_notes),
                                    placeholder = stringResource(R.string.form_placeholder_notes),
                                    singleLine = false,
                                    minLines = 2,
                                    maxLines = 4,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("asset_notes_input")
                                )
                            }
                        }

                    // 10. Photos & Documents Section
                    item(key = "section_attachments") {
                        FormSectionCard(title = stringResource(R.string.form_section_attachments)) {
                            Text(
                                text = stringResource(R.string.form_attachments_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            val attachmentInputsEnabled = !state.isAttachingDocument && !state.isSaving && !isDiscarding
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                OutlinedButton(
                                    onClick = { launchCameraCapture() },
                                    enabled = attachmentInputsEnabled && pendingCameraPath == null,
                                    colors = KeepwiseComponentStyles.outlinedButtonColors(emphasized = true),
                                    border = KeepwiseComponentStyles.outlinedButtonBorder(
                                        enabled = attachmentInputsEnabled && pendingCameraPath == null,
                                        emphasized = true
                                    ),
                                    shape = KeepwiseComponentStyles.buttonShape(compact = true),
                                    modifier = Modifier
                                        .weight(1f)
                                        .defaultMinSize(minHeight = 48.dp)
                                        .testTag("form_take_photo_button"),
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                                ) {
                                    Icon(
                                        imageVector = KeepwiseIcons.Camera,
                                        contentDescription = null,
                                        tint = KeepwiseComponentStyles.accentColor,
                                        modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(stringResource(R.string.action_camera), style = MaterialTheme.typography.labelMedium, maxLines = 1)
                                }

                                OutlinedButton(
                                    onClick = {
                                        pickPhotoLauncher.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                        )
                                    },
                                    enabled = attachmentInputsEnabled,
                                    colors = KeepwiseComponentStyles.outlinedButtonColors(emphasized = true),
                                    border = KeepwiseComponentStyles.outlinedButtonBorder(
                                        enabled = attachmentInputsEnabled,
                                        emphasized = true
                                    ),
                                    shape = KeepwiseComponentStyles.buttonShape(compact = true),
                                    modifier = Modifier
                                        .weight(1f)
                                        .defaultMinSize(minHeight = 48.dp)
                                        .testTag("form_pick_photo_button"),
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                                ) {
                                    Icon(
                                        imageVector = KeepwiseIcons.PhotoLibrary,
                                        contentDescription = null,
                                        tint = KeepwiseComponentStyles.accentColor,
                                        modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(stringResource(R.string.action_gallery), style = MaterialTheme.typography.labelMedium, maxLines = 1)
                                }

                                OutlinedButton(
                                    onClick = {
                                        attachDocLauncher.launch(arrayOf("*/*"))
                                    },
                                    enabled = attachmentInputsEnabled,
                                    colors = KeepwiseComponentStyles.outlinedButtonColors(emphasized = true),
                                    border = KeepwiseComponentStyles.outlinedButtonBorder(
                                        enabled = attachmentInputsEnabled,
                                        emphasized = true
                                    ),
                                    shape = KeepwiseComponentStyles.buttonShape(compact = true),
                                    modifier = Modifier
                                        .weight(1f)
                                        .defaultMinSize(minHeight = 48.dp)
                                        .testTag("form_attach_doc_button"),
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                                ) {
                                    Icon(
                                        imageVector = KeepwiseIcons.AttachFile,
                                        contentDescription = null,
                                        tint = KeepwiseComponentStyles.accentColor,
                                        modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(stringResource(R.string.action_document), style = MaterialTheme.typography.labelMedium, maxLines = 1)
                                }
                            }

                            if (state.isAttachingDocument) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text(stringResource(R.string.form_importing_attachment), style = MaterialTheme.typography.bodySmall)
                                }
                            }

                            if (state.documents.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    state.documents.forEach { doc ->
                                        FormAttachmentCard(
                                            document = doc,
                                            localFile = viewModel.resolveLocalFile(doc.sha256),
                                            onRemove = { viewModel.removeDocument(doc.id) }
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

        FloatingSaveActionButton(
            isLoading = state.isLoading,
            isSaving = state.isSaving,
            isEditing = state.isEditing,
            isImeVisibleOverride = isImeVisibleOverride,
            onSave = onSaveClick,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .windowInsetsPadding(
                    WindowInsets.safeDrawing
                        .exclude(WindowInsets.ime)
                        .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
                )
                .padding(end = 16.dp, bottom = 16.dp)
        )
    }

    activeDatePicker?.let { mode ->
        val initialMillis = when (mode) {
            ActiveDatePicker.PURCHASE -> state.purchaseDateMillis
            ActiveDatePicker.EXPIRY -> state.expiryDateEpochDay?.let {
                LocalDate.ofEpochDay(it).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            }
            ActiveDatePicker.WARRANTY_EXPIRY -> state.warrantyExpiryMillis
        } ?: System.currentTimeMillis()
        val datePickerState = rememberDatePickerState(initialSelectedDateMillis = initialMillis)

        DatePickerDialog(
            onDismissRequest = { activeDatePicker = null },
            confirmButton = {
                TextButton(
                    onClick = {
                        val selected = datePickerState.selectedDateMillis
                        when (mode) {
                            ActiveDatePicker.PURCHASE -> viewModel.onPurchaseDateSelected(selected)
                            ActiveDatePicker.EXPIRY -> {
                                val epochDay = selected?.let {
                                    Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toEpochDay()
                                }
                                viewModel.onExpiryEpochDaySelected(epochDay)
                            }
                            ActiveDatePicker.WARRANTY_EXPIRY -> viewModel.onWarrantyExpirySelected(selected)
                        }
                        activeDatePicker = null
                    }
                ) {
                    Text(stringResource(R.string.dialog_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { activeDatePicker = null }) {
                    Text(stringResource(R.string.dialog_cancel))
                }
            }
        ) {
            DatePicker(state = datePickerState)
        }
    }
}

@Composable
private fun FormAttachmentCard(
    document: DocumentEntity,
    localFile: File?,
    onRemove: () -> Unit
) {
    val isImage = document.mimeType.startsWith("image/", ignoreCase = true)
    val isPdf = document.mimeType.equals("application/pdf", ignoreCase = true)

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().testTag("form_attachment_${document.id}")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (isImage && localFile != null) {
                AsyncImage(
                    model = localFile,
                    contentDescription = document.displayName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(44.dp).clip(RoundedCornerShape(6.dp))
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isPdf) KeepwiseIcons.Pdf else KeepwiseIcons.Document,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = document.displayName,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${localizedDocumentTypeLabel(document.docType)} • ${KeepwiseFormatters.formatFileSize(document.sizeBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            IconButton(
                onClick = onRemove,
                modifier = Modifier.size(48.dp).testTag("remove_doc_${document.id}")
            ) {
                Icon(
                    imageVector = KeepwiseIcons.Delete,
                    contentDescription = stringResource(R.string.action_remove),
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FloatingSaveActionButton(
    isLoading: Boolean,
    isSaving: Boolean,
    isEditing: Boolean,
    isImeVisibleOverride: Boolean?,
    onSave: () -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    // On API 30+, imeAnimationTarget flips immediately when keyboard open/close starts (frame 0 of onStart),
    // eliminating animation-tail and onEnd stalls; API 29 falls back cleanly to isImeVisible/ime height.
    val isKeyboardVisible = isImeVisibleOverride ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        WindowInsets.imeAnimationTarget.getBottom(density) > 0
    } else {
        WindowInsets.isImeVisible || WindowInsets.ime.getBottom(density) > 0
    }
    if (isLoading || isKeyboardVisible) return

    val saveActionLabel = stringResource(
        if (isEditing) R.string.action_update_item else R.string.action_save_item
    )
    FloatingActionButton(
        onClick = {
            if (!isSaving) {
                onSave()
            }
        },
        shape = CircleShape,
        containerColor = if (isSaving) {
            MaterialTheme.colorScheme.surfaceVariant
        } else {
            MaterialTheme.colorScheme.primary
        },
        contentColor = if (isSaving) {
            MaterialTheme.colorScheme.onSurfaceVariant
        } else {
            MaterialTheme.colorScheme.onPrimary
        },
        elevation = FloatingActionButtonDefaults.elevation(
            defaultElevation = 4.dp,
            pressedElevation = 6.dp
        ),
        modifier = modifier
            .size(56.dp)
            .semantics {
                if (isSaving) {
                    disabled()
                }
            }
            .testTag("save_asset_button")
    ) {
        if (isSaving) {
            CircularProgressIndicator(
                modifier = Modifier.size(22.dp),
                strokeWidth = 2.5.dp,
                color = LocalKeepwiseColors.current.interactiveAccent
            )
        } else {
            Icon(
                imageVector = KeepwiseIcons.Save,
                contentDescription = saveActionLabel,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}

@Composable
private fun <T> CompactPresetRow(
    options: List<Triple<T, String, String>>,
    onSelect: (T) -> Unit,
    rowTestTag: String,
    itemTagPrefix: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(rowTestTag),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        options.forEach { (value, label, tagSuffix) ->
            Box(
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(
                        role = Role.Button,
                        onClickLabel = label,
                        onClick = { onSelect(value) }
                    )
                    .testTag("${itemTagPrefix}_$tagSuffix"),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 28.dp),
                    shape = KeepwiseComponentStyles.buttonShape(compact = true),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 2.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.5.sp,
                                lineHeight = 14.sp,
                                fontWeight = FontWeight.Medium
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StandardOutlinedTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    readOnly: Boolean = false,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else 4,
    isError: Boolean = false,
    supportingText: String? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        readOnly = readOnly,
        singleLine = singleLine,
        minLines = minLines,
        maxLines = maxLines,
        isError = isError,
        textStyle = textStyle,
        keyboardOptions = keyboardOptions,
        colors = KeepwiseComponentStyles.textFieldColors(),
        label = {
            Text(
                text = label,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        },
        placeholder = placeholder?.let {
            {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        supportingText = supportingText?.let { { Text(it) } },
        trailingIcon = trailingIcon,
        modifier = modifier.defaultMinSize(minHeight = 56.dp)
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CompactQuantityField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    readOnly: Boolean = false,
    trailingIcon: @Composable (() -> Unit)? = null,
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default
) {
    val interactionSource = remember { MutableInteractionSource() }
    val colors = KeepwiseComponentStyles.textFieldColors()
    val mergedStyle = textStyle.merge(TextStyle(color = MaterialTheme.colorScheme.onSurface))
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        readOnly = readOnly,
        singleLine = true,
        maxLines = 1,
        textStyle = mergedStyle,
        keyboardOptions = keyboardOptions,
        interactionSource = interactionSource,
        cursorBrush = SolidColor(KeepwiseComponentStyles.accentColor),
        modifier = Modifier
            .padding(top = 4.dp)
            .then(modifier)
            .defaultMinSize(minHeight = 46.dp)
    ) { innerTextField ->
        OutlinedTextFieldDefaults.DecorationBox(
            value = value,
            innerTextField = innerTextField,
            enabled = true,
            singleLine = true,
            visualTransformation = VisualTransformation.None,
            interactionSource = interactionSource,
            label = {
                Text(
                    text = label,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            },
            placeholder = placeholder?.let {
                {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            },
            trailingIcon = trailingIcon,
            colors = colors,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            container = {
                OutlinedTextFieldDefaults.Container(
                    enabled = true,
                    isError = false,
                    interactionSource = interactionSource,
                    colors = colors,
                    shape = OutlinedTextFieldDefaults.shape
                )
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CompactDropdownSelectorField(
    value: String,
    label: String,
    expanded: Boolean,
    modifier: Modifier = Modifier,
    isError: Boolean = false
) {
    val interactionSource = remember { MutableInteractionSource() }
    var isFocused by remember { mutableStateOf(false) }
    var activeFocus by remember { mutableStateOf<FocusInteraction.Focus?>(null) }
    val activeSelected = isFocused || expanded

    LaunchedEffect(activeSelected) {
        if (activeSelected && activeFocus == null) {
            val focus = FocusInteraction.Focus()
            activeFocus = focus
            interactionSource.emit(focus)
        } else if (!activeSelected && activeFocus != null) {
            val prev = activeFocus
            activeFocus = null
            if (prev != null) {
                interactionSource.emit(FocusInteraction.Unfocus(prev))
            }
        }
    }

    val colors = KeepwiseComponentStyles.textFieldColors()
    val mergedStyle = MaterialTheme.typography.bodyMedium.merge(
        TextStyle(color = MaterialTheme.colorScheme.onSurface)
    )
    Box(
        modifier = modifier
            .padding(top = 8.dp)
            .onFocusChanged { focusState -> isFocused = focusState.isFocused }
            .focusable()
    ) {
        BasicTextField(
            value = value,
            onValueChange = {},
            readOnly = true,
            enabled = false,
            singleLine = false,
            maxLines = 2,
            textStyle = mergedStyle,
            interactionSource = interactionSource,
            cursorBrush = SolidColor(KeepwiseComponentStyles.accentColor),
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 56.dp)
        ) { innerTextField ->
            OutlinedTextFieldDefaults.DecorationBox(
                value = value,
                innerTextField = innerTextField,
                enabled = true,
                singleLine = false,
                isError = isError,
                visualTransformation = VisualTransformation.None,
                interactionSource = interactionSource,
                label = {
                    Text(
                        text = label,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                trailingIcon = {
                    Box(
                        modifier = Modifier.size(28.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
                    }
                },
                colors = colors,
                contentPadding = PaddingValues(start = 12.dp, top = 16.dp, bottom = 16.dp, end = 4.dp),
                container = {
                    OutlinedTextFieldDefaults.Container(
                        enabled = true,
                        isError = isError,
                        interactionSource = interactionSource,
                        colors = colors,
                        shape = OutlinedTextFieldDefaults.shape
                    )
                }
            )
        }
    }
}

@Composable
private fun ResponsiveFieldPair(
    twoColumnMinWidth: Dp = 340.dp,
    maxFontScaleForTwoColumns: Float = 1.15f,
    firstWeight: Float = 1f,
    secondWeight: Float = 1f,
    first: @Composable (Modifier) -> Unit,
    second: @Composable (Modifier) -> Unit
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val useTwoColumns = maxWidth >= twoColumnMinWidth && fontScale <= maxFontScaleForTwoColumns
        if (useTwoColumns) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top
            ) {
                first(Modifier.weight(firstWeight))
                second(Modifier.weight(secondWeight))
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                first(Modifier.fillMaxWidth())
                second(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun FormSectionCard(
    title: String,
    content: @Composable () -> Unit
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
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = LocalKeepwiseColors.current.interactiveAccent
            )
            content()
        }
    }
}

@Composable
private fun DateFieldRow(
    label: String,
    value: String,
    hasValue: Boolean,
    onPick: () -> Unit,
    onClear: () -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        OutlinedButton(
            onClick = onPick,
            colors = KeepwiseComponentStyles.outlinedButtonColors(emphasized = hasValue),
            border = KeepwiseComponentStyles.outlinedButtonBorder(enabled = true, emphasized = hasValue),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = 48.dp)
                .testTag(testTag),
            shape = KeepwiseComponentStyles.buttonShape(compact = true)
        ) {
            Icon(
                imageVector = KeepwiseIcons.Dates,
                contentDescription = null,
                tint = if (hasValue) KeepwiseComponentStyles.accentColor else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
            )
            Spacer(modifier = Modifier.size(6.dp))
            Text(
                text = "$label: $value",
                style = MaterialTheme.typography.bodyMedium,
                color = if (hasValue) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }
        if (hasValue) {
            IconButton(
                onClick = onClear,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = KeepwiseIcons.Clear,
                    contentDescription = stringResource(R.string.cd_clear_field, label),
                    modifier = Modifier.size(KeepwiseIconSizes.InlineAction)
                )
            }
        }
    }
}

@Composable
private fun localizedValidationError(raw: String): String = when (raw) {
    "Item name is required" -> stringResource(R.string.error_item_name_required)
    "Category is required" -> stringResource(R.string.error_category_required)
    "Enter a valid numeric amount" -> stringResource(R.string.error_price_invalid)
    "Price cannot be negative" -> stringResource(R.string.error_price_negative)
    "Warranty expiry cannot be earlier than purchase date" -> stringResource(R.string.error_warranty_before_purchase)
    else -> raw
}
