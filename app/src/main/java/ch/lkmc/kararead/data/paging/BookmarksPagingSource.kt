package ch.lkmc.kararead.data.paging

import androidx.paging.PagingSource
import androidx.paging.PagingState
import ch.lkmc.kararead.data.model.Bookmark
import ch.lkmc.kararead.data.remote.dto.PaginatedBookmarksDto

/**
 * Generic cursor-based [PagingSource] for any Karakeep bookmark listing.
 * The actual endpoint call is injected as [loader] so the same source serves
 * the inbox, favourites, archive, lists, tags and search.
 */
class BookmarksPagingSource(
    private val loader: suspend (cursor: String?, limit: Int) -> PaginatedBookmarksDto,
    private val mapper: (List<ch.lkmc.kararead.data.remote.dto.BookmarkDto>) -> List<Bookmark>,
    private val now: () -> Long,
) : PagingSource<String, Bookmark>() {

    override suspend fun load(params: LoadParams<String>): LoadResult<String, Bookmark> {
        return try {
            val cursor = params.key
            // Before the request: the answer may miss what changes while it is on its way.
            val requestedAt = now()
            val response = loader(cursor, params.loadSize)
            LoadResult.Page(
                data = mapper(response.bookmarks).map { it.copy(requestedAt = requestedAt) },
                prevKey = null, // forward-only cursor pagination
                nextKey = response.nextCursor,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Paging cancels loads on invalidation/tab switches; swallowing the
            // cancellation and reporting an Error breaks its pipeline contract.
            throw e
        } catch (e: Exception) {
            LoadResult.Error(e)
        }
    }

    // Forward-only cursor pagination: there are no stable page keys to resume
    // from, so a refresh intentionally restarts at the top (null cursor) rather
    // than trying to anchor around the user's current position.
    override fun getRefreshKey(state: PagingState<String, Bookmark>): String? = null
}
