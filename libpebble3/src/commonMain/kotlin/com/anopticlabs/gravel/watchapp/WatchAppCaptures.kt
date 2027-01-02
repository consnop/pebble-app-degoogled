package com.anopticlabs.gravel.watchapp

import co.touchlab.kermit.Logger
import io.rebble.libpebblecommon.database.entity.BaseAction
import io.rebble.libpebblecommon.database.entity.TimelinePin
import io.rebble.libpebblecommon.services.appmessage.AppMessageData
import io.rebble.libpebblecommon.services.appmessage.AppMessageDictionary
import io.rebble.libpebblecommon.services.blobdb.TimelineActionResult
import io.rebble.libpebblecommon.voice.VoiceEncoderInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlin.uuid.Uuid

/**
 * A watch app whose recordings and AppMessages the embedding app takes itself, in place of
 * dictation and of any companion app. libpebble3 routes on [appUuid] alone, which any watch app
 * can declare: whether the copy on the watch is one to accept is the handler's decision.
 */
interface WatchAppCaptures {
    val appUuid: Uuid

    /**
     * Takes one recording from [appUuid]. Called once the watch has been told to start, without
     * the dictation provider's readiness check; [frames] completes when the watch ends the
     * recording. Returns the text the watch shows, sent under the dictation deadline; blank text
     * is sent as a failed dictation, since the watch rejects a transcription with no words
     * (PebbleOS 70ed290, src/fw/services/voice/transcription.c, transcription_validate).
     */
    suspend fun capture(encoderInfo: VoiceEncoderInfo, frames: Flow<UByteArray>): String

    /** One inbound AppMessage from [appUuid], ACKed once this returns. */
    suspend fun onMessage(data: AppMessageDictionary)
}

/**
 * A watch app the embedding app runs itself over AppMessage, in place of any companion app. Like
 * [WatchAppCaptures], it is routed on [appUuid] alone.
 */
interface NativeWatchApp {
    val appUuid: Uuid

    /** Runs while [appUuid] is the watch's running app; cancelled when the app stops or the watch disconnects. */
    suspend fun run(link: NativeWatchAppLink)

    /**
     * Carries out [action], picked on the watch for [pin], one of this app's timeline pins. The app
     * need not be running. Null if it doesn't know the action.
     */
    suspend fun onPinAction(pin: TimelinePin, action: BaseAction): TimelineActionResult? = null
}

/** The running [NativeWatchApp]'s AppMessage link. */
interface NativeWatchAppLink {
    /**
     * The app's messages, each ACKed as it is taken. Collect it for as long as [NativeWatchApp.run]
     * lasts: a message left untaken holds the watch app's outbox until it times out.
     */
    val inbound: Flow<AppMessageDictionary>

    /** Sends [data] to the app; true once the watch ACKs it, false on a NACK or a timeout. */
    suspend fun send(data: AppMessageDictionary): Boolean
}

/** The embedder's [WatchAppCaptures], or none, and the [NativeWatchApp]s it runs. */
class InjectedWatchAppCaptures(
    val captures: WatchAppCaptures?,
    val nativeApps: List<NativeWatchApp> = emptyList(),
) {
    /** Whether the embedder handles [appUuid] itself, so no one else may start a session for it. */
    fun claims(appUuid: Uuid): Boolean = captures?.appUuid == appUuid || nativeApps.any { it.appUuid == appUuid }

    /** Has the native app [pin] belongs to carry out [action]; null if there is none or it doesn't know the action. */
    suspend fun onPinAction(pin: TimelinePin, action: BaseAction): TimelineActionResult? =
        nativeApps.firstOrNull { it.appUuid == pin.content.parentId }?.onPinAction(pin, action)
}

/**
 * Starts the session of the running app [appUuid]: [relay] for the embedder's capture app, [native]
 * for one of its native apps (neither gets a companion app, so neither reaches its PBW load), else
 * [companions].
 */
suspend fun startAppSession(
    appUuid: Uuid,
    injected: InjectedWatchAppCaptures,
    relay: suspend (WatchAppCaptures) -> Unit,
    native: suspend (NativeWatchApp) -> Unit,
    companions: suspend () -> Unit,
) {
    val captures = injected.captures?.takeIf { it.appUuid == appUuid }
    val nativeApp = injected.nativeApps.firstOrNull { it.appUuid == appUuid }
    when {
        captures != null -> relay(captures)
        nativeApp != null -> native(nativeApp)
        else -> companions()
    }
}

/** Runs [app] on one session's [messages], ACKing each as [NativeWatchAppLink.inbound] takes it. */
suspend fun runNativeWatchApp(
    app: NativeWatchApp,
    messages: Flow<AppMessageData>,
    ack: suspend (transactionId: UByte) -> Unit,
    sendToWatch: suspend (AppMessageDictionary) -> Boolean,
) {
    app.run(object : NativeWatchAppLink {
        override val inbound: Flow<AppMessageDictionary> = messages.map { message ->
            ack(message.transactionId)
            message.data
        }

        override suspend fun send(data: AppMessageDictionary): Boolean = sendToWatch(data)
    })
}

/**
 * Hands each of [messages] to [captures] and then ACKs it, until [messages] ends; a handler
 * failure is logged and the message still ACKed, so the watch app is not left waiting.
 */
suspend fun relayWatchAppMessages(
    messages: Flow<AppMessageData>,
    captures: WatchAppCaptures,
    ack: suspend (transactionId: UByte) -> Unit,
) {
    messages.collect { message ->
        try {
            captures.onMessage(message.data)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(e) { "watch app message not handled" }
        }
        ack(message.transactionId)
    }
}

private val logger = Logger.withTag("WatchAppCaptures")
