package com.khosravi.devin.present.present

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.dialog
import androidx.navigation.compose.rememberNavController
import com.khosravi.devin.present.MIME_APP_JSON
import com.khosravi.devin.present.R
import com.khosravi.devin.present.analytics.Analytics
import com.khosravi.devin.present.analytics.Analytics.FilterType
import com.khosravi.devin.present.arch.BaseActivity
import com.khosravi.devin.present.date.CalendarProxy
import com.khosravi.devin.present.di.ViewModelFactory
import com.khosravi.devin.present.di.getAppComponent
import com.khosravi.devin.present.filter.CustomFilterItem
import com.khosravi.devin.present.filter.FilterItem
import com.khosravi.devin.present.filter.IndexFilterItem
import com.khosravi.devin.present.filter.TagFilterItem
import com.khosravi.devin.present.log.HttpLogItemData
import com.khosravi.devin.present.log.LogItemData
import com.khosravi.devin.present.log.LogListRowItem
import com.khosravi.devin.present.log.TextLogItemData
import com.khosravi.devin.present.present.http.HttpLogDetailActivity
import com.khosravi.devin.present.present.logic.appendDistinct
import com.khosravi.devin.present.present.logic.countLogRows
import com.khosravi.devin.present.present.logic.newestLogId
import com.khosravi.devin.present.present.logic.prependNewLogs
import com.khosravi.devin.present.present.settings.SettingsActivity
import com.khosravi.devin.present.sendOrShareFileIntent
import com.khosravi.devin.present.toUriByFileProvider
import com.khosravi.devin.present.launcher.LauncherScreen
import com.khosravi.devin.present.launcher.LauncherViewModel
import com.khosravi.devin.present.uikit.layout.DevinScreen
import com.khosravi.devin.present.update.UpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import javax.inject.Inject

class LogActivity : BaseActivity() {

    @Inject
    lateinit var vmFactory: ViewModelFactory

    @Inject
    lateinit var calendar: CalendarProxy

    @Inject
    lateinit var updateChecker: UpdateChecker

    private var updateJob: Job? = null

    private val viewModel by lazy {
        ViewModelProvider(this, vmFactory)[ReaderViewModel::class.java]
    }


    private var filterList by mutableStateOf<List<FilterItem>>(emptyList())
    private var selectedFilterId by mutableStateOf<String?>(null)
    private var isFilterRowEnabled by mutableStateOf(true)
    private var logRows by mutableStateOf<List<LogItemData>>(emptyList())
    private var searchRow by mutableStateOf<LogListRowItem.Search?>(null)
    private var isLoading by mutableStateOf(false)
    private var isRefreshing by mutableStateOf(false)
    private var searchSessionId = 0

    // Quiet refresh on return: logs written while away are added at the top without a spinner or a toast.
    private var newLogsCount by mutableStateOf(0)
    private var newLogsBoundaryId by mutableStateOf<Long?>(null)
    private var scrollToTopRequest by mutableStateOf(0)
    private var isListAtTop = true
    private var quietJob: Job? = null
    private var skipNextQuietRefresh = false

    // From a recreated instance (rotation, resize); applied once the view model's current result arrives.
    private var restoredFilterId: String? = null
    private var restoredSearchText: String? = null

    private val pagination = LogPaginationState()
    private var shareFilterJob: Job? = null
    private var targetTag: String? = null

    private lateinit var importIntentLauncher: ActivityResultLauncher<Intent>
    private val searchInput = MutableSharedFlow<String?>(replay = 0, extraBufferCapacity = 1)

    override fun onCreate(savedInstanceState: Bundle?) {
        getAppComponent().inject(this)
        super.onCreate(savedInstanceState)
        // onStart follows onCreate on the first start and on a recreation, and neither is a return.
        skipNextQuietRefresh = true
        targetTag = intent.getStringExtra(EXTRA_TARGET_TAG)
        restoredFilterId = savedInstanceState?.getString(STATE_FILTER_ID)
        restoredSearchText = savedInstanceState?.getString(STATE_SEARCH_TEXT)

        importIntentLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            onImportFileIntentResult(it)
        }

        setContent {
            DevinScreen { LogNavHost() }
        }

        // The view model outlives a recreation and replays its current result, so only fetch when it has none yet
        // (the first start, or after the process was killed).
        if (viewModel.uiState.value.filterList == null) viewModel.doFirstFetch()

        lifecycleScope.launch {
            viewModel.uiState.collect { result -> onUiStateFlowResult(result) }
        }
        setupNextPageFlow()
        setupSearchFlow()
    }

    @Composable
    private fun LogNavHost() {
        val navController = rememberNavController()
        NavHost(navController = navController, startDestination = intent.getStringExtra(EXTRA_START_DESTINATION) ?: ROUTE_LOGS) {
            composable(ROUTE_LOGS) { LogsDestination(navController) }
            composable(ROUTE_LAUNCHER) {
                // Scoped to this back-stack entry: a fresh page (and manifest scan) each time it is opened.
                val launcherViewModel: LauncherViewModel = viewModel(factory = vmFactory)
                LauncherScreen(
                    viewModel = launcherViewModel,
                    onBack = { if (!navController.popBackStack()) finish() },
                )
            }
            logDetailDestination(navController, calendar, startRoute = ROUTE_LOGS, appPackage = viewModel.getSelectedClientId())
            dialog(ROUTE_EXPORT) {
                // Scoped to this back-stack entry: cleared (job cancelled, temp file deleted) when the dialog closes.
                val exportViewModel: ExportViewModel = viewModel(factory = vmFactory)
                LogExportRoute(
                    viewModel = exportViewModel,
                    onClose = { navController.popBackStack(ROUTE_LOGS, inclusive = false) },
                )
            }
            createFilterDestination(
                loadAvailableTags = viewModel::loadAvailableTags,
                isTitleTaken = viewModel::isFilterTitleTaken,
                onConfirm = { item, originalTitle ->
                    navController.popBackStack(ROUTE_LOGS, inclusive = false)
                    if (originalTitle == null) addFilter(item)
                    else viewModel.updateFilter(originalTitle, item, CALLBACK_ID_EDIT_FILTER, currentList = filterList)
                },
            )
        }
    }

    private var groupRepeatedLogs by mutableStateOf(true)

    @Composable
    private fun LogsDestination(navController: NavHostController) {
        val items = remember(logRows, searchRow) { buildLogItems() }
        LogScreen(
            calendar = calendar,
            filters = filterList,
            selectedFilterId = selectedFilterId,
            // A tag chip filters to one tag, so every row would repeat it; "All" and custom filters show it.
            ignoreTagChip = optCurrentFilterItem() is TagFilterItem,
            groupRepeatedLogs = groupRepeatedLogs,
            isFilterRowEnabled = isFilterRowEnabled,
            logItems = items,
            isLoading = isLoading,
            isRefreshing = isRefreshing,
            newLogsCount = newLogsCount,
            newLogsBoundaryId = newLogsBoundaryId,
            scrollToTopRequest = scrollToTopRequest,
            onAtTopChange = {
                isListAtTop = it
                if (it) newLogsCount = 0
            },
            onSelectFilter = {
                Analytics.filterSelected(FilterType.of(it))
                selectNewFilter(it)
            },
            onFilterAction = { onFilterAction(it, navController) },
            onTagSearchOpen = { Analytics.tagSearchOpened() },
            onSearchTextChange = { searchInput.tryEmit(it) },
            onTextLogClick = {
                // Ignore a second tap that lands while the detail transition is already running.
                if (navController.isCurrentEntryResumed()) {
                    Analytics.logDetailOpened(Analytics.LogType.TEXT, Analytics.LogSource.LIVE)
                    LogDetailArgs.navigate(navController, it)
                }
            },
            onHttpLogClick = {
                Analytics.logDetailOpened(Analytics.LogType.HTTP, Analytics.LogSource.LIVE)
                HttpLogDetailActivity.startActivity(this, it.logId)
            },
            onLoadMore = { pagination.maybeLoadMore(::loadMoreItems) },
            onRefresh = ::refreshLogsAndFilters,
            onClearLogs = {
                Analytics.logsCleared()
                quietJob?.cancel()
                viewModel.clearLogs()
            },
            onClearFilters = {
                Analytics.customFiltersCleared()
                viewModel.clearCustomFilters()
            },
            onCreateFilter = { openCreateFilter(navController, preselectedTags = emptyList()) },
            onExport = {
                if (navController.isCurrentEntryResumed()) {
                    Analytics.exportDialogOpened()
                    navController.navigate(ROUTE_EXPORT)
                }
            },
            onToggleTheme = {
                viewModel.toggleTheme()
                Analytics.themeToggled(isDark = AppCompatDelegate.getDefaultNightMode() == AppCompatDelegate.MODE_NIGHT_YES)
            },
            onOpenLauncher = { if (navController.isCurrentEntryResumed()) navController.navigate(ROUTE_LAUNCHER) },
            onOpenSettings = { startActivity(SettingsActivity.intent(this)) },
        )
    }

    private fun buildLogItems(): List<LogListRowItem> {
        val rows = logRows.map { LogListRowItem.Row(it) }
        return searchRow?.let { listOf(it) + rows } ?: rows
    }

    private fun setupNextPageFlow() {
        lifecycleScope.launch {
            viewModel.nextPageFlow.collect {
                pagination.setLoaded(it.pageInfo.isFinished)
                logRows = appendDistinct(logRows, it.logs)
            }
        }
    }

    private fun setupSearchFlow() {
        lifecycleScope.launch {
            searchInput.debounce(700)
                .distinctUntilChanged()
                .collect { searchText ->
                    quietJob?.cancel()
                    searchRow = searchRow?.copy(text = searchText)
                    optCurrentFilterItem()?.let {
                        if (!searchText.isNullOrEmpty()) Analytics.logsSearched(FilterType.of(it))
                        viewModel.search(it, searchText)
                    }
                }
        }
    }

    /** Puts back the filter and tag-search text a recreated activity had; a filter that is gone is ignored. */
    private fun restoreSelectionIfNeeded() {
        val id = restoredFilterId ?: return
        val searchText = restoredSearchText
        restoredFilterId = null
        restoredSearchText = null
        val filter = filterList.find { it.id == id } ?: return
        selectedFilterId = id
        searchRow = viewModel.getSearchItemHint(filter)?.let {
            LogListRowItem.Search(sessionId = ++searchSessionId, filterId = id, hint = it, text = searchText)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_FILTER_ID, selectedFilterId)
        outState.putString(STATE_SEARCH_TEXT, searchRow?.text)
    }

    private fun onUiStateFlowResult(result: ReaderViewModel.ResultUiState) {
        val presentedFilters = result.filterList?.withNotificationTarget()
        // A new instance has no chips yet, so it takes the list even from a result that other instances would skip.
        if (presentedFilters != null && (!result.updateInfo.skipFilterList || filterList.isEmpty())) {
            filterList = presentedFilters
        }
        result.logList?.let {
            logRows = it
            // The list was replaced, so what the hint pointed at is gone.
            newLogsCount = 0
            newLogsBoundaryId = null
        }
        result.updateInfo.filterIdSelection?.let { selectedFilterId = it }
        restoreSelectionIfNeeded()
        isFilterRowEnabled = true
        when (result.updateInfo.callbackId) {
            CALLBACK_ID_REFRESH -> {
                val msgRes = if (result.logList?.isNotEmpty() == true) R.string.msg_refreshed else R.string.msg_empty_filter
                Toast.makeText(this, getString(msgRes), Toast.LENGTH_SHORT).show()
            }

            CALLBACK_ID_ADD_FILTER -> {
                filterList.lastOrNull()?.let(::selectNewFilter)
            }

            CALLBACK_ID_EDIT_FILTER -> {
                filterList.firstOrNull { it.id == result.updateInfo.filterIdSelection }?.let(::selectNewFilter)
            }
        }
        presentedFilters?.selectNotificationTargetIfNeeded()
        pagination.setLoaded(result.pageInfo.isFinished)
    }

    private fun List<FilterItem>.withNotificationTarget(): List<FilterItem> {
        val tag = targetTag ?: return this
        if (any { it is TagFilterItem && it.tagValue == tag }) return this
        return this + TagFilterItem(tag, false)
    }

    private fun List<FilterItem>.selectNotificationTargetIfNeeded() {
        val tag = targetTag ?: return
        targetTag = null
        filterIsInstance<TagFilterItem>()
            .firstOrNull { it.tagValue == tag }
            ?.let(::selectNewFilter)
    }

    private fun loadMoreItems(currentPage: Int) {
        quietJob?.cancel()
        optCurrentFilterItem()?.let {
            viewModel.nextPage(currentPage - 1, it, searchRow?.text)
        }
    }

    private fun selectNewFilter(data: FilterItem) {
        quietJob?.cancel()
        isFilterRowEnabled = false
        pagination.resetState()
        if (data is TagFilterItem && data.hasUnseenError) {
            // The view model stores the tag as seen; clear its dot here so the row doesn't wait for a reload.
            filterList = filterList.map { if (it === data) data.copy(hasUnseenError = false) else it }
        }

        val hint = viewModel.getSearchItemHint(data)
        searchRow = hint?.let { LogListRowItem.Search(sessionId = ++searchSessionId, filterId = data.id, hint = it, text = null) }

        lifecycleScope.launch {
            viewModel.newFilterSelected(data).collect()
        }
    }

    private fun resetToDefaultFilter() {
        selectNewFilter(IndexFilterItem.instance)
    }

    private fun onFilterAction(action: FilterChipAction, navController: NavHostController) {
        when (action) {
            is FilterChipAction.CreateFilter -> openCreateFilter(navController, action.tags)
            is FilterChipAction.TogglePin -> onTogglePin(action.item)
            is FilterChipAction.ShareAsJson -> shareFilterItemLogs(action.item)
            is FilterChipAction.Edit -> if (navController.isCurrentEntryResumed()) navController.navigateToEditFilter(action.item)
            is FilterChipAction.Remove -> removeFilters(action.items)
        }
    }

    private fun onTogglePin(filterItem: FilterItem) {
        lifecycleScope.launch {
            val position = filterList.indexOf(filterItem)
            if (position == -1) return@launch
            val firstUnpinnedIndex = filterList.indexOfFirst { !it.ui.isPinned }
            val resultFlow = if (filterItem.ui.isPinned) viewModel.removeAsPinned(filterItem) else viewModel.markAsPinned(filterItem)
            resultFlow.flowOn(Dispatchers.Main).collect { updated ->
                Analytics.filterPinToggled(FilterType.of(updated), isPinned = updated.ui.isPinned)
                val newList = filterList.toMutableList()
                newList[position] = updated
                if (firstUnpinnedIndex != -1) {
                    val moved = newList.removeAt(position)
                    val insertAt = (if (position < firstUnpinnedIndex) firstUnpinnedIndex - 1 else firstUnpinnedIndex)
                        .coerceIn(0, newList.size)
                    newList.add(insertAt, moved)
                }
                filterList = newList
            }
        }
    }

    private fun removeFilters(items: List<CustomFilterItem>) {
        if (items.isEmpty()) return
        lifecycleScope.launch {
            val wasSelected = items.any { it.id == selectedFilterId }
            viewModel.removeFilters(items).collect {
                repeat(items.size) { Analytics.customFilterRemoved() }
                // By identity: a custom filter's id can equal another chip's.
                filterList = filterList.filter { item -> items.none { it === item } }
                if (wasSelected) {
                    resetToDefaultFilter()
                }
            }
        }
    }

    private fun shareFilterItemLogs(data: TagFilterItem) {
        shareFilterJob?.cancel()
        isLoading = true
        shareFilterJob = viewModel.shareFilterItem(data).flowOn(Dispatchers.Main)
            .onEach { exportFile ->
                isLoading = false
                Analytics.filterLogsShared()
                this.toUriByFileProvider(exportFile).let {
                    val intent = sendOrShareFileIntent(it, MIME_APP_JSON)
                    startActivity(Intent.createChooser(intent, getString(R.string.title_of_share)))
                }
            }.launchIn(lifecycleScope)
    }

    private fun refreshLogsAndFilters() {
        Analytics.logsRefreshed()
        quietJob?.cancel()
        isFilterRowEnabled = false
        optCurrentFilterItem()?.let {
            isRefreshing = true
            val refresh = viewModel.refreshLogsAndFilters(it, callbackId = CALLBACK_ID_REFRESH)
            lifecycleScope.launch {
                refresh.join()
                // Not tied to onUiStateFlowResult: a refresh that returns the same result as before isn't re-emitted
                // by the StateFlow, which would leave the spinner (and the disabled filter row) stuck.
                isRefreshing = false
                isFilterRowEnabled = true
            }
        }
    }

    private fun openCreateFilter(navController: NavHostController, preselectedTags: List<String>) {
        if (navController.isCurrentEntryResumed()) {
            navController.navigateToCreateFilter(preselectedTags)
        }
    }

    private fun addFilter(item: CustomFilterItem) {
        Analytics.customFilterCreated(
            tagCount = item.criteria.tags.size,
            hasSearchText = !item.criteria.searchText.isNullOrEmpty()
        )
        viewModel.addFilter(item, CALLBACK_ID_ADD_FILTER, currentList = filterList)
    }

    override fun onStart() {
        super.onStart()
        if (skipNextQuietRefresh) skipNextQuietRefresh = false else quietRefresh()
    }

    /** Adds the logs written since the list was loaded at the top, with no spinner or toast; see [prependNewLogs]. */
    private fun quietRefresh() {
        val filter = optCurrentFilterItem() ?: return
        if (isRefreshing || !isFilterRowEnabled || pagination.isLoading) return
        val text = searchRow?.text
        val topId = newestLogId(logRows)
        if (topId == null) {
            // Nothing loaded to compare with (e.g. an empty list), so load the list the usual way.
            viewModel.search(filter, text)
            return
        }
        quietJob?.cancel()
        quietJob = lifecycleScope.launch {
            val new = viewModel.fetchNewLogs(filter, text, topId).first()
            // The filter or the search text changed while this loaded.
            if (selectedFilterId != filter.id || searchRow?.text != text) return@launch
            val count = countLogRows(new)
            if (count == 0) return@launch
            // A second return before reaching the top keeps the first divider.
            if (newLogsCount == 0) newLogsBoundaryId = topId
            logRows = prependNewLogs(logRows, new)
            if (isListAtTop) scrollToTopRequest++ else newLogsCount += count
        }
    }

    override fun onResume() {
        super.onResume()
        // Settings can change it while this screen is in the background.
        groupRepeatedLogs = viewModel.isGroupRepeatedLogsEnabled()
        updateJob = lifecycleScope.launch {
            updateChecker.availableUpdate.collect { update ->
                if (update?.isForceUpdate == true) {
                    // StarterActivity owns the update dialogs and the force-update gate; drop back to it.
                    startActivity(Intent(this@LogActivity, StarterActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
                    finish()
                }
            }
        }
        updateChecker.checkInBackgroundIfDue()
    }

    override fun onPause() {
        super.onPause()
        updateJob?.cancel()
        updateJob = null
    }

    private fun onImportFileIntentResult(activityResult: ActivityResult) {
        val returnedIntent = activityResult.data
        val uriData = returnedIntent?.data
        if (activityResult.resultCode == RESULT_OK && returnedIntent != null && uriData != null) {
            startActivity(ImportLogActivity.intent(this, uriData))
        }
    }

    private fun optCurrentFilterItem(): FilterItem? = filterList.find { it.id == selectedFilterId }

    private class LogPaginationState {
        private var loading = false
        val isLoading: Boolean get() = loading
        private var isFinished = false
        private var currentPage = 0

        fun resetState() {
            currentPage = 0
            loading = false
            isFinished = false
        }

        fun setLoaded(isFinished: Boolean) {
            loading = false
            this.isFinished = isFinished
        }

        fun maybeLoadMore(onLoadMore: (page: Int) -> Unit) {
            if (loading || isFinished) return
            loading = true
            currentPage++
            onLoadMore(currentPage)
        }
    }

    companion object {
        const val EXTRA_TARGET_TAG = "targetTag"
        const val EXTRA_START_DESTINATION = "start_destination"
        private const val STATE_FILTER_ID = "state_filter_id"
        private const val STATE_SEARCH_TEXT = "state_search_text"
        const val ROUTE_LOGS = "logs"
        private const val ROUTE_EXPORT = "export"
        const val ROUTE_LAUNCHER = "launcher"
        private const val CALLBACK_ID_REFRESH = "refresh"
        private const val CALLBACK_ID_EDIT_FILTER = "edit_filter"
        private const val CALLBACK_ID_ADD_FILTER = "filter_add"
    }
}
