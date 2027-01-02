package io.rebble.libpebblecommon.timeline

import io.rebble.libpebblecommon.database.entity.TimelinePin
import io.rebble.libpebblecommon.database.entity.buildTimelinePin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlin.uuid.Uuid

class PinChangesTest {
    private val app = Uuid.parse("1c9da94b-ab03-43e2-83e1-38409d55d9b7")

    private fun pin(key: String, name: String = key) = buildTimelinePin(app, Instant.fromEpochSeconds(1000)) {
        backingId = key
        attributes { title { name } }
    }

    @Test
    fun onlyNewAndChangedPinsAreWrittenAndChangedOnesKeepTheirId() {
        val same = pin("same")
        val renamed = pin("renamed", "before")
        val gone = pin("gone")
        val changes = pinChanges(listOf(same, renamed, gone), listOf(pin("same"), pin("renamed", "after"), pin("new")))
        assertEquals(listOf<String?>("renamed", "new"), changes.insert.map { it.backingId })
        assertEquals(renamed.itemId, changes.insert.first().itemId)
        assertEquals(listOf(gone.itemId), changes.delete)
    }

    @Test
    fun withoutWantedPinsAllGo() {
        val pins = listOf(pin("a"), pin("b"))
        assertEquals(PinChanges(emptyList<TimelinePin>(), pins.map { it.itemId }), pinChanges(pins, emptyList()))
    }
}
