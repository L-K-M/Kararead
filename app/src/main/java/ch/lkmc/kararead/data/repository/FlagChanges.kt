package ch.lkmc.kararead.data.repository

import ch.lkmc.kararead.data.local.PendingOpEntity
import ch.lkmc.kararead.data.model.Bookmark
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

/** A bookmark's id and the flag, named as in [PendingOpEntity.type]. */
typealias FlagKey = Pair<String, String>

/**
 * What the user set. It is newer than every row until the server has it, and since then
 * newer than the rows that were requested before. While it is on its way, [before] is the
 * last change that the server took.
 */
data class FlagChange(
    val value: Boolean,
    val since: Long = ON_ITS_WAY,
    val before: FlagChange? = null,
) {
    val isOnItsWay get() = since == ON_ITS_WAY

    private companion object {
        const val ON_ITS_WAY = Long.MAX_VALUE
    }
}

/**
 * What was archived or favourited in this session.
 *
 * Paging keeps the rows of a list as the server sent them. Without this, a row would
 * show its old state after a change, and the next tap would send the same value again.
 * A row that was requested after the change knows better, because the article may have
 * been changed elsewhere since.
 */
class FlagChanges {

    private val clock = AtomicLong()
    private val _all = MutableStateFlow<Map<FlagKey, FlagChange>>(emptyMap())
    val all: StateFlow<Map<FlagKey, FlagChange>> = _all

    /** The age of rows that are requested now, see [Bookmark.requestedAt]. */
    fun now(): Long = clock.incrementAndGet()

    fun set(id: String, flag: String, value: Boolean) = _all.update { all ->
        val current = all[id to flag]
        val before = if (current?.isOnItsWay == true) current.before else current
        all + ((id to flag) to FlagChange(value, before = before))
    }

    /** Whether [value] is what the user set last. */
    fun isLatest(id: String, flag: String, value: Boolean) = _all.value[id to flag]?.value == value

    /** The server has [value]. A newer change that is still on its way stays in place. */
    fun confirm(id: String, flag: String, value: Boolean) = _all.update { all ->
        val current = all[id to flag]
        val confirmed = FlagChange(value, since = now())
        all + ((id to flag) to when {
            current == null || current.value == value -> confirmed
            current.isOnItsWay -> current.copy(before = confirmed)
            else -> current
        })
    }

    /** [value] won't reach the server, so rows show again what that has. */
    fun drop(id: String, flag: String, value: Boolean) = _all.update { all ->
        val current = all[id to flag]
        when {
            current == null || !current.isOnItsWay || current.value != value -> all
            current.before == null -> all - (id to flag)
            else -> all + ((id to flag) to current.before)
        }
    }

    fun clear() = _all.update { emptyMap() }
}

/** This row with the [changes] that are newer than it. */
fun Bookmark.withChanges(changes: Map<FlagKey, FlagChange>): Bookmark {
    fun current(flag: String, loaded: Boolean) =
        changes[id to flag]?.takeIf { it.since > requestedAt }?.value ?: loaded
    return copy(
        archived = current(PendingOpEntity.TYPE_ARCHIVED, archived),
        favourited = current(PendingOpEntity.TYPE_FAVOURITED, favourited),
    )
}
