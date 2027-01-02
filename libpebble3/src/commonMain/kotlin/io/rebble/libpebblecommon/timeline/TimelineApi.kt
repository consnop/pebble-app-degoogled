package io.rebble.libpebblecommon.timeline

import io.rebble.libpebblecommon.connection.Timeline
import io.rebble.libpebblecommon.database.dao.LockerEntryRealDao
import io.rebble.libpebblecommon.database.dao.TimelinePinRealDao
import io.rebble.libpebblecommon.database.entity.TimelinePin
import io.rebble.libpebblecommon.di.LibPebbleCoroutineScope
import kotlinx.coroutines.launch
import kotlin.uuid.Uuid

class TimelineApi(
    private val timelinePinRealDao: TimelinePinRealDao,
    private val lockerEntryDao: LockerEntryRealDao,
    private val libPebbleCoroutineScope: LibPebbleCoroutineScope,
) : Timeline {
    override fun insertOrReplace(pin: TimelinePin) {
        libPebbleCoroutineScope.launch {
            timelinePinRealDao.insertOrReplace(pin)
        }
    }

    override fun delete(pinUuid: Uuid) {
        libPebbleCoroutineScope.launch {
            timelinePinRealDao.markForDeletion(pinUuid)
        }
    }

    // Gravel
    override suspend fun syncPins(parentId: Uuid, pins: List<TimelinePin>) {
        val wanted = if (lockerEntryDao.getEntry(parentId) == null) emptyList() else pins
        val changes = pinChanges(timelinePinRealDao.getPinsForWatchapp(parentId), wanted)
        if (changes.insert.isNotEmpty()) timelinePinRealDao.insertOrReplace(changes.insert)
        if (changes.delete.isNotEmpty()) timelinePinRealDao.markAllForDeletion(changes.delete)
    }
}

internal data class PinChanges(val insert: List<TimelinePin>, val delete: List<Uuid>)

/** What turns [existing] into [wanted]. Pins with the same backingId are the same one and keep its id. */
internal fun pinChanges(existing: List<TimelinePin>, wanted: List<TimelinePin>): PinChanges {
    val known = existing.groupBy { it.backingId }
    val insert = wanted.mapNotNull { pin ->
        val old = known[pin.backingId]?.first() ?: return@mapNotNull pin
        pin.copy(itemId = old.itemId).takeIf { it.recordHashCode() != old.recordHashCode() }
    }
    val backingIds = wanted.mapTo(HashSet()) { it.backingId }
    val kept = known.filterKeys { it in backingIds }.values.mapTo(HashSet()) { it.first().itemId }
    return PinChanges(insert, existing.map { it.itemId }.filter { it !in kept })
}
