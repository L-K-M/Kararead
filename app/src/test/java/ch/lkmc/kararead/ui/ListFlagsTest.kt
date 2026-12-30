package ch.lkmc.kararead.ui

import androidx.lifecycle.SavedStateHandle
import androidx.paging.PagingData
import androidx.paging.testing.asSnapshot
import ch.lkmc.kararead.data.local.PendingOpDao
import ch.lkmc.kararead.data.local.PendingOpEntity
import ch.lkmc.kararead.data.model.Bookmark
import ch.lkmc.kararead.data.model.QueueSort
import ch.lkmc.kararead.data.prefs.SettingsRepository
import ch.lkmc.kararead.data.remote.ApiProvider
import ch.lkmc.kararead.data.remote.KarakeepApi
import ch.lkmc.kararead.data.remote.dto.BookmarkDto
import ch.lkmc.kararead.data.remote.dto.PaginatedBookmarksDto
import ch.lkmc.kararead.data.remote.dto.TagsResponseDto
import ch.lkmc.kararead.data.remote.dto.UpdateBookmarkRequest
import ch.lkmc.kararead.data.repository.KarakeepRepository
import ch.lkmc.kararead.ui.library.LibraryTab
import ch.lkmc.kararead.ui.library.LibraryViewModel
import ch.lkmc.kararead.ui.library.ListBookmarksViewModel
import ch.lkmc.kararead.ui.search.SearchViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

/** Lists keep their rows while an article is archived or favourited. */
class ListFlagsTest {

    /** A server with one article. */
    private var article = BookmarkDto(id = "a", title = "An article")
    private val sent = mutableListOf<UpdateBookmarkRequest>()
    private var isOnline = true
    private var refuses = false

    private val api = mockk<KarakeepApi> {
        coEvery { getBookmarks(any(), any(), any(), any(), any(), any()) } answers { page() }
        coEvery { getListBookmarks(any(), any(), any(), any(), any()) } answers { page() }
        coEvery { searchBookmarks(any(), any(), any(), any(), any()) } answers { page() }
        coEvery { getTags() } returns TagsResponseDto()
        coEvery { updateBookmark("a", any()) } answers {
            val change = secondArg<UpdateBookmarkRequest>()
            sent += change
            if (!isOnline) throw java.io.IOException("offline")
            if (refuses) throw HttpException(Response.error<Any>(400, "".toResponseBody()))
            article = article.copy(
                archived = change.archived ?: article.archived,
                favourited = change.favourited ?: article.favourited,
            )
            article
        }
    }

    /** The changes that wait for a connection. */
    private val queued = mutableListOf<PendingOpEntity>()
    private val outbox = mockk<PendingOpDao>(relaxed = true) {
        coEvery { upsert(capture(queued)) } returns Unit
        coEvery { all() } answers { queued.toList() }
    }

    private val repository = KarakeepRepository(
        apiProvider = mockk<ApiProvider>(relaxed = true).also { provider ->
            every { provider.api() } returns api
            every { provider.assetUrl(any()) } returns null
        },
        progressDao = mockk(relaxed = true),
        cacheDao = mockk(relaxed = true),
        statsDao = mockk(relaxed = true),
        pendingOpDao = outbox,
        pendingOpSync = mockk(relaxed = true),
        assetLoader = mockk(relaxed = true),
        highlightDao = mockk(relaxed = true),
        highlightOpDao = mockk(relaxed = true),
    )

    private val settings = mockk<SettingsRepository>(relaxed = true).also {
        every { it.queueSort } returns flowOf(QueueSort.NEWEST)
        every { it.readLaterList } returns flowOf(null)
    }

    private fun page() = PaginatedBookmarksDto(listOf(article))

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private suspend fun Flow<PagingData<Bookmark>>.row() = asSnapshot().single()

    @Test
    fun `a second tap in the library takes the star away`() = runTest {
        val library = LibraryViewModel(repository, settings)

        library.favourite(library.bookmarks.row())
        assertTrue(library.bookmarks.row().favourited)
        library.favourite(library.bookmarks.row())
        assertFalse(library.bookmarks.row().favourited)

        assertEquals(listOf(true, false), sent.map { it.favourited })
    }

    @Test
    fun `a second tap in a list takes the star away`() = runTest {
        val list = ListBookmarksViewModel(repository, SavedStateHandle(mapOf("listId" to "l", "listName" to "L")))

        list.favourite(list.bookmarks.row())
        assertTrue(list.bookmarks.row().favourited)
        list.favourite(list.bookmarks.row())

        assertEquals(listOf(true, false), sent.map { it.favourited })
    }

    @Test
    fun `a second tap in the search results undoes the first one`() = runTest {
        val search = SearchViewModel(repository)
        search.onQueryChange("article")

        repeat(2) { search.toggleFavourite(search.results.row()) }
        repeat(2) { search.toggleArchived(search.results.row()) }

        assertEquals(listOf(true, false, null, null), sent.map { it.favourited })
        assertEquals(listOf(null, null, true, false), sent.map { it.archived })
    }

    @Test
    fun `a star from the reader shows in the list behind it`() = runTest {
        val library = LibraryViewModel(repository, settings)
        assertFalse(library.bookmarks.row().favourited)

        repository.setFavourited("a", true)

        assertTrue(library.bookmarks.row().favourited)
    }

    @Test
    fun `a change that waits for a connection shows, too`() = runTest {
        val library = LibraryViewModel(repository, settings)
        library.bookmarks.row()
        isOnline = false

        library.favourite(library.bookmarks.row())

        assertTrue(library.bookmarks.row().favourited)
    }

    @Test
    fun `the star is back when the server refuses to take it away`() = runTest {
        val library = LibraryViewModel(repository, settings)
        library.favourite(library.bookmarks.row())
        isOnline = false
        library.favourite(library.bookmarks.row())
        assertFalse(library.bookmarks.row().favourited)

        isOnline = true
        refuses = true
        repository.flushPendingOps()

        assertTrue(library.bookmarks.row().favourited)
    }

    @Test
    fun `a list that is loaded again shows what was changed elsewhere`() = runTest {
        val library = LibraryViewModel(repository, settings)
        library.favourite(library.bookmarks.row())

        article = article.copy(favourited = false)
        library.selectTab(LibraryTab.ARCHIVE)
        library.selectTab(LibraryTab.INBOX)

        assertFalse(library.bookmarks.row().favourited)
    }
}
