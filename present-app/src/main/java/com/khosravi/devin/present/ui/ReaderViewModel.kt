package com.khosravi.devin.present.ui

import android.app.Application
import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonObject
import com.khosravi.devin.present.client.ClientData
import com.khosravi.devin.present.data.AppPref
import com.khosravi.devin.present.data.CacheRepository
import com.khosravi.devin.present.data.ClientContentProvider
import com.khosravi.devin.present.data.ClientLoadedState
import com.khosravi.devin.present.data.ContentProviderLogsDao
import com.khosravi.devin.present.data.FilterRepository
import com.khosravi.devin.present.data.FilterUsageRepository
import com.khosravi.devin.present.data.LogData
import com.khosravi.devin.present.data.UserSettings
import com.khosravi.devin.present.data.model.ExportOptions
import com.khosravi.devin.present.data.model.GetLogsQueryModel
import com.khosravi.devin.present.data.model.PageInfo
import com.khosravi.devin.present.date.CalendarProxy
import com.khosravi.devin.present.date.DatePresent
import com.khosravi.devin.present.date.TimePresent
import com.khosravi.devin.present.filter.CustomFilterItem
import com.khosravi.devin.present.filter.FilterItem
import com.khosravi.devin.present.filter.IndexFilterItem
import com.khosravi.devin.present.filter.TagFilterItem
import com.khosravi.devin.present.filter.setIsPinned
import com.khosravi.devin.present.filter.FilterRowOrdering
import com.khosravi.devin.present.formatter.InterAppJsonConverter
import com.khosravi.devin.present.log.DateLogItemData
import com.khosravi.devin.present.log.HttpLogItemData
import com.khosravi.devin.present.log.ImageLogItemData
import com.khosravi.devin.present.log.LogItemData
import com.khosravi.devin.present.log.SessionStartLogItemData
import com.khosravi.devin.present.log.TextLogItemData
import com.khosravi.devin.present.core.json.optInt
import com.khosravi.devin.present.core.ext.readTextAndClose
import com.khosravi.devin.read.DevinImageFlagsApi
import com.khosravi.devin.read.DevinLogFlagsApi
import com.khosravi.devin.read.DevinUriHelper
import com.khosravi.devin.write.okhttp.read.DevinHttpFlagsApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapConcat
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.zip
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class ReaderViewModel constructor(
    application: Application,
    private val calendar: CalendarProxy,
    private val filterRepository: FilterRepository,
    private val filterUsageRepository: FilterUsageRepository,
    private val cacheRepo: CacheRepository,
    private val userSettings: UserSettings,
    private val appPref: AppPref,
) : AndroidViewModel(application) {

    private var pageInfo = PageInfo()
    private val _uiStateFlow = MutableStateFlow(ResultUiState(null, null, ResultUiState.UpdateInfo(), pageInfo = pageInfo))
    private var lastDayHeaderDate: Int? = null

    private val _importedLogs = MutableStateFlow<ImportResult?>(null)
    /** Result of [loadImportedLogs]; null while loading. */
    val importedLogs: StateFlow<ImportResult?> = _importedLogs.asStateFlow()
    private var importStarted = false

    val uiState = _uiStateFlow.asStateFlow()
    val nextPageFlow = MutableSharedFlow<ResultNextPage>(replay = 1)

    private fun getLogListOfFilter(model: GetLogsQueryModel): Flow<List<LogItemData>> {
        return collectLogs(model).map { logTables ->
            val logsWithHeaders = addDateHeadersByDay(logTables, calendar)
            logsWithHeaders
        }.flowOn(Dispatchers.Default)
    }

    /**
     * Reads and converts the imported file at [uri] once per ViewModel; later calls (e.g. after a
     * configuration change) are no-ops and the cached result stays in [importedLogs].
     */
    fun loadImportedLogs(uri: Uri?) {
        if (importStarted) return
        importStarted = true
        viewModelScope.launch {
            val content = uri?.let { readImportedText(it) }
            _importedLogs.value = when {
                content == null -> ImportResult.ReadFailed
                content.isEmpty() -> ImportResult.Empty
                else -> {
                    // Malformed JSON converts to an empty list too.
                    val logs = convertImportedLogsToPresentableLogItems(content).first()
                    if (logs.isEmpty()) ImportResult.Empty else ImportResult.Loaded(logs)
                }
            }
        }
    }

    /** Null on any failure, e.g. FileNotFoundException/SecurityException when the read grant is gone. */
    @SuppressLint("Recycle") // readTextAndClose closes the stream
    private suspend fun readImportedText(uri: Uri): String? = withContext(Dispatchers.IO) {
        runCatching {
            getApplication<Application>().contentResolver.openInputStream(uri)?.readTextAndClose()
        }.getOrNull()
    }

    private fun convertImportedLogsToPresentableLogItems(content: String): Flow<List<LogItemData>> {
        return flow {
            emit(InterAppJsonConverter.import(content))
        }.map {
            // An import is a fresh, self-contained list: don't let a previous run's (or the paging
            // path's) last header suppress its first date header. This ViewModel instance belongs to
            // ImportLogActivity, so LogActivity's paging state is unaffected.
            lastDayHeaderDate = null
            val logsWithHeaders = addDateHeadersByDay(it, calendar)
            logsWithHeaders
        }.flowOn(Dispatchers.Default)
    }

    /**
     * Every log newer than [newerThanId] for [filter] and [searchText], newest first, with no page limit.
     * Leaves paging and [uiState] alone; the caller merges the result into the list it shows.
     */
    fun fetchNewLogs(filter: FilterItem, searchText: String?, newerThanId: Long): Flow<List<LogItemData>> {
        val model = buildQueryGet(filter, pageInfo, searchText).copy(page = null, idGreaterThan = newerThanId)
        return collectLogs(model).map { logTables ->
            addDateHeadersByDay(logTables, calendar, pagingDay = false)
        }.flowOn(Dispatchers.Default)
    }

    /** [pagingDay] false keeps the day tracking local, so a one-off fetch doesn't disturb [lastDayHeaderDate]. */
    private fun addDateHeadersByDay(logs: List<LogData>, calendar: CalendarProxy, pagingDay: Boolean = true): List<LogItemData> {
        if (logs.isEmpty()) return emptyList()
        val result = ArrayList<LogItemData>()
        var lastDay: Int? = null
        var nextDateDifferInDayCode: Int? = null
        logs.forEach { data ->
            val presentDate = calendar.initIfNeed(DatePresent(data.date))
            val candidateCode = presentDate.dumbed.hashCode()
            if (candidateCode != nextDateDifferInDayCode) {
                nextDateDifferInDayCode = candidateCode
                if ((if (pagingDay) lastDayHeaderDate else lastDay) != candidateCode) {
                    if (pagingDay) lastDayHeaderDate = candidateCode else lastDay = candidateCode
                    result.add(DateLogItemData(presentDate))
                }
            }
            logItemDataFactory(data)?.let { result.add(it) }
        }
        return result
    }

    private fun logItemDataFactory(it: LogData): LogItemData? {
        if (it.tag == DevinLogFlagsApi.TAG_SESSION_START) {
            return SessionStartLogItemData(
                appVersionName = getSessionAppVersionName(it),
                datePresent = DatePresent(it.date),
                timePresent = TimePresent(it.date),
                detail = TextLogItemData(it.tag, it.value, TimePresent(it.date), getLogIdFromMetaJsonOrDefault(it.meta), it.meta, it.id),
            )
        }

        return when (it.typeId) {
            DevinHttpFlagsApi.TYPE_ID -> {
                ContentProviderLogsDao.mapToHttpModel(it)?.let { HttpLogItemData(it) }
            }

            DevinImageFlagsApi.TYPE_ID -> {
                val imageData = ContentProviderLogsDao.mapToImageModel(it)
                ImageLogItemData(imageData, DatePresent(it.date), TimePresent(it.date), it.id)
            }

            else -> TextLogItemData(it.tag, it.value, TimePresent(it.date), getLogIdFromMetaJsonOrDefault(it.meta), it.meta, it.id)
        }
    }

    private fun getSessionAppVersionName(log: LogData): String? {
        val payload = runCatching {
            log.meta?.get(KEY_LOG_PAYLOAD)?.takeUnless { it.isJsonNull }?.asString
        }.getOrNull()
        val versionName = payload?.let { SESSION_PAYLOAD_VERSION_REGEX.find(it)?.groupValues?.get(1)?.trim() }
            ?: SESSION_MESSAGE_VERSION_REGEX.find(log.value)?.groupValues?.get(1)?.trim()
        return versionName?.takeUnless { it.equals("null", ignoreCase = true) }
    }

    private fun getLogIdFromMetaJsonOrDefault(meta: JsonObject?): Int {
        if (meta == null) return Log.DEBUG
        return meta.optInt(DevinLogFlagsApi.KEY_LOG_LEVEL) ?: Log.DEBUG
    }

    fun clearLogs() {
        val customFilterList = _uiStateFlow.value.filterList?.filterIsInstance<CustomFilterItem>() ?: emptyList()
        viewModelScope.launch {
            flow {
                ContentProviderLogsDao.clear(context = getAppContext(), clientId = getSelectedClientIdOrError())
                emit(Unit)
            }.flowOn(Dispatchers.Default)
                .collect {
                    _uiStateFlow.update {
                        ResultUiState(
                            filterList = ArrayList<FilterItem>(customFilterList).apply {
                                add(0, IndexFilterItem.instance)
                            },
                            logList = emptyList(),
                            updateInfo = ResultUiState.UpdateInfo(filterIdSelection = IndexFilterItem.ID),
                            pageInfo = pageInfo
                        )
                    }
                }
        }
    }

    fun clearCustomFilters() {
        val customFilterIds = _uiStateFlow.value.filterList?.filterIsInstance<CustomFilterItem>()?.map { it.id }.orEmpty()
        viewModelScope.launch {
            flow {
                filterRepository.clearSync()
                getSelectedClientId()?.let { clientId ->
                    customFilterIds.forEach { filterUsageRepository.removeUsage(clientId, it) }
                }
                emit(Unit)
            }.flatMapConcat {
                resetPagination()
                val query = buildQueryGet(IndexFilterItem.instance)
                getLogListOfFilter(query)
            }.flowOn(Dispatchers.Default)
                .collect { result ->

                    val newFilterItems = _uiStateFlow.value.filterList?.filter { it !is CustomFilterItem }
                    _uiStateFlow.update {
                        ResultUiState(
                            filterList = newFilterItems,
                            logList = result,
                            ResultUiState.UpdateInfo(filterIdSelection = IndexFilterItem.ID, callbackId = null),
                            pageInfo
                        )
                    }
                }
        }
    }


    fun getClientList() = flow {
        val result = ClientContentProvider.getClientList(getAppContext())
        emit(result)
    }.flowOn(Dispatchers.Default).map {
        if (it.isEmpty()) ClientLoadedState.Zero
        else if (it.size == 1) ClientLoadedState.Single(it.first())
        else ClientLoadedState.Multi(it)
    }

    private fun collectLogs(model: GetLogsQueryModel): Flow<List<LogData>> = flow {
        val result = getClientIdOrReturnEmptyList { clientId ->
            ContentProviderLogsDao.queryLogList(getAppContext(), clientId, model)
        }
        emit(result)
    }

    private fun <T> getClientIdOrReturnEmptyList(action: (clientId: String) -> List<T>): List<T> {
        val clientId = getSelectedClientId()
        if (clientId.isNullOrEmpty()) return emptyList()
        return action(clientId)
    }

    fun getSelectedClientId() = cacheRepo.getSelectedClientId()

    private fun getSelectedClientIdOrError() = getSelectedClientId()!!

    fun setSelectedClientId(clientData: ClientData) = cacheRepo.setSelectedClientId(clientData)

    private fun getAppContext(): Context = getApplication<Application>().applicationContext

    fun isFilterTitleTaken(title: String): Boolean = filterRepository.isTitleTaken(title)

    /**
     * Saves [data] over the custom filter [originalId], in place in the list; see [FilterRepository.replaceFilter].
     * [currentList] is the list the screen shows; it is the base when given, because pin changes reorder the
     * screen's chips without going through [uiState].
     */
    fun updateFilter(originalId: String, data: CustomFilterItem, callbackId: String? = null, currentList: List<FilterItem>? = null) {
        viewModelScope.launch {
            val clientId = getSelectedClientIdOrError()
            val newList = withContext(Dispatchers.Default) {
                val list = currentList ?: _uiStateFlow.value.filterList ?: return@withContext null
                val index = list.indexOfFirst { it is CustomFilterItem && it.id == originalId }
                if (index == -1) return@withContext null
                if (!filterRepository.replaceFilter(originalId, data, clientId)) throw IllegalArgumentException()
                if (data.id != originalId) filterUsageRepository.removeUsage(clientId, originalId)
                val saved = data.copy(ui = data.ui.copy(isPinned = list[index].ui.isPinned))
                list.toMutableList().apply { this[index] = saved }
            } ?: return@launch
            _uiStateFlow.update {
                ResultUiState(
                    filterList = newList,
                    logList = it.logList,
                    ResultUiState.UpdateInfo(filterIdSelection = data.id, callbackId = callbackId),
                    pageInfo
                )
            }
        }
    }

    /** Saves [data] and appends it to [currentList] (the screen's list, see [updateFilter]) or else to [uiState]'s. */
    fun addFilter(data: CustomFilterItem, callbackId: String? = null, currentList: List<FilterItem>? = null) {
        viewModelScope.launch {
            flow<FilterItem> {
                val result = filterRepository.saveFilter(data, getSelectedClientIdOrError())
                if (result.not()) {
                    throw IllegalArgumentException()
                }
                emit(data)
            }.map {
                ((currentList ?: _uiStateFlow.value.filterList)?.toMutableList() ?: ArrayList()).apply {
                    add(data)
                }
            }.flowOn(Dispatchers.Default)
                .collect { newFilterList ->
                    _uiStateFlow.update {
                        ResultUiState(
                            filterList = newFilterList,
                            logList = it.logList,
                            ResultUiState.UpdateInfo(filterIdSelection = data.id, callbackId = callbackId),
                            pageInfo
                        )
                    }
                }
        }
    }

    private fun getAllFiltersFlow(): Flow<List<FilterItem>> {
        return flow {
            val allComputableFilters = provideAllComputableFilters()
            val result = ArrayList<FilterItem>(allComputableFilters.size + 1).apply {
                add(IndexFilterItem.instance)
                addAll(allComputableFilters)
            }
            emit(result)
        }.flowOn(Dispatchers.Default)
    }

    private fun provideAllComputableFilters(): List<FilterItem> {
        val clientId = getSelectedClientIdOrError()
        val userDefinedFilterList = filterRepository.getCustomFilterItemList(clientId)

        val result = ArrayList<FilterItem>(userDefinedFilterList)
        var activity = emptyMap<String, ContentProviderLogsDao.TagActivity>()
        if (userSettings.isEnableTagAsFilter) {
            //we consider developer tag as filter
            val tags = ContentProviderLogsDao.getAllTags(getAppContext(), clientId) - HIDDEN_TAGS
            activity = ContentProviderLogsDao.getRecentTagActivity(
                getAppContext(), clientId, since = System.currentTimeMillis() - TAG_ACTIVITY_WINDOW_MS
            )
            val seenTimes = filterUsageRepository.getTagSeenTimes(clientId)
            val developerFilters = filterRepository.createTagFilterList(tags, userDefinedFilterList).values.map {
                val lastErrorAt = activity[it.id]?.lastErrorAt
                val seenAt = seenTimes[it.id]
                val hasUnseenError = lastErrorAt != null && (seenAt == null || lastErrorAt > seenAt)
                if (hasUnseenError && it is TagFilterItem) it.copy(hasUnseenError = true) else it
            }
            result.addAll(developerFilters)

        }
        return FilterRowOrdering.order(
            result,
            scores = filterUsageRepository.getScores(clientId),
            lastLogAt = activity.mapValues { it.value.lastLogAt },
        )
    }

    fun search(filter: FilterItem, searchText: String?) {
        resetPagination()
        viewModelScope.launch {
            val query = buildQueryGet(filter, pageInfo, searchText)
            getLogListOfFilter(query)
                .collect { logList ->
                    checkPaginationFinish(logList)
                    _uiStateFlow.update {
                        ResultUiState(
                            logList = logList, filterList = it.filterList,
                            pageInfo = pageInfo,
                            updateInfo = ResultUiState.UpdateInfo(filterIdSelection = null, skipFilterList = true)
                        )
                    }
                }
        }
    }

    fun nextPage(currentPageIndex: Int, filter: FilterItem, searchText: String?) {
        if (pageInfo.isFinished) {
            return
        }
        viewModelScope.launch {
            pageInfo = pageInfo.copy(index = currentPageIndex + 1)
            val model = buildQueryGet(filter, pageInfo, searchText)
            getLogListOfFilter(model).collect {
                checkPaginationFinish(it)
                nextPageFlow.tryEmit(ResultNextPage(it, pageInfo))
            }
        }
    }

    fun doFirstFetch() {
        val queryModel = defaultFilterQuery()
        viewModelScope.launch {
            refreshLogsAndFilters(IndexFilterItem.ID, queryModel).collect {}
        }
    }

    fun newFilterSelected(filter: FilterItem): Flow<Unit> {
        resetPagination()
        recordFilterSelection(filter)
        val model = buildQueryGet(filter)
        return getLogListOfFilter(model).map { logList ->
            checkPaginationFinish(logList)
            _uiStateFlow.update {
                ResultUiState(
                    logList = logList, filterList = it.filterList?.withErrorSeen(filter),
                    pageInfo = pageInfo,
                    updateInfo = ResultUiState.UpdateInfo(filterIdSelection = filter.id, skipFilterList = true)
                )
            }
        }
    }

    /** Counts the pick for the chip order, and clears the tag's error dot. */
    private fun recordFilterSelection(filter: FilterItem) {
        if (filter is IndexFilterItem) return
        val clientId = getSelectedClientId() ?: return
        viewModelScope.launch(Dispatchers.IO) {
            filterUsageRepository.recordPick(clientId, filter.id)
            if (filter is TagFilterItem) filterUsageRepository.markTagSeen(clientId, filter.id)
        }
    }

    private fun List<FilterItem>.withErrorSeen(selected: FilterItem): List<FilterItem> {
        if (selected !is TagFilterItem) return this
        return map { if (it is TagFilterItem && it.id == selected.id && it.hasUnseenError) it.copy(hasUnseenError = false) else it }
    }

    fun refreshLogsAndFilters(filter: FilterItem, callbackId: String? = null): Job {
        lastDayHeaderDate = null
        return viewModelScope.launch {
            resetPagination()
            val queryModel = buildQueryGet(filter)
            refreshLogsAndFilters(filter.id, queryModel, callbackId).collect {}
        }
    }

    fun markAsPinned(filterItem: FilterItem): Flow<FilterItem> {
        if (filterItem.ui.isPinned) return flowOf(filterItem)

        return flow {
            filterRepository.saveAsPinned(filterItem)
            val newItem = filterItem.setIsPinned(true)
            emit(newItem)
        }.flowOn(Dispatchers.Default)
    }

    fun removeAsPinned(filterItem: FilterItem): Flow<FilterItem> {
        if (!filterItem.ui.isPinned) return flowOf(filterItem)

        return flow {
            filterRepository.removeAsPinned(filterItem)
            val newItem = filterItem.setIsPinned(isPinned = false)
            emit(newItem)
        }.flowOn(Dispatchers.Default)
    }

    private fun checkPaginationFinish(it: List<LogItemData>) {
        if (it.size < pageInfo.count) {
            pageInfo.isFinished = true
        }
    }

    private fun buildQueryGet(filter: FilterItem) = buildQueryGet(filter, pageInfo, null)

    private fun buildQueryGet(
        filter: FilterItem,
        pageInfo: PageInfo,
        searchText: String?
    ): GetLogsQueryModel {
        val tagOp: DevinUriHelper.OpStringValue?
        val valueOp: DevinUriHelper.OpStringValue?
        var metaParam: DevinUriHelper.OpStringParam? = null
        var tags: List<String>? = null

        when (filter) {
            is TagFilterItem -> {
                if (filter.tagValue.contains(DevinHttpFlagsApi.LOG_TAG)) {
                    if (!searchText.isNullOrEmpty()) {
                        metaParam = DevinUriHelper.OpStringParam("url", DevinUriHelper.OpStringValue.Contain(searchText))
                    }
                    tagOp = null
                    tags = withSessionStarts(listOf(filter.id), searchText)
                    valueOp = null
                } else {
                    //normal tag id
                    tagOp = null
                    tags = withSessionStarts(listOf(filter.id), searchText)
                    valueOp = if (searchText.isNullOrEmpty()) {
                        null
                    } else DevinUriHelper.OpStringValue.Contain(searchText)

                }
            }

            is CustomFilterItem -> {
                // Exact tags; the okhttp URL meta-search only applies to the plain okhttp tag chip.
                val criteriaSearch = filter.criteria.searchText?.takeIf { it.isNotBlank() }
                tags = withSessionStarts(filter.criteria.tags, criteriaSearch)
                tagOp = null
                valueOp = criteriaSearch?.let { DevinUriHelper.OpStringValue.Contain(it) }
            }

            else -> {
                tagOp = null
                valueOp = null
            }
        }
        return GetLogsQueryModel(null, tagOp, valueOp, metaParam = metaParam, page = pageInfo, timeLessThan = null, tags = tags)
    }

    /**
     * Session starts show between the logs of a tag filter too, so they mark where each app session began.
     * Not while searching (they would only match by chance) and not for an empty tag list (it means all tags).
     */
    private fun withSessionStarts(tags: List<String>, searchText: String?): List<String> =
        if (tags.isEmpty() || !searchText.isNullOrEmpty()) tags else tags + DevinLogFlagsApi.TAG_SESSION_START

    private fun defaultFilterQuery() = buildQueryGet(IndexFilterItem.instance)

    private fun refreshLogsAndFilters(
        filterItemId: String,
        queryModel: GetLogsQueryModel,
        callbackId: String? = null
    ): Flow<Unit> {
        return getLogListOfFilter(queryModel).zip(getAllFiltersFlow()) { a, b ->
            Pair(a, b)
        }.map { result ->
            checkPaginationFinish(result.first)
            _uiStateFlow.update {
                ResultUiState(
                    filterList = result.second,
                    logList = result.first,
                    ResultUiState.UpdateInfo(
                        filterIdSelection = filterItemId,
                        callbackId = callbackId,
                    ),
                    pageInfo
                )
            }
        }
    }

    private fun resetPagination() {
        pageInfo = PageInfo()
    }

    fun getSearchItemHint(filter: FilterItem): String? {
        //see [buildQueryGet] logics
        if (filter is TagFilterItem) {
            return if (filter.tagValue.contains(DevinHttpFlagsApi.LOG_TAG)) {
                "Contain text in url"
            } else {
                "Contain text in log value"
            }
        }
        return null

    }

    fun shareFilterItem(data: TagFilterItem): Flow<File> {
        val exportOptions = ExportViewModel.Common.buildExportOptionsForSingleFilterItemShare(data)
        return ExportViewModel.Common.prepareLogsForExport(getAppContext(), getSelectedClientIdOrError(), calendar, exportOptions)
    }

    /** Removes [items] (and their pins and usage) and drops them from the filter list. */
    fun removeFilters(items: List<CustomFilterItem>): Flow<Unit> {
        return flow {
            val clientId = getSelectedClientId()
            items.forEach { data ->
                filterRepository.removeFilter(data)
                clientId?.let { filterUsageRepository.removeUsage(it, data.id) }
            }
            _uiStateFlow.value.filterList?.let { list ->
                // By identity: a custom filter's id can equal another chip's.
                val remaining = list.filter { item -> items.none { it === item } }
                _uiStateFlow.update { it.copy(filterList = remaining) }
            }
            emit(Unit)
        }.flowOn(Dispatchers.IO)
    }

    /** Every tag the selected client has logged, sorted, for picking a custom filter's tags. */
    suspend fun loadAvailableTags(): List<String> = withContext(Dispatchers.IO) {
        val clientId = getSelectedClientId() ?: return@withContext emptyList()
        (ContentProviderLogsDao.getAllTags(getAppContext(), clientId) - HIDDEN_TAGS).sortedBy { it.lowercase() }
    }

    fun isGroupRepeatedLogsEnabled(): Boolean = appPref.groupRepeatedLogs

    fun toggleTheme() {
        val newNightMode = if (AppCompatDelegate.getDefaultNightMode() == AppCompatDelegate.MODE_NIGHT_YES) {
            AppCompatDelegate.MODE_NIGHT_NO
        } else {
            AppCompatDelegate.MODE_NIGHT_YES
        }
        appPref.theme = newNightMode
        AppCompatDelegate.setDefaultNightMode(newNightMode)
    }

    sealed interface ImportResult {
        object ReadFailed : ImportResult
        object Empty : ImportResult
        class Loaded(val logs: List<LogItemData>) : ImportResult
    }

    data class ResultUiState(
        val filterList: List<FilterItem>?,
        val logList: List<LogItemData>?,
        val updateInfo: UpdateInfo,
        val pageInfo: PageInfo
    ) {

        //TODO: events should be triggered by shared flow.
        data class UpdateInfo(
            val filterIdSelection: String? = null,
            val callbackId: String? = null,
            val skipFilterList: Boolean = false
        )
    }


    data class ResultNextPage(
        val logs: List<LogItemData>,
        val pageInfo: PageInfo
    )

    companion object {
        private const val TAG = "ReaderViewModel"
        private const val TAG_ACTIVITY_WINDOW_MS = 24 * 60 * 60 * 1000L
        // Not offered as filter chips or custom-filter tags; session starts already show as their own rows.
        private val HIDDEN_TAGS = setOf(DevinLogFlagsApi.TAG_SESSION_START)
        private const val KEY_LOG_PAYLOAD = "payload"
        private val SESSION_PAYLOAD_VERSION_REGEX = Regex("(?m)^\\s*App Version:\\s*(.+?)\\s*\\(")
        private val SESSION_MESSAGE_VERSION_REGEX = Regex("Session Started:\\s*(.+?)\\s*\\(")
    }
}
