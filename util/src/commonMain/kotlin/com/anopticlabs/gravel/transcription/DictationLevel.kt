package com.anopticlabs.gravel.transcription

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Gravel: readies a watch dictation (16-bit little-endian mono PCM) for a speech recognizer.
 * Watch recordings open with a ~70 ms burst while the mic settles and close with the stop
 * button's click, 20-30 dB above speech at about -40 dBFS. This cuts both off (unless the
 * recording is too short), raises the level, and soft-limits taps that would clip at that gain.
 */
fun levelDictation(pcm: ByteArray, sampleRate: Int): ByteArray {
    val total = pcm.size / 2
    val lead = sampleRate * LEAD_MS / 1000
    val tail = sampleRate * TAIL_MS / 1000
    val (from, to) = if (total > lead + tail + sampleRate * MIN_KEPT_MS / 1000) lead to total - tail else 0 to total
    if (to <= from) return pcm
    val samples = IntArray(to - from) { i ->
        val o = (from + i) * 2
        (pcm[o].toInt() and 0xFF) or (pcm[o + 1].toInt() shl 8)
    }
    val gain = levelGain(samples, sampleRate)
    val out = ByteArray(samples.size * 2)
    for (i in samples.indices) {
        val v = softLimit(samples[i] * gain / FULL_SCALE)
        val s = (v * FULL_SCALE).roundToInt().coerceIn(-Short.MAX_VALUE.toInt(), Short.MAX_VALUE.toInt())
        out[i * 2] = s.toByte()
        out[i * 2 + 1] = (s shr 8).toByte()
    }
    return out
}

/** The gain that brings the 90th percentile of 20 ms frame RMS levels to [TARGET_RMS], within 1..[MAX_GAIN]. */
internal fun levelGain(samples: IntArray, sampleRate: Int): Double {
    val frame = sampleRate / 50
    if (frame <= 0 || samples.size < frame) return 1.0
    val levels = DoubleArray(samples.size / frame) { f ->
        var sum = 0.0
        for (i in f * frame until (f + 1) * frame) sum += samples[i].toDouble() * samples[i]
        sqrt(sum / frame)
    }
    levels.sort()
    val loud = levels[(levels.size * 9 / 10).coerceAtMost(levels.size - 1)]
    if (loud <= 0.0) return 1.0
    return (TARGET_RMS / loud).coerceIn(1.0, MAX_GAIN)
}

/** Identity up to [KNEE] of full scale, then bends toward full scale without reaching it. */
internal fun softLimit(x: Double): Double {
    val a = abs(x)
    if (a <= KNEE) return x
    val bent = KNEE + (1 - KNEE) * tanh((a - KNEE) / (1 - KNEE))
    return if (x < 0) -bent else bent
}

private const val LEAD_MS = 120
private const val TAIL_MS = 60
private const val MIN_KEPT_MS = 200
private const val FULL_SCALE = 32768.0
private const val TARGET_RMS = 3276.8 // -20 dBFS
private const val MAX_GAIN = 20.0 // +26 dB
private const val KNEE = 0.5
