package io.b8z.splatstudio

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import java.io.File
import java.io.FileOutputStream

object ImageUtil {
    /** YUV_420_888 (any strides) -> NV21. */
    fun yuvToNv21(image: Image): ByteArray {
        val w = image.width
        val h = image.height
        val out = ByteArray(w * h + 2 * ((w + 1) / 2) * ((h + 1) / 2))
        val yP = image.planes[0]
        val uP = image.planes[1]
        val vP = image.planes[2]
        val yBuf = yP.buffer
        val yRow = yP.rowStride
        val yPix = yP.pixelStride
        var o = 0
        if (yPix == 1) {
            for (r in 0 until h) {
                yBuf.position(r * yRow)
                yBuf.get(out, o, w)
                o += w
            }
        } else {
            for (r in 0 until h) for (c in 0 until w) out[o++] = yBuf.get(r * yRow + c * yPix)
        }
        val uBuf = uP.buffer
        val vBuf = vP.buffer
        val uvRow = uP.rowStride
        val uvPix = uP.pixelStride
        o = w * h
        val ch = h / 2
        val cw = w / 2
        for (r in 0 until ch) {
            val base = r * uvRow
            for (c in 0 until cw) {
                val i = base + c * uvPix
                out[o++] = vBuf.get(i)
                out[o++] = uBuf.get(i)
            }
        }
        return out
    }

    fun writeJpeg(nv21: ByteArray, w: Int, h: Int, file: File, quality: Int = 92) {
        FileOutputStream(file).use { YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), quality, it) }
    }

    /** RGB (0..255) of pixel (x, y) in an NV21 buffer. */
    fun rgbAt(nv21: ByteArray, w: Int, h: Int, x: Int, y: Int): IntArray {
        val xx = x.coerceIn(0, w - 1)
        val yy = y.coerceIn(0, h - 1)
        val Y = (nv21[yy * w + xx].toInt() and 0xff).toFloat()
        val vi = w * h + (yy / 2) * w + (xx / 2) * 2
        val V = (nv21[vi].toInt() and 0xff) - 128f
        val U = (nv21[vi + 1].toInt() and 0xff) - 128f
        val r = (Y + 1.402f * V).toInt().coerceIn(0, 255)
        val g = (Y - 0.344f * U - 0.714f * V).toInt().coerceIn(0, 255)
        val b = (Y + 1.772f * U).toInt().coerceIn(0, 255)
        return intArrayOf(r, g, b)
    }

    /** Variance of a 3x3 Laplacian on a subsampled Y plane: higher = sharper. */
    fun sharpness(nv21: ByteArray, w: Int, h: Int, step: Int = 4): Double {
        var sum = 0.0
        var sum2 = 0.0
        var n = 0
        var y = step
        while (y < h - step) {
            var x = step
            while (x < w - step) {
                val c = nv21[y * w + x].toInt() and 0xff
                val l = (nv21[y * w + x - step].toInt() and 0xff) + (nv21[y * w + x + step].toInt() and 0xff) +
                    (nv21[(y - step) * w + x].toInt() and 0xff) + (nv21[(y + step) * w + x].toInt() and 0xff) - 4 * c
                sum += l
                sum2 += l.toDouble() * l
                n++
                x += step
            }
            y += step
        }
        if (n == 0) return 0.0
        val m = sum / n
        return sum2 / n - m * m
    }
}
