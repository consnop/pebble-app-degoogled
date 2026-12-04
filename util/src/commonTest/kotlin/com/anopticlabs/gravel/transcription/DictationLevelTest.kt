package com.anopticlabs.gravel.transcription

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DictationLevelTest {
    private val rate = 16000

    private fun pcmOf(samples: IntArray): ByteArray = ByteArray(samples.size * 2).also {
        for (i in samples.indices) {
            it[i * 2] = samples[i].toByte()
            it[i * 2 + 1] = (samples[i] shr 8).toByte()
        }
    }

    private fun samplesOf(pcm: ByteArray): IntArray = IntArray(pcm.size / 2) { i ->
        (pcm[i * 2].toInt() and 0xFF) or (pcm[i * 2 + 1].toInt() shl 8)
    }

    private fun tone(count: Int, amplitude: Double) =
        IntArray(count) { (amplitude * sin(2 * PI * 440 * it / rate)).toInt() }

    private fun rmsDbfs(samples: IntArray): Double =
        20 * log10(sqrt(samples.sumOf { it.toDouble() * it } / samples.size) / 32768)

    @Test
    fun cutsTheStartBurstAndTheStopClick() {
        val speech = tone(rate, 300.0)
        val recording = IntArray(rate * 120 / 1000) { 30000 } + speech + IntArray(rate * 60 / 1000) { -30000 }
        val out = samplesOf(levelDictation(pcmOf(recording), rate))
        assertEquals(speech.size, out.size)
        assertTrue(out.all { abs(it) < 30000 }, "the loud edges are gone")
    }

    @Test
    fun raisesQuietSpeechToMinusTwentyDbfs() {
        val out = samplesOf(levelDictation(pcmOf(tone(rate * 2, 400.0)), rate))
        assertEquals(-20.0, rmsDbfs(out), 0.5)
    }

    @Test
    fun capsTheGainForNearSilence() {
        val out = samplesOf(levelDictation(pcmOf(tone(rate * 2, 10.0)), rate))
        assertTrue(out.maxOf { abs(it) } <= 10 * 20 + 1, "at most 20x")
    }

    @Test
    fun leavesLoudSpeechAlone() {
        val loud = tone(rate * 2, 8000.0)
        val out = samplesOf(levelDictation(pcmOf(loud), rate))
        val trimmed = loud.copyOfRange(rate * 120 / 1000, loud.size - rate * 60 / 1000)
        assertContentEquals(trimmed, out)
    }

    @Test
    fun aTapIsLimitedNotWrapped() {
        val samples = tone(rate * 2, 400.0)
        for (i in rate until rate + 200) samples[i] = if (i % 2 == 0) 20000 else -20000
        val out = samplesOf(levelDictation(pcmOf(samples), rate))
        val tap = out.copyOfRange(rate - rate * 120 / 1000, rate - rate * 120 / 1000 + 200)
        assertTrue(tap.all { abs(it) in 16384..32767 }, "squashed toward full scale with signs kept")
        assertTrue(tap.indices.all { (tap[it] > 0) == (samples[rate + it] > 0) })
    }

    @Test
    fun aRecordingTooShortToTrimIsOnlyLeveled() {
        val short = tone(rate * 300 / 1000, 400.0)
        assertEquals(short.size, samplesOf(levelDictation(pcmOf(short), rate)).size)
    }

    @Test
    fun softLimitIsIdentityBelowTheKneeAndStaysBelowFullScale() {
        assertEquals(0.3, softLimit(0.3))
        assertEquals(-0.5, softLimit(-0.5))
        assertTrue(softLimit(5.0) < 1.0 && softLimit(5.0) > 0.99)
        assertTrue(softLimit(-5.0) > -1.0)
    }
}
