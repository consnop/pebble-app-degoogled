package io.rebble.libpebblecommon.services.blobdb

import io.rebble.libpebblecommon.connection.PebbleProtocolHandler
import io.rebble.libpebblecommon.packets.blobdb.TimelineAction
import io.rebble.libpebblecommon.packets.blobdb.TimelineAttribute
import io.rebble.libpebblecommon.packets.blobdb.TimelineIcon
import io.rebble.libpebblecommon.packets.blobdb.TimelineItem
import io.rebble.libpebblecommon.services.ProtocolService
import io.rebble.libpebblecommon.util.TimelineAttributeFactory
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlin.uuid.Uuid

/**
 * Singleton that handles receiving of timeline actions.
 */
class TimelineService(private val protocolHandler: PebbleProtocolHandler) : ProtocolService {
    val actionInvocations = protocolHandler.inboundMessages
        .filterIsInstance<TimelineAction.InvokeAction>()
        .map {
            val actionId = it.actionID.get()
            val itemId = it.itemID.get()
            val attributes = it.attributes.list
            TimelineActionInvocation(itemId, actionId, attributes)
        }

    inner class TimelineActionInvocation(val itemId: Uuid, val actionId: UByte, val attributes: List<TimelineItem.Attribute>) {
        suspend fun respond(response: TimelineActionResult) {
            protocolHandler.send(response.toPebblePacket(itemId))
        }
    }
}

open class TimelineActionResult(
    val success: Boolean,
    val icon: TimelineIcon,
    val title: String,
    /** Whether the item the action was invoked on is gone with it. */
    val removesPin: Boolean = false,
) {
    open fun toPebblePacket(itemId: Uuid): TimelineAction = TimelineAction.ActionResponse(
        itemId,
        if (success) 0u else 1u,
        listOf(
            TimelineAttributeFactory.largeIcon(icon),
            TimelineAttributeFactory.subtitle(title)
        )
    )
}

/**
 * Asks the user to choose, by title and maybe subtitle. The watch answers by invoking the action
 * [FIRST_ID] + index on the same item.
 */
class TimelineActionQuestion(title: String, val choices: List<Pair<String, String?>>) :
    TimelineActionResult(success = false, icon = TimelineIcon.GenericQuestion, title = title) {
    override fun toPebblePacket(itemId: Uuid): TimelineAction = TimelineAction.ActionQuestion(
        itemId,
        listOf(TimelineAttributeFactory.createTextAttribute(TimelineAttribute.Title, title)),
        choices.mapIndexed { i, (choice, subtitle) ->
            TimelineItem.Action(
                (FIRST_ID + i).toUByte(),
                TimelineItem.Action.Type.Generic,
                listOfNotNull(
                    TimelineAttributeFactory.createTextAttribute(TimelineAttribute.Title, choice),
                    subtitle?.let { TimelineAttributeFactory.subtitle(it) },
                ),
            )
        },
    )

    companion object {
        /** Above the ids of an item's own actions. */
        const val FIRST_ID = 200
    }
}
