package com.example.ui.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.db.AssetWithDocuments
import com.example.data.prefs.KeepwisePreferences
import com.example.data.prefs.KeepwiseSettingsState
import com.example.data.repository.AssetRepository
import com.example.data.repository.BulkDeleteExpiredResult
import com.example.domain.model.AssetCategories
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn

enum class WarrantyFilter(val label: String) {
    ALL("All"),
    ACTIVE("Active"),
    EXPIRING("Expiring"),
    EXPIRED("Expired"),
    WARRANTY("Warranty")
}

data class InventoryMetrics(
    val totalAssets: Int = 0,
    val totalDocuments: Int = 0,
    val activeWarranties: Int = 0,
    val expiringSoonCount: Int = 0,
    val expiredCount: Int = 0,
    val warrantyCount: Int = 0,
    val totalValuePrimary: Double = 0.0,
    val primaryCurrency: String = "BDT"
)

private data class DashboardControls(
    val query: String,
    val filter: WarrantyFilter,
    val category: String?,
    val datesFilter: DatesEventFilter,
    val datesSelectedDate: LocalDate?,
    val datesVisibleMonthOverride: YearMonth?,
    val statusRefresh: Long
)

sealed interface DashboardUiState {
    data object Loading : DashboardUiState
    data class Error(val message: String) : DashboardUiState
    data class Ready(
        val allCount: Int,
        val filteredAssets: List<AssetWithDocuments>,
        val rawAssets: List<AssetWithDocuments> = emptyList(),
        val metrics: InventoryMetrics,
        val searchQuery: String,
        val warrantyFilter: WarrantyFilter,
        val selectedCategory: String?,
        val availableCategories: List<String>,
        val expiringThresholdDays: Int,
        val settings: KeepwiseSettingsState = KeepwiseSettingsState(),
        val statusSnapshot: DashboardStatusSnapshot = DashboardStatusSnapshot.EMPTY,
        val datesFilter: DatesEventFilter = DatesEventFilter.ALL,
        val datesSelectedDate: LocalDate? = null,
        val datesVisibleMonth: YearMonth = YearMonth.now(),
        val datesEvents: List<DatesEventItem> = emptyList(),
        val datesSummary: DatesSummaryCounts = DatesSummaryCounts(),
        val datesDaySummaries: Map<LocalDate, DatesDaySummary> = emptyMap(),
        val datesAgendaSections: List<DatesAgendaSection> = emptyList(),
        val datesSelectedDateEvents: List<DatesEventItem> = emptyList()
    ) : DashboardUiState
}

class DashboardViewModel(
    private val repository: AssetRepository,
    private val preferences: KeepwisePreferences,
    private val currentTimeMillis: () -> Long = { System.currentTimeMillis() },
    private val currentZoneId: () -> ZoneId = { ZoneId.systemDefault() }
) : ViewModel() {

    private val searchQuery = MutableStateFlow("")
    private val warrantyFilter = MutableStateFlow(WarrantyFilter.ALL)
    private val selectedCategory = MutableStateFlow<String?>(null)
    private val datesFilter = MutableStateFlow(DatesEventFilter.ALL)
    private val datesSelectedDate = MutableStateFlow<LocalDate?>(null)
    private val datesVisibleMonthOverride = MutableStateFlow<YearMonth?>(null)
    private val statusRefresh = MutableStateFlow(0L)
    private val itemsFilterControls = combine(
        searchQuery,
        warrantyFilter,
        selectedCategory
    ) { query, filter, category ->
        Triple(query, filter, category)
    }
    private val datesFilterControls = combine(
        datesFilter,
        datesSelectedDate,
        datesVisibleMonthOverride
    ) { dateFilter, selectedDate, monthOverride ->
        Triple(dateFilter, selectedDate, monthOverride)
    }
    private val controls = combine(itemsFilterControls, datesFilterControls, statusRefresh) { itemsCtrl, datesCtrl, refresh ->
        DashboardControls(
            query = itemsCtrl.first,
            filter = itemsCtrl.second,
            category = itemsCtrl.third,
            datesFilter = datesCtrl.first,
            datesSelectedDate = datesCtrl.second,
            datesVisibleMonthOverride = datesCtrl.third,
            statusRefresh = refresh
        )
    }

    val uiState: StateFlow<DashboardUiState> = combine(
        repository.observeAllAssets(),
        preferences.settingsFlow,
        controls
    ) { assets, settings, controls ->
        val query = controls.query
        val filter = controls.filter
        val category = controls.category
        val thresholdDays = settings.alertLeadDays
        val nowMillis = currentTimeMillis()
        val zoneId = currentZoneId()
        val statusSnapshot = DashboardStatusProjector.project(
            items = assets,
            nowMillis = nowMillis,
            zoneId = zoneId,
            warrantyExpiringThresholdDays = thresholdDays
        )
        val metrics = calculateDashboardMetrics(assets, statusSnapshot)
        val categories = AssetCategories.sortCategories(assets.map { it.asset.category })

        val trimmedQuery = query.trim().lowercase()
        val filtered = assets.filter { item ->
            val asset = item.asset
            val matchesQuery = trimmedQuery.isEmpty() ||
                asset.name.lowercase().contains(trimmedQuery) ||
                asset.brand.lowercase().contains(trimmedQuery) ||
                asset.modelNumber.lowercase().contains(trimmedQuery) ||
                asset.serialNumber.lowercase().contains(trimmedQuery) ||
                asset.category.lowercase().contains(trimmedQuery) ||
                asset.roomLocation.lowercase().contains(trimmedQuery) ||
                asset.retailer.lowercase().contains(trimmedQuery)

            val matchesWarranty = statusSnapshot.byAssetId.getValue(asset.id).matches(filter)

            val matchesCategory = category == null || asset.category.equals(category, ignoreCase = true)
            matchesQuery && matchesWarranty && matchesCategory
        }

        val allDatesEvents = DatesAgendaProjector.buildEvents(assets, statusSnapshot, zoneId)
        val datesSummary = DatesAgendaProjector.summarizeCounts(assets, allDatesEvents, statusSnapshot)
        val filteredDatesEvents = DatesAgendaProjector.filterEvents(allDatesEvents, controls.datesFilter)
        val datesDaySummaries = DatesAgendaProjector.buildDaySummaries(filteredDatesEvents)
        val datesVisibleMonth = controls.datesVisibleMonthOverride ?: YearMonth.from(statusSnapshot.today)
        val selectedDateEvents = controls.datesSelectedDate?.let { selected ->
            DatesAgendaProjector.eventsForDate(filteredDatesEvents, selected)
        }.orEmpty()
        val agendaSections = if (controls.datesSelectedDate == null) {
            DatesAgendaProjector.buildAgendaSections(filteredDatesEvents, statusSnapshot.today)
        } else {
            emptyList()
        }

        DashboardUiState.Ready(
            allCount = assets.size,
            filteredAssets = filtered,
            rawAssets = assets,
            metrics = metrics,
            searchQuery = query,
            warrantyFilter = filter,
            selectedCategory = category,
            availableCategories = categories,
            expiringThresholdDays = thresholdDays,
            settings = settings,
            statusSnapshot = statusSnapshot,
            datesFilter = controls.datesFilter,
            datesSelectedDate = controls.datesSelectedDate,
            datesVisibleMonth = datesVisibleMonth,
            datesEvents = filteredDatesEvents,
            datesSummary = datesSummary,
            datesDaySummaries = datesDaySummaries,
            datesAgendaSections = agendaSections,
            datesSelectedDateEvents = selectedDateEvents
        ) as DashboardUiState
    }
        .flowOn(Dispatchers.Default)
        .catch { e ->
            emit(DashboardUiState.Error(e.message ?: "Unable to open local item database."))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = DashboardUiState.Loading
        )

    fun onSearchQueryChanged(newQuery: String) {
        searchQuery.value = newQuery
    }

    /** Re-captures the clock snapshot when the dashboard resumes or reaches its next date boundary. */
    fun refreshStatusSnapshot() {
        statusRefresh.value += 1L
    }

    fun onWarrantyFilterSelected(filter: WarrantyFilter) {
        warrantyFilter.value = filter
    }

    fun onCategorySelected(category: String?) {
        selectedCategory.value = category
    }

    fun clearFilters() {
        searchQuery.value = ""
        warrantyFilter.value = WarrantyFilter.ALL
        selectedCategory.value = null
    }

    fun onDatesFilterSelected(filter: DatesEventFilter) {
        datesFilter.value = filter
    }

    fun onDatesDateSelected(date: LocalDate) {
        datesSelectedDate.value = if (datesSelectedDate.value == date) null else date
        datesVisibleMonthOverride.value = YearMonth.from(date)
    }

    fun onDatesClearSelectedDate() {
        datesSelectedDate.value = null
    }

    fun onDatesPrevMonth() {
        val current = (uiState.value as? DashboardUiState.Ready)?.datesVisibleMonth
            ?: datesVisibleMonthOverride.value
            ?: YearMonth.from(Instant.ofEpochMilli(currentTimeMillis()).atZone(currentZoneId()).toLocalDate())
        datesVisibleMonthOverride.value = current.minusMonths(1)
    }

    fun onDatesNextMonth() {
        val current = (uiState.value as? DashboardUiState.Ready)?.datesVisibleMonth
            ?: datesVisibleMonthOverride.value
            ?: YearMonth.from(Instant.ofEpochMilli(currentTimeMillis()).atZone(currentZoneId()).toLocalDate())
        datesVisibleMonthOverride.value = current.plusMonths(1)
    }

    fun onDatesJumpToToday() {
        val today = (uiState.value as? DashboardUiState.Ready)?.statusSnapshot?.today
            ?: Instant.ofEpochMilli(currentTimeMillis()).atZone(currentZoneId()).toLocalDate()
        datesVisibleMonthOverride.value = YearMonth.from(today)
        datesSelectedDate.value = today
    }

    fun clearDatesFilters() {
        datesFilter.value = DatesEventFilter.ALL
        datesSelectedDate.value = null
        datesVisibleMonthOverride.value = null
    }

    /**
     * Routes from Overview -> Expiring Soon directly to the Items page with product Expiring filter selected.
     */
    fun openExpiringSoonFromOverview() {
        searchQuery.value = ""
        selectedCategory.value = null
        warrantyFilter.value = WarrantyFilter.EXPIRING
    }

    fun dismissNotificationIntro() {
        viewModelScope.launch {
            preferences.setHasSeenNotificationIntro(true)
        }
    }

    fun deleteAsset(
        assetId: String,
        onComplete: (Boolean) -> Unit = {}
    ) {
        viewModelScope.launch {
            try {
                repository.deleteAsset(assetId)
                onComplete(true)
            } catch (_: Exception) {
                onComplete(false)
            }
        }
    }

    fun deleteAllExpiredAssets(
        onComplete: (BulkDeleteExpiredResult?) -> Unit = {}
    ) {
        viewModelScope.launch {
            try {
                val thresholdDays = (uiState.value as? DashboardUiState.Ready)?.expiringThresholdDays
                    ?: preferences.getSnapshot().alertLeadDays
                val result = repository.deleteExpiredAssets(
                    nowMillis = currentTimeMillis(),
                    zoneId = currentZoneId(),
                    warrantyExpiringThresholdDays = thresholdDays
                )
                onComplete(result)
            } catch (_: Exception) {
                onComplete(null)
            }
        }
    }

    companion object {
        fun factory(
            repository: AssetRepository,
            preferences: KeepwisePreferences
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return DashboardViewModel(repository, preferences) as T
            }
        }
    }
}
