package io.b8z.splatstudio

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.ln

class ImporterTest {
    private val shC0 = 0.28209479177387814f

    /** Reads back the float properties of a binary little-endian PLY written by splatToPly. */
    private fun readPly(f: File): Pair<List<String>, FloatArray> {
        val bytes = f.readBytes()
        val text = String(bytes, Charsets.US_ASCII)
        val end = text.indexOf("end_header\n") + "end_header\n".length
        val props = text.substring(0, end).lines().filter { it.startsWith("property float ") }.map { it.removePrefix("property float ") }
        val buf = ByteBuffer.wrap(bytes, end, bytes.size - end).order(ByteOrder.LITTLE_ENDIAN)
        return props to FloatArray((bytes.size - end) / 4) { buf.getFloat() }
    }

    @Test
    fun splatToPlyRoundTripsTheStandardFields() {
        val src = File.createTempFile("studio", ".splat")
        val dst = File.createTempFile("studio", ".ply")
        val b = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        // splat 0: identity rotation, red, half opacity
        b.putFloat(1f).putFloat(2f).putFloat(3f)
        b.putFloat(0.5f).putFloat(0.25f).putFloat(0.125f)
        b.put(255.toByte()).put(0).put(128.toByte()).put(128.toByte())
        b.put(255.toByte()).put(128.toByte()).put(128.toByte()).put(128.toByte())
        // splat 1: degenerate rotation bytes (all 128) must become identity
        b.putFloat(-1f).putFloat(0f).putFloat(0f)
        b.putFloat(1f).putFloat(1f).putFloat(1f)
        b.put(0).put(0).put(0).put(255.toByte())
        b.put(128.toByte()).put(128.toByte()).put(128.toByte()).put(128.toByte())
        src.writeBytes(b.array())

        assertEquals(2, Importer.splatToPly(src, dst))
        val (props, v) = readPly(dst)
        assertEquals(listOf("x", "y", "z", "f_dc_0", "f_dc_1", "f_dc_2", "opacity",
            "scale_0", "scale_1", "scale_2", "rot_0", "rot_1", "rot_2", "rot_3"), props)
        assertEquals(28, v.size)
        val eps = 1e-4f
        assertEquals(1f, v[0], eps); assertEquals(3f, v[2], eps)
        // colour = 0.5 + SH_C0 * dc
        assertEquals(1f, 0.5f + shC0 * v[3], eps)
        assertEquals(0f, 0.5f + shC0 * v[4], eps)
        // opacity is a logit: sigmoid(opacity) == alpha
        assertEquals(128 / 255f, 1f / (1f + exp(-v[6])), eps)
        // scales are logs of the linear .splat scales
        assertEquals(ln(0.5f), v[7], eps); assertEquals(ln(0.125f), v[9], eps)
        // rotation normalised, w first
        assertEquals(1f, v[10], 0.01f); assertEquals(0f, v[11], 0.01f)
        assertEquals(1f, v[14 + 10], eps); assertEquals(0f, v[14 + 13], eps)

        // Optional: convert a real file for checking against splatkit (see README).
        System.getenv("SPLAT_FIXTURE")?.let { path ->
            val n = Importer.splatToPly(File(path), File("$path.converted.ply"))
            println("converted $n splats from $path")
        }
        src.delete(); dst.delete()
    }

    @Test
    fun checkpointStepComesFromTheFileName() {
        assertEquals(3000, Library.stepOf(File("capture_20261220_060436_03000.ply")))
        assertEquals(null, Library.stepOf(File("truck.ply")))
    }
}
