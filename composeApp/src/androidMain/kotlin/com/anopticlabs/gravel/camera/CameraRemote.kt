package com.anopticlabs.gravel.camera

import co.touchlab.kermit.Logger
import com.anopticlabs.gravel.watchapp.NativeWatchApp
import com.anopticlabs.gravel.watchapp.NativeWatchAppLink
import io.rebble.libpebblecommon.services.appmessage.AppMessageDictionary
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

// The contract with the camera remote watch app: its UUID, message keys and status codes.
val CAMERA_REMOTE_UUID: Uuid = Uuid.parse("c89a4732-d926-47e8-9a2f-28ca50616f24")

internal object CameraRemoteKeys {
    /** Watch: its AppMessage inbox size. Answered with the current status. */
    const val HELLO = 1
    /** Watch: take a photo after this many seconds. */
    const val SHUTTER = 2
    /** Watch: switch between the rear and the front camera. */
    const val FLIP = 3
    /** Watch: cancel a timed photo. */
    const val CANCEL = 4
    /** Watch: open the camera screen again. */
    const val OPEN = 5
    /** Watch: 1 for colour frames, 0 for grey; with every hello and on a change. */
    const val COLOUR = 6
    const val STATUS = 10
    const val WIDTH = 11
    const val HEIGHT = 12
    const val OFFSET = 13
    const val PIXELS = 14
    /** Phone: the frame's format, [FORMAT_GREY] or [FORMAT_COLOUR]. */
    const val FORMAT = 15
}

enum class CameraRemoteStatus(val code: Int) {
    OPENING(1),
    READY(2),
    SAVED(3),
    FAILED(4),
    NO_PERMISSION(5),
    CLOSED(6),
    OPEN_FAILED(7),
    CAPTURING(8),
}

sealed interface CameraCommand {
    data class Shutter(val delaySeconds: Int) : CameraCommand
    data object Cancel : CameraCommand
    data object Flip : CameraCommand
}

/** Room left in the watch's inbox for the dictionary header and the frame's other tuples. */
internal const val DICT_OVERHEAD = 64

/** Bounds on a frame chunk: the watch app asks for 8200-byte inboxes; a grey frame is 7600 bytes, a colour one 22500. */
internal const val MIN_CHUNK = 256
internal const val MAX_CHUNK = 8192

internal const val MAX_SHUTTER_DELAY_SECONDS = 30

/** The messages that carry [frame], each holding at most [maxChunk] pixel bytes. */
internal fun frameMessages(frame: PreviewFrame, maxChunk: Int): List<AppMessageDictionary> =
    (frame.pixels.indices step maxChunk).map { offset ->
        mapOf(
            CameraRemoteKeys.WIDTH to frame.width.toUShort(),
            CameraRemoteKeys.HEIGHT to frame.height.toUShort(),
            CameraRemoteKeys.OFFSET to offset.toUInt(),
            CameraRemoteKeys.FORMAT to frame.format.toUByte(),
            CameraRemoteKeys.PIXELS to frame.pixels.copyOfRange(offset, minOf(offset + maxChunk, frame.pixels.size)),
        )
    }

/** An integer tuple's value, whichever width and signedness the watch app wrote it with. */
internal fun Any?.asWatchInt(): Long? = when (this) {
    is Long -> this
    is Int -> toLong()
    is Short -> toLong()
    is Byte -> toLong()
    is ULong -> toLong()
    is UInt -> toLong()
    is UShort -> toLong()
    is UByte -> toLong()
    else -> null
}

/**
 * One run of the camera remote watch app, shared by its AppMessage link and the camera screen. The
 * screen offers frames and reports statuses; [pump] sends them, one message at a time, statuses
 * first, and only the newest frame.
 */
class CameraRemoteSession internal constructor() {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val statuses = ConcurrentLinkedQueue<CameraRemoteStatus>()
    private val latestFrame = AtomicReference<PreviewFrame?>(null)
    private val _commands = Channel<CameraCommand>(Channel.UNLIMITED)
    internal val openRequests = Channel<Unit>(Channel.CONFLATED)

    /** 0 until the watch app's hello: nothing is sent before it, since the chunk size comes from it. */
    @Volatile
    internal var maxChunk = 0
        private set

    /** The camera's state as the watch was last told it; SAVED and FAILED are events, not states. */
    @Volatile
    var state = CameraRemoteStatus.OPENING
        private set

    /** The frame format the watch asked for: colour until it says grey. */
    @Volatile
    var format = FORMAT_COLOUR
        private set

    /** The watch's commands, in order, for the camera screen. */
    val commands: ReceiveChannel<CameraCommand> get() = _commands

    /** Whether the camera screen should encode a frame: the watch said hello and has the last one. */
    fun wantsFrame(): Boolean = maxChunk > 0 && latestFrame.get() == null

    fun offerFrame(frame: PreviewFrame) {
        latestFrame.set(frame)
        wake.trySend(Unit)
    }

    fun report(status: CameraRemoteStatus) {
        if (status != CameraRemoteStatus.SAVED && status != CameraRemoteStatus.FAILED) state = status
        statuses.add(status)
        wake.trySend(Unit)
    }

    internal fun onWatchMessage(data: AppMessageDictionary) {
        data[CameraRemoteKeys.HELLO].asWatchInt()?.let { inbox ->
            maxChunk = (inbox - DICT_OVERHEAD).coerceIn(MIN_CHUNK.toLong(), MAX_CHUNK.toLong()).toInt()
            statuses.add(state)
            wake.trySend(Unit)
        }
        data[CameraRemoteKeys.COLOUR].asWatchInt()?.let { colour ->
            format = if (colour != 0L) FORMAT_COLOUR else FORMAT_GREY
        }
        data[CameraRemoteKeys.SHUTTER].asWatchInt()?.let { delay ->
            _commands.trySend(CameraCommand.Shutter(delay.coerceIn(0, MAX_SHUTTER_DELAY_SECONDS.toLong()).toInt()))
        }
        if (CameraRemoteKeys.CANCEL in data) _commands.trySend(CameraCommand.Cancel)
        if (CameraRemoteKeys.FLIP in data) _commands.trySend(CameraCommand.Flip)
        if (CameraRemoteKeys.OPEN in data) openRequests.trySend(Unit)
    }

    internal suspend fun pump(link: NativeWatchAppLink): Nothing {
        while (true) {
            val status = statuses.poll()
            if (status != null) {
                link.send(mapOf(CameraRemoteKeys.STATUS to status.code.toUByte()))
                continue
            }
            val frame = latestFrame.get()
            if (frame != null && maxChunk > 0) {
                for (message in frameMessages(frame, maxChunk)) {
                    // A refused chunk drops the frame; the watch starts over at the next offset 0.
                    if (!link.send(message)) break
                }
                latestFrame.compareAndSet(frame, null)
                continue
            }
            wake.receive()
        }
    }

    internal fun close() {
        _commands.close()
    }
}

/**
 * The camera remote watch app, run by Gravel itself: while it runs, the camera screen
 * ([CameraRemoteActivity]) serves its [session]. A screen that has not started the camera
 * [openTimeout] after it was asked to open is reported as [CameraRemoteStatus.OPEN_FAILED].
 */
class CameraRemote(
    private val openCameraScreen: () -> Unit,
    private val openTimeout: Duration = 10.seconds,
) : NativeWatchApp {
    override val appUuid: Uuid = CAMERA_REMOTE_UUID

    private val _session = MutableStateFlow<CameraRemoteSession?>(null)

    /** The running watch app's session; null while the watch app is closed. */
    val session: StateFlow<CameraRemoteSession?> = _session.asStateFlow()

    override suspend fun run(link: NativeWatchAppLink) {
        val session = CameraRemoteSession()
        _session.value = session
        try {
            coroutineScope {
                launch { link.inbound.collect { session.onWatchMessage(it) } }
                launch {
                    session.openRequests.receiveAsFlow().collectLatest {
                        if (session.state == CameraRemoteStatus.READY) return@collectLatest
                        if (session.state != CameraRemoteStatus.OPENING) session.report(CameraRemoteStatus.OPENING)
                        open(session)
                    }
                }
                session.openRequests.trySend(Unit)
                session.pump(link)
            }
        } finally {
            _session.compareAndSet(session, null)
            session.close()
        }
    }

    private suspend fun open(session: CameraRemoteSession) {
        try {
            openCameraScreen()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(e) { "the camera screen could not be opened" }
        }
        delay(openTimeout)
        if (session.state == CameraRemoteStatus.OPENING) {
            logger.w { "the camera screen did not start within $openTimeout" }
            session.report(CameraRemoteStatus.OPEN_FAILED)
        }
    }

    private companion object {
        val logger = Logger.withTag("CameraRemote")
    }
}
