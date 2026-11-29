package com.cy01.companion.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.*
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId

data class LibraryUiState(
    val read: LibraryRead = LibraryRead.Loading,
    val filter: LibraryFilter = LibraryFilter(range = LibraryRange.WEEK),
    val groups: List<LibraryGroup> = emptyList(),
    val zone: ZoneId = ZoneId.systemDefault(),
    val today: LocalDate = LocalDate.now(),
)

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryViewModel(
    val repository: LibraryRepository,
    private val clock: Clock = Clock.systemUTC(),
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
) : ViewModel() {
    private val filter = MutableStateFlow(LibraryFilter(range = LibraryRange.WEEK))
    private val calendar = flow {
        while (true) {
            val currentZone = zone()
            emit(LocalDate.now(clock.withZone(currentZone)) to currentZone)
            delay(30_000)
        }
    }
    private val read = filter.map { it.query }.distinctUntilChanged().flatMapLatest { query ->
        repository.observe(query).map { query to it }
    }
    val state: StateFlow<LibraryUiState> = combine(read, filter, calendar) { result, filters, date ->
        val data = if (result.first == filters.query) result.second else LibraryRead.Loading
        LibraryUiState(data, filters,
            (data as? LibraryRead.Ready)?.let { libraryGroups(it.items, filters, date.first, date.second) }.orEmpty(),
            date.second, date.first)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LibraryUiState())

    fun query(value: String) { filter.update { it.copy(query = value.take(LibraryRepository.MAX_QUERY)) } }
    fun type(value: LibraryType) { filter.update { it.copy(type = value) } }
    fun pinned(value: Boolean) { filter.update { it.copy(pinned = value) } }
    fun retry(id: String) { viewModelScope.launch { try {
        if (id.isEmpty()) repository.mutations?.reconciler?.reconcile() else repository.mutations?.reconciler?.retry(id)
        repository.refresh() }
        catch (failure: Exception) { if (failure is kotlinx.coroutines.CancellationException) throw failure } } }
    fun range(value: LibraryRange) { filter.update { it.copy(range = value) } }
    fun day(value: LocalDate?) { filter.update { it.copy(day = value, range = LibraryRange.DAY) } }
    fun refresh() = repository.refresh()

    companion object {
        fun factory(repository: LibraryRepository) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = LibraryViewModel(repository) as T
        }
    }
}
