package ch.lkmc.kararead.data.repository

import ch.lkmc.kararead.data.local.CachedHighlightDao
import ch.lkmc.kararead.data.local.CachedHighlightEntity
import ch.lkmc.kararead.data.local.HighlightOpDao
import ch.lkmc.kararead.data.local.HighlightOpEntity
import ch.lkmc.kararead.data.remote.ApiProvider
import ch.lkmc.kararead.data.remote.KarakeepApi
import ch.lkmc.kararead.data.remote.dto.HighlightDto
import ch.lkmc.kararead.data.remote.dto.UpdateHighlightRequest
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

/** What the user does to a new highlight before the server has it must not get lost. */
class HighlightsBeingSavedTest {

    private val api = mockk<KarakeepApi>(relaxed = true)
    private val rows = FakeHighlightDao()
    private val outbox = FakeHighlightOpDao()
    private lateinit var repo: KarakeepRepository

    @Before
    fun setUp() {
        val apiProvider = mockk<ApiProvider>(relaxed = true)
        every { apiProvider.api() } returns api
        repo = KarakeepRepository(
            apiProvider, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), rows, outbox,
        )
    }

    /** Marks a text. [meanwhile] happens before the server answers, and gets the id the highlight has until then. */
    private suspend fun TestScope.mark(answer: Result<String>, meanwhile: suspend (String) -> Unit) {
        val gate = CompletableDeferred<Unit>()
        coEvery { api.createHighlight(any()) } coAnswers {
            gate.await()
            HighlightDto(id = answer.getOrThrow(), bookmarkId = "b", startOffset = 0, endOffset = 5, text = "hello")
        }
        val create = launch { repo.createHighlight("b", 0, 5, "hello") }
        yield()
        try {
            meanwhile(rows.all().single().id)
        } finally {
            gate.complete(Unit) // or a failed check would let the test wait for good
        }
        create.join()
    }

    private suspend fun shown() = rows.all().map { it.id to it.note }

    @Test
    fun `a note written before the answer reaches the server`() = runTest {
        mark(Result.success("srv1")) { repo.updateHighlightNote(it, "a thought") }
        assertEquals(listOf("srv1" to "a thought"), shown())

        assertTrue(repo.flushHighlightOps())
        coVerify(exactly = 1) { api.updateHighlight("srv1", UpdateHighlightRequest(note = "a thought")) }
    }

    @Test
    fun `a second note is not replaced by the one written before the answer`() = runTest {
        var opened = ""
        mark(Result.success("srv1")) {
            opened = it
            repo.updateHighlightNote(it, "a thought")
        }
        coEvery { api.updateHighlight("srv1", any()) } answers {
            HighlightDto(id = "srv1", bookmarkId = "b", text = "hello", note = secondArg<UpdateHighlightRequest>().note)
        }
        repo.updateHighlightNote(opened, "a better one")

        assertTrue(repo.flushHighlightOps())
        coVerify(exactly = 0) { api.updateHighlight(any(), UpdateHighlightRequest(note = "a thought")) }
        assertEquals(listOf("srv1" to "a better one"), shown())
    }

    @Test
    fun `sending the queue before the answer keeps the note`() = runTest {
        // The server doesn't know the local id.
        coEvery { api.updateHighlight(match { it.startsWith("local-") }, any()) } throws notFound()
        mark(Result.success("srv1")) {
            repo.updateHighlightNote(it, "a thought")
            assertFalse(repo.flushHighlightOps())
        }

        assertTrue(repo.flushHighlightOps())
        coVerify(exactly = 1) { api.updateHighlight("srv1", UpdateHighlightRequest(note = "a thought")) }
    }

    @Test
    fun `a dialog that was opened before the answer still saves its note`() = runTest {
        var opened = ""
        mark(Result.success("srv1")) { opened = it }
        coEvery { api.updateHighlight("srv1", any()) } returns
            HighlightDto(id = "srv1", bookmarkId = "b", startOffset = 0, endOffset = 5, text = "hello", note = "a thought")

        repo.updateHighlightNote(opened, "a thought")
        assertEquals(listOf("srv1" to "a thought"), shown())
        coVerify(exactly = 1) { api.updateHighlight("srv1", UpdateHighlightRequest(note = "a thought")) }
    }

    @Test
    fun `a highlight removed before the answer is removed on the server`() = runTest {
        mark(Result.success("srv1")) { repo.deleteHighlight(it) }

        assertEquals(emptyList<Pair<String, String?>>(), shown())
        coVerify(exactly = 1) { api.deleteHighlight("srv1") }
    }

    @Test
    fun `a highlight removed while its note is saved does not come back`() = runTest {
        mark(Result.success("srv1")) {}
        val gate = CompletableDeferred<Unit>()
        coEvery { api.updateHighlight("srv1", any()) } coAnswers {
            gate.await()
            HighlightDto(id = "srv1", bookmarkId = "b", text = "hello", note = "a thought")
        }
        val save = launch { repo.updateHighlightNote("srv1", "a thought") }
        yield()
        repo.deleteHighlight("srv1")
        gate.complete(Unit)
        save.join()

        assertEquals(emptyList<Pair<String, String?>>(), shown())
    }

    @Test
    fun `a highlight removed before its request fails is not sent later`() = runTest {
        mark(Result.failure(IOException("timeout"))) { repo.deleteHighlight(it) }

        assertEquals(emptyList<HighlightOpEntity>(), outbox.all())
    }

    @Test
    fun `a note waits in the queue for its highlight`() = runTest {
        coEvery { api.updateHighlight(match { it.startsWith("local-") }, any()) } throws notFound()
        mark(Result.failure(IOException("offline"))) {}
        repo.updateHighlightNote(rows.all().single().id, "a thought")

        // Creating it times out again, but the next request would get through.
        assertFalse(repo.flushHighlightOps())
        assertEquals(
            listOf(HighlightOpEntity.TYPE_CREATE, HighlightOpEntity.TYPE_UPDATE_NOTE),
            outbox.all().map { it.type },
        )

        coEvery { api.createHighlight(any()) } returns
            HighlightDto(id = "srv1", bookmarkId = "b", startOffset = 0, endOffset = 5, text = "hello")
        assertTrue(repo.flushHighlightOps())
        coVerify(exactly = 1) { api.updateHighlight("srv1", UpdateHighlightRequest(note = "a thought")) }
        assertEquals(listOf("srv1" to "a thought"), shown())
    }

    @Test
    fun `a highlight removed while the queue is sent does not come back`() = runTest {
        mark(Result.failure(IOException("offline"))) {}
        val gate = CompletableDeferred<Unit>()
        coEvery { api.createHighlight(any()) } coAnswers {
            gate.await()
            HighlightDto(id = "srv1", bookmarkId = "b", startOffset = 0, endOffset = 5, text = "hello")
        }
        val flush = launch { repo.flushHighlightOps() }
        yield()
        repo.deleteHighlight(rows.all().single().id)
        gate.complete(Unit)
        flush.join()

        assertEquals(emptyList<Pair<String, String?>>(), shown())
        coVerify(exactly = 1) { api.deleteHighlight("srv1") }
    }

    private fun notFound() = HttpException(Response.error<Any>(404, "".toResponseBody()))
}

private class FakeHighlightDao : CachedHighlightDao {
    private val rows = MutableStateFlow<Map<String, CachedHighlightEntity>>(emptyMap())

    override fun observeForBookmark(bookmarkId: String): Flow<List<CachedHighlightEntity>> =
        rows.map { all -> all.values.filter { it.bookmarkId == bookmarkId }.sortedBy { it.startOffset } }

    override suspend fun get(id: String) = rows.value[id]
    override suspend fun all() = rows.value.values.toList()
    override suspend fun upsert(highlight: CachedHighlightEntity) = rows.update { it + (highlight.id to highlight) }
    override suspend fun upsertAll(highlights: List<CachedHighlightEntity>) = highlights.forEach { upsert(it) }
    override suspend fun delete(id: String) = rows.update { it - id }
    override suspend fun deleteSyncedForBookmark(bookmarkId: String) =
        rows.update { all -> all.filterValues { it.bookmarkId != bookmarkId || !it.synced } }

    override suspend fun clear() = rows.update { emptyMap() }
}

private class FakeHighlightOpDao : HighlightOpDao {
    private val ops = mutableListOf<HighlightOpEntity>()
    private var lastId = 0L

    override suspend fun insert(op: HighlightOpEntity): Long {
        ops += op.copy(id = ++lastId)
        return lastId
    }

    override suspend fun all() = ops.toList()
    override suspend fun delete(id: Long) { ops.removeAll { it.id == id } }
    override suspend fun deleteForHighlight(highlightId: String) { ops.removeAll { it.highlightId == highlightId } }
    override suspend fun deleteForHighlightAndType(highlightId: String, type: String) {
        ops.removeAll { it.highlightId == highlightId && it.type == type }
    }

    override suspend fun remapHighlightId(oldId: String, newId: String) =
        ops.replaceAll { if (it.highlightId == oldId) it.copy(highlightId = newId) else it }

    override suspend fun setAttempts(id: Long, attempts: Int) =
        ops.replaceAll { if (it.id == id) it.copy(attempts = attempts) else it }

    override fun observeCount(): Flow<Int> = flowOf(ops.size)
    override suspend fun clear() = ops.clear()
}
