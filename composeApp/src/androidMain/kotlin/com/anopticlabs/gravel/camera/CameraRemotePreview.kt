package com.anopticlabs.gravel.camera

/**
 * A preview frame as the camera remote watch app takes it, in one of two [format]s:
 * [FORMAT_GREY], 2 bits a pixel (0 black to 3 white), leftmost pixel in the top bits, rows of
 * `(width + 3) / 4` bytes; or [FORMAT_COLOUR], the watch's 64 colours as 6 bits a pixel (2 each of
 * red, green, blue), packed four pixels to three bytes with no row padding.
 */
class PreviewFrame(val width: Int, val height: Int, val format: Int, val pixels: ByteArray)

internal const val FORMAT_GREY = 2
internal const val FORMAT_COLOUR = 6

/** The frame's long and short side; 3:4 fits the watch's 200x228 screen above the app's status bar. */
internal const val PREVIEW_LONG = 200
internal const val PREVIEW_SHORT = 150

private val BAYER_4X4 = intArrayOf(0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5)

/**
 * A YUV_420_888 camera image copied out of its planes: [y] at full resolution with [yRowStride];
 * [u] and [v] at half resolution with [uvRowStride] and [uvPixelStride], or null for a grey frame.
 */
class YuvImage(
    val width: Int,
    val height: Int,
    val y: ByteArray,
    val yRowStride: Int,
    val u: ByteArray? = null,
    val v: ByteArray? = null,
    val uvRowStride: Int = 0,
    val uvPixelStride: Int = 1,
)

/**
 * Turns a camera image into a [PreviewFrame] of [format]: turned upright by [rotationDegrees]
 * (clockwise, as CameraX's `ImageInfo.rotationDegrees` gives it), mirrored if [mirror],
 * centre-cropped to 3:4 or 4:3, box-averaged down, and ordered-dithered to the watch's levels,
 * which keeps a still scene's pattern still from frame to frame. A grey frame is also stretched
 * between its 2nd and 98th percentile; colour is left as the camera exposed it.
 */
fun encodePreview(image: YuvImage, rotationDegrees: Int, mirror: Boolean, format: Int): PreviewFrame {
    val width = image.width
    val height = image.height
    require(rotationDegrees in setOf(0, 90, 180, 270)) { "rotation $rotationDegrees" }
    require(format == FORMAT_GREY || format == FORMAT_COLOUR) { "format $format" }
    require(width > 0 && height > 0 && image.yRowStride >= width && image.y.size >= image.yRowStride * (height - 1) + width)
    val colour = format == FORMAT_COLOUR
    val u = image.u
    val v = image.v
    if (colour) {
        require(u != null && v != null)
        val last = (height - 1) / 2 * image.uvRowStride + (width - 1) / 2 * image.uvPixelStride
        require(image.uvPixelStride >= 1 && u.size > last && v.size > last)
    }
    val sideways = rotationDegrees == 90 || rotationDegrees == 270
    val uprightW = if (sideways) height else width
    val uprightH = if (sideways) width else height
    val outW = if (uprightH > uprightW) PREVIEW_SHORT else PREVIEW_LONG
    val outH = if (uprightH > uprightW) PREVIEW_LONG else PREVIEW_SHORT
    val cropW: Int
    val cropH: Int
    if (uprightW.toLong() * outH > uprightH.toLong() * outW) {
        cropW = uprightH * outW / outH
        cropH = uprightH
    } else {
        cropW = uprightW
        cropH = uprightW * outH / outW
    }
    val cropX = (uprightW - cropW) / 2
    val cropY = (uprightH - cropH) / 2

    // Upright coordinates to the sensor's.
    fun sensorX(ux: Int, uy: Int): Int = when (rotationDegrees) {
        0 -> ux
        90 -> uy
        180 -> width - 1 - ux
        else -> width - 1 - uy
    }
    fun sensorY(ux: Int, uy: Int): Int = when (rotationDegrees) {
        0 -> uy
        90 -> height - 1 - ux
        180 -> height - 1 - uy
        else -> ux
    }

    val count = outW * outH
    val lumas = IntArray(count)
    val us = if (colour) IntArray(count) else null
    val vs = if (colour) IntArray(count) else null
    for (oy in 0 until outH) {
        val y0 = cropY + oy * cropH / outH
        val y1 = maxOf(y0 + 1, cropY + (oy + 1) * cropH / outH)
        for (ox in 0 until outW) {
            val x0 = cropX + ox * cropW / outW
            val x1 = maxOf(x0 + 1, cropX + (ox + 1) * cropW / outW)
            var sumY = 0
            var sumU = 0
            var sumV = 0
            for (uy in y0 until y1) {
                for (uxRaw in x0 until x1) {
                    val ux = if (mirror) uprightW - 1 - uxRaw else uxRaw
                    val sx = sensorX(ux, uy)
                    val sy = sensorY(ux, uy)
                    sumY += image.y[sy * image.yRowStride + sx].toInt() and 0xFF
                    if (colour) {
                        val c = sy / 2 * image.uvRowStride + sx / 2 * image.uvPixelStride
                        sumU += u!![c].toInt() and 0xFF
                        sumV += v!![c].toInt() and 0xFF
                    }
                }
            }
            val n = (y1 - y0) * (x1 - x0)
            val i = oy * outW + ox
            lumas[i] = sumY / n
            if (colour) {
                us!![i] = sumU / n
                vs!![i] = sumV / n
            }
        }
    }
    val pixels = if (colour) packColour(lumas, us!!, vs!!, outW, outH) else packGrey(lumas, outW, outH)
    return PreviewFrame(outW, outH, format, pixels)
}

/** One channel value (0 to 255) at ([x], [y]) ordered-dithered to 0 to 3. */
private fun dither(value: Int, x: Int, y: Int): Int {
    val threshold = (BAYER_4X4[(y and 3) * 4 + (x and 3)] * 2 + 1) * 255 / 32
    return minOf(3, (value.coerceIn(0, 255) * 3 + threshold) / 255)
}

private fun packGrey(lumas: IntArray, w: Int, h: Int): ByteArray {
    val histogram = IntArray(256)
    for (l in lumas) histogram[l]++
    var lo = percentile(histogram, lumas.size, 2)
    var hi = percentile(histogram, lumas.size, 98)
    // A flat scene (a wall, a covered lens) is stretched only a little, so noise stays noise.
    if (hi - lo < 48) {
        val mid = (hi + lo) / 2
        lo = maxOf(0, mid - 24)
        hi = minOf(255, mid + 24)
    }
    val stride = (w + 3) / 4
    val out = ByteArray(stride * h)
    for (y in 0 until h) {
        for (x in 0 until w) {
            val level = dither((lumas[y * w + x] - lo) * 255 / (hi - lo), x, y)
            val i = y * stride + x / 4
            out[i] = (out[i].toInt() or (level shl (6 - 2 * (x and 3)))).toByte()
        }
    }
    return out
}

// Full-range BT.601, as camera YUV_420_888 frames come; the coefficients are scaled by 256.
private fun packColour(lumas: IntArray, us: IntArray, vs: IntArray, w: Int, h: Int): ByteArray {
    require(w * h % 4 == 0)
    val out = ByteArray(w * h * 3 / 4)
    var acc = 0
    var accPixels = 0
    var o = 0
    for (y in 0 until h) {
        for (x in 0 until w) {
            val i = y * w + x
            val l = lumas[i]
            val cb = us[i] - 128
            val cr = vs[i] - 128
            val r = dither(l + (359 * cr shr 8), x, y)
            val g = dither(l - ((88 * cb + 183 * cr) shr 8), x, y)
            val b = dither(l + (454 * cb shr 8), x, y)
            acc = (acc shl 6) or (r shl 4) or (g shl 2) or b
            if (++accPixels == 4) {
                out[o++] = (acc shr 16).toByte()
                out[o++] = (acc shr 8).toByte()
                out[o++] = acc.toByte()
                acc = 0
                accPixels = 0
            }
        }
    }
    return out
}

private fun percentile(histogram: IntArray, count: Int, percent: Int): Int {
    val want = count * percent / 100
    var seen = 0
    for (v in histogram.indices) {
        seen += histogram[v]
        if (seen > want) return v
    }
    return 255
}
