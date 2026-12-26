package com.anopticlabs.gravel.camera

import com.anopticlabs.gravel.watchapp.NativeWatchAppLink
import io.rebble.libpebblecommon.services.appmessage.AppMessageDictionary
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class CameraRemoteTest {
    private class FakeLink(private val accept: (AppMessageDictionary) -> Boolean = { true }) : NativeWatchAppLink {
        val fromWatch = Channel<AppMessageDictionary>(Channel.UNLIMITED)
        val sent = mutableListOf<AppMessageDictionary>()
        override val inbound: Flow<AppMessageDictionary> = fromWatch.receiveAsFlow()
        override suspend fun send(data: AppMessageDictionary): Boolean {
            sent += data
            return accept(data)
        }

        fun statuses() = sent.mapNotNull { it[CameraRemoteKeys.STATUS] }.map { (it as UByte).toInt() }
        fun frames() = sent.filter { CameraRemoteKeys.PIXELS in it }
    }

    private fun frame(size: Int) = PreviewFrame(150, 200, FORMAT_GREY, ByteArray(size) { it.toByte() })

    @Test
    fun aFrameIsSplitIntoChunksTheWatchHasRoomFor() {
        val messages = frameMessages(frame(7600), maxChunk = 3000)
        assertEquals(listOf(0u, 3000u, 6000u), messages.map { it[CameraRemoteKeys.OFFSET] })
        assertEquals(listOf(3000, 3000, 1600), messages.map { (it[CameraRemoteKeys.PIXELS] as ByteArray).size })
        assertTrue(messages.all { it[CameraRemoteKeys.WIDTH] == 150.toUShort() && it[CameraRemoteKeys.HEIGHT] == 200.toUShort() })
        assertTrue(messages.all { it[CameraRemoteKeys.FORMAT] == FORMAT_GREY.toUByte() })
        assertContentEquals(frame(7600).pixels, messages.flatMap { (it[CameraRemoteKeys.PIXELS] as ByteArray).toList() }.toByteArray())
        assertEquals(1, frameMessages(frame(7600), maxChunk = 8136).size, "the watch app's 8200-byte inbox takes a frame whole")
    }

    @Test
    fun watchIntegersAreReadWhateverTheirWidth() {
        assertEquals(8200L, (8200L as Any).asWatchInt())
        assertEquals(3L, 3.toULong().asWatchInt())
        assertEquals(3L, 3.toUByte().asWatchInt())
        assertNull("3".asWatchInt())
        assertNull(null.asWatchInt())
    }

    @Test
    fun nothingIsSentBeforeTheHelloAndEveryHelloIsAnsweredWithTheState() = runTest {
        val session = CameraRemoteSession()
        val link = FakeLink()
        val pump = launch { session.pump(link) }
        session.offerFrame(frame(100))
        runCurrent()
        assertTrue(link.sent.isEmpty(), "no chunk size yet")
        assertEquals(false, session.wantsFrame())

        session.onWatchMessage(mapOf(CameraRemoteKeys.HELLO to 8200L))
        runCurrent()
        assertEquals(listOf(CameraRemoteStatus.OPENING.code), link.statuses())
        assertEquals(1, link.frames().size, "the frame offered before the hello goes once there is room")
        assertTrue(session.wantsFrame())

        session.report(CameraRemoteStatus.READY)
        session.onWatchMessage(mapOf(CameraRemoteKeys.HELLO to 8200L))
        runCurrent()
        assertEquals(listOf(1, 2, 2), link.statuses())
        pump.cancel()
    }

    @Test
    fun statusesGoBeforeFramesAndOnlyTheNewestFrameIsSent() = runTest {
        val session = CameraRemoteSession()
        val link = FakeLink()
        session.onWatchMessage(mapOf(CameraRemoteKeys.HELLO to 8200L))
        session.offerFrame(frame(10))
        session.offerFrame(frame(20))
        session.report(CameraRemoteStatus.READY)
        val pump = launch { session.pump(link) }
        runCurrent()
        assertEquals(listOf(1, 2), link.statuses())
        assertEquals(listOf(20), link.frames().map { (it[CameraRemoteKeys.PIXELS] as ByteArray).size })
        assertEquals(CameraRemoteKeys.STATUS, link.sent.first().keys.single())
        pump.cancel()
    }

    @Test
    fun aRefusedChunkDropsTheRestOfItsFrame() = runTest {
        val session = CameraRemoteSession()
        val link = FakeLink(accept = { it[CameraRemoteKeys.OFFSET] != 256u })
        session.onWatchMessage(mapOf(CameraRemoteKeys.HELLO to 0L)) // the smallest chunk: 256 bytes
        val pump = launch { session.pump(link) }
        session.offerFrame(frame(1000))
        runCurrent()
        assertEquals(listOf(0u, 256u), link.frames().map { it[CameraRemoteKeys.OFFSET] })
        assertTrue(session.wantsFrame(), "the next frame is wanted")
        pump.cancel()
    }

    @Test
    fun theWatchChoosesColourOrGrey() {
        val session = CameraRemoteSession()
        assertEquals(FORMAT_COLOUR, session.format, "colour until the watch says otherwise")
        session.onWatchMessage(mapOf(CameraRemoteKeys.HELLO to 8200L, CameraRemoteKeys.COLOUR to 0L))
        assertEquals(FORMAT_GREY, session.format)
        session.onWatchMessage(mapOf(CameraRemoteKeys.COLOUR to 1L))
        assertEquals(FORMAT_COLOUR, session.format)
    }

    @Test
    fun watchCommandsReachTheCameraScreenInOrder() {
        val session = CameraRemoteSession()
        session.onWatchMessage(mapOf(CameraRemoteKeys.SHUTTER to 3L))
        session.onWatchMessage(mapOf(CameraRemoteKeys.CANCEL to 1L))
        session.onWatchMessage(mapOf(CameraRemoteKeys.FLIP to 1L))
        session.onWatchMessage(mapOf(CameraRemoteKeys.SHUTTER to 600L))
        val commands = List(4) { session.commands.tryReceive().getOrNull() }
        assertEquals(
            listOf(CameraCommand.Shutter(3), CameraCommand.Cancel, CameraCommand.Flip, CameraCommand.Shutter(MAX_SHUTTER_DELAY_SECONDS)),
            commands,
        )
    }

    @Test
    fun aScreenThatDoesNotStartIsReportedAndTheWatchCanAskAgain() = runTest {
        var opens = 0
        val remote = CameraRemote(openCameraScreen = { opens++ }, openTimeout = 10.seconds)
        val link = FakeLink()
        val run = launch { remote.run(link) }
        runCurrent()
        val session = assertNotNull(remote.session.value)
        assertEquals(1, opens)
        link.fromWatch.send(mapOf(CameraRemoteKeys.HELLO to 8200L))
        advanceTimeBy(11.seconds)
        runCurrent()
        assertEquals(CameraRemoteStatus.OPEN_FAILED, session.state)
        assertEquals(listOf(1, 7), link.statuses())

        link.fromWatch.send(mapOf(CameraRemoteKeys.OPEN to 1L))
        runCurrent()
        assertEquals(2, opens)
        session.report(CameraRemoteStatus.READY)
        advanceTimeBy(11.seconds)
        runCurrent()
        assertEquals(CameraRemoteStatus.READY, session.state, "a screen that started is not reported")

        link.fromWatch.send(mapOf(CameraRemoteKeys.OPEN to 1L))
        runCurrent()
        assertEquals(2, opens, "an open camera is not opened again")

        run.cancel()
        runCurrent()
        assertNull(remote.session.value, "the screen finishes once the watch app closes")
    }
}
