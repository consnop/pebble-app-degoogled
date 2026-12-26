package com.anopticlabs.gravel.camera

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CameraRemotePreviewTest {
    // A 32x24 sensor image, black on the left half and white on the right.
    private val width = 32
    private val height = 24
    private val split = ByteArray(width * height) { i -> if (i % width < width / 2) 0 else -1 }

    private fun grey(luma: ByteArray, w: Int, h: Int, rowStride: Int, rotation: Int, mirror: Boolean) =
        encodePreview(YuvImage(w, h, luma, rowStride), rotation, mirror, FORMAT_GREY)

    private fun PreviewFrame.stride() = (width + 3) / 4
    private fun PreviewFrame.pixel(x: Int, y: Int) = (pixels[y * stride() + x / 4].toInt() shr (6 - 2 * (x % 4))) and 3

    @Test
    fun aSensorImageIsTurnedUprightAndMirroredAsAsked() {
        // Corner pixels of the upright frame: top-left, top-right, bottom-left, bottom-right.
        fun corners(rotation: Int, mirror: Boolean): List<Int> {
            val f = grey(split, width, height, width, rotation, mirror)
            return listOf(f.pixel(0, 0), f.pixel(f.width - 1, 0), f.pixel(0, f.height - 1), f.pixel(f.width - 1, f.height - 1))
        }
        assertEquals(listOf(0, 3, 0, 3), corners(0, false))
        assertEquals(listOf(3, 0, 3, 0), corners(0, true))
        assertEquals(listOf(3, 0, 3, 0), corners(180, false))
        // Turned clockwise, the sensor's left edge becomes the top.
        assertEquals(listOf(0, 0, 3, 3), corners(90, false))
        assertEquals(listOf(3, 3, 0, 0), corners(270, false))
    }

    @Test
    fun theFrameIsPortraitOrLandscapeAsTheUprightImageIs() {
        val landscape = grey(split, width, height, width, 0, false)
        assertEquals(PREVIEW_LONG to PREVIEW_SHORT, landscape.width to landscape.height)
        assertEquals(50 * 150, landscape.pixels.size)
        val portrait = grey(split, width, height, width, 90, false)
        assertEquals(PREVIEW_SHORT to PREVIEW_LONG, portrait.width to portrait.height)
        assertEquals(38 * 200, portrait.pixels.size, "150 pixels take 38 bytes a row")
    }

    @Test
    fun aWiderImageIsCroppedToTheMiddle() {
        // 16:9, with black only in the outer 40 columns that a 4:3 crop leaves out.
        val w = 320
        val h = 180
        val luma = ByteArray(w * h) { i -> if (i % w < 40 || i % w >= w - 40) 0 else -1 }
        val frame = grey(luma, w, h, w, 0, false)
        assertTrue(frame.pixels.all { it == (-1).toByte() }, "nothing of the cropped-off edges shows")
    }

    @Test
    fun rowPaddingIsIgnored() {
        val rowStride = width + 16
        val padded = ByteArray(rowStride * height) { i ->
            val x = i % rowStride
            when {
                x >= width -> 77
                x < width / 2 -> 0
                else -> -1
            }
        }
        assertTrue(
            grey(padded, width, height, rowStride, 90, false).pixels
                .contentEquals(grey(split, width, height, width, 90, false).pixels),
        )
    }

    @Test
    fun aGradientKeepsItsOrderAndUsesAllFourGreys() {
        val luma = ByteArray(width * height) { i -> ((i % width) * 255 / (width - 1)).toByte() }
        val frame = grey(luma, width, height, width, 0, false)
        val row = (0 until frame.width).map { frame.pixel(it, 10) }
        assertEquals(setOf(0, 1, 2, 3), row.toSet())
        val quarters = row.chunked(row.size / 4).take(4).map { it.average() }
        assertEquals(quarters.sorted(), quarters, "darker on the left, lighter on the right")
    }

    @Test
    fun aTooShortPlaneIsRefused() {
        assertFailsWith<IllegalArgumentException> { grey(ByteArray(10), width, height, width, 0, false) }
        assertFailsWith<IllegalArgumentException> { grey(split, width, height, width, 45, false) }
        assertFailsWith<IllegalArgumentException>("colour needs the chroma planes") {
            encodePreview(YuvImage(width, height, split, width), 0, false, FORMAT_COLOUR)
        }
    }

    // A flat colour as camera YUV: full-res Y, and U and V interleaved at half resolution (pixel stride 2).
    private fun flat(yValue: Int, uValue: Int, vValue: Int): YuvImage {
        val uvRowStride = width
        val uv = ByteArray(uvRowStride * height / 2)
        val u = ByteArray(uv.size) { if (it % 2 == 0) uValue.toByte() else vValue.toByte() }
        val v = ByteArray(uv.size - 1) { if (it % 2 == 0) vValue.toByte() else uValue.toByte() }
        return YuvImage(width, height, ByteArray(width * height) { yValue.toByte() }, width, u, v, uvRowStride, 2)
    }

    private fun PreviewFrame.colours(): List<Int> {
        val out = ArrayList<Int>()
        for (i in pixels.indices step 3) {
            val bits = ((pixels[i].toInt() and 0xFF) shl 16) or ((pixels[i + 1].toInt() and 0xFF) shl 8) or (pixels[i + 2].toInt() and 0xFF)
            for (k in 3 downTo 0) out += (bits shr (6 * k)) and 0x3F
        }
        return out
    }

    @Test
    fun colourFramesPackSixBitsAPixel() {
        // Pure red, (255, 0, 0), in full-range BT.601.
        val red = encodePreview(flat(76, 85, 255), 90, false, FORMAT_COLOUR)
        assertEquals(PREVIEW_SHORT to PREVIEW_LONG, red.width to red.height)
        assertEquals(150 * 200 * 3 / 4, red.pixels.size)
        assertTrue(red.colours().all { it == 0b110000 }, "every pixel is the watch's pure red")
        val white = encodePreview(flat(255, 128, 128), 0, false, FORMAT_COLOUR)
        assertTrue(white.colours().all { it == 0b111111 })
        val black = encodePreview(flat(0, 128, 128), 0, true, FORMAT_COLOUR)
        assertTrue(black.colours().all { it == 0 })
    }

    @Test
    fun colourFramesTurnLikeGreyOnes() {
        val y = ByteArray(width * height) { i -> if (i % width < width / 2) 0 else -1 }
        val chroma = ByteArray(width * height / 2) { 128.toByte() }
        val image = YuvImage(width, height, y, width, chroma, chroma.copyOf(chroma.size - 1), width, 2)
        val frame = encodePreview(image, 90, false, FORMAT_COLOUR)
        val c = frame.colours()
        assertEquals(0, c.first(), "the sensor's dark left edge is the top")
        assertEquals(0b111111, c.last())
    }
}
