package ch.lkmc.kararead.ui.library

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.filter
import ch.lkmc.kararead.data.model.Bookmark
import ch.lkmc.kararead.data.model.BookmarkSource
import ch.lkmc.kararead.data.model.QueueSort
import ch.lkmc.kararead.data.repository.KarakeepRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class ListBookmarksViewModel @Inject constructor(
    private val repository: KarakeepRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    val listId: String = savedStateHandle.get<String>("listId").orEmpty()
    // The SavedStateHandle value is already URI-decoded by navigation.
    val listName: String = savedStateHandle.get<String>("listName").orEmpty()

    private val hiddenIds = MutableStateFlow<Set<String>>(emptySet())

    val progress: StateFlow<Map<String, Float>> =
        repository.allProgress().stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val readingTimes: StateFlow<Map<String, Int>> =
        repository.cachedReadingTimes().stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    private val source = BookmarkSource.ListSource(listId, listName)

    private val pagingFlow: Flow<PagingData<Bookmark>> =
        repository.bookmarkPager(source, QueueSort.NEWEST).cachedIn(viewModelScope)

    val bookmarks: Flow<PagingData<Bookmark>> =
        combine(repository.withFlagChanges(pagingFlow), hiddenIds) { data, hidden ->
            data.filter { it.id !in hidden }
        }

    fun favourite(bookmark: Bookmark) {
        viewModelScope.launch { runCatching { repository.setFavourited(bookmark.id, !bookmark.favourited) } }
    }

    fun archive(bookmark: Bookmark) {
        hiddenIds.update { it + bookmark.id }
        viewModelScope.launch {
            runCatching { repository.setArchived(bookmark.id, true) }
                .onFailure { hiddenIds.update { ids -> ids - bookmark.id } }
        }
    }
}
