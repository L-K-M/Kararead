package ch.lkmc.kararead.data.repository

import ch.lkmc.kararead.data.local.PendingOpEntity.Companion.TYPE_ARCHIVED
import ch.lkmc.kararead.data.local.PendingOpEntity.Companion.TYPE_FAVOURITED
import ch.lkmc.kararead.data.remote.dto.BookmarkDto
import ch.lkmc.kararead.data.remote.toDomain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlagChangesTest {

    private val changes = FlagChanges()

    private fun row(requestedAt: Long = changes.now()) =
        BookmarkDto(id = "a").toDomain({ null }).copy(requestedAt = requestedAt)

    private fun isFavourite(requestedAt: Long) = row(requestedAt).withChanges(changes.all.value).favourited

    @Test
    fun `older rows follow a change and newer ones know better`() {
        val before = changes.now()
        changes.set("a", TYPE_FAVOURITED, true)
        changes.confirm("a", TYPE_FAVOURITED, true)

        assertTrue(isFavourite(before))
        assertFalse(isFavourite(changes.now()))
    }

    @Test
    fun `rows that were requested before the server had the change follow it`() {
        changes.set("a", TYPE_FAVOURITED, true)
        val meanwhile = changes.now()
        assertTrue(isFavourite(meanwhile))

        changes.confirm("a", TYPE_FAVOURITED, true)
        assertTrue(isFavourite(meanwhile))
    }

    @Test
    fun `a late answer leaves a newer change alone`() {
        val before = changes.now()
        changes.set("a", TYPE_FAVOURITED, false)
        changes.set("a", TYPE_FAVOURITED, true)

        changes.confirm("a", TYPE_FAVOURITED, false)
        assertFalse(changes.isLatest("a", TYPE_FAVOURITED, false))
        changes.drop("a", TYPE_FAVOURITED, false)

        assertTrue(isFavourite(before))
    }

    @Test
    fun `rows go back when a change is refused`() {
        val before = changes.now()
        changes.set("a", TYPE_FAVOURITED, true)
        changes.drop("a", TYPE_FAVOURITED, true)

        assertFalse(isFavourite(before))
    }

    @Test
    fun `rows go back to the last change that the server took`() {
        val before = changes.now()
        changes.set("a", TYPE_FAVOURITED, true)
        changes.confirm("a", TYPE_FAVOURITED, true)
        changes.set("a", TYPE_FAVOURITED, false)
        assertFalse(isFavourite(before))

        changes.drop("a", TYPE_FAVOURITED, false)

        assertTrue(isFavourite(before))
        assertFalse(isFavourite(changes.now()))
    }

    @Test
    fun `rows go back to a change that was confirmed late`() {
        val before = changes.now()
        changes.set("a", TYPE_FAVOURITED, true)
        changes.set("a", TYPE_FAVOURITED, false)
        changes.confirm("a", TYPE_FAVOURITED, true)

        changes.drop("a", TYPE_FAVOURITED, false)

        assertTrue(isFavourite(before))
    }

    @Test
    fun `other flags and other rows stay as they are`() {
        val archived = row().copy(archived = true)
        changes.set("a", TYPE_FAVOURITED, true)
        changes.set("b", TYPE_ARCHIVED, false)

        assertEquals(archived.copy(favourited = true), archived.withChanges(changes.all.value))
    }
}
