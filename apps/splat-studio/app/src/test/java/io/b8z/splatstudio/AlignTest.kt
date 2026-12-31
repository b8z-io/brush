package io.b8z.splatstudio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AlignTest {
    @Test
    fun aPointGoesWithTheCameraThatSawIt() {
        val old = doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 1.0, 0.0, 2.0, 0.0, 0.0, 1.0, 3.0)
        // A quarter turn about Z, and a step along X.
        val new = doubleArrayOf(0.0, -1.0, 0.0, 1.5, 1.0, 0.0, 0.0, 2.0, 0.0, 0.0, 1.0, 3.0)
        assertArrayEquals(doubleArrayOf(1.5, 3.0, 2.0), Align.moved(old, new, 2.0, 2.0, 2.0), 1e-12)
        assertArrayEquals(doubleArrayOf(2.0, 2.0, 2.0), Align.moved(new, old, 1.5, 3.0, 2.0), 1e-12)
    }

    @Test
    fun readsTheRecordersPointsAndSkipsBrokenOnes() {
        val out = ByteArrayOutputStream()
        out.write("ply\nformat binary_little_endian 1.0\nelement vertex 3\nend_header\n".toByteArray())
        for (x in listOf(1f, Float.NaN, 3f)) {
            out.write(ByteBuffer.allocate(15).order(ByteOrder.LITTLE_ENDIAN).putFloat(x).putFloat(-2f).putFloat(.5f)
                .put(200.toByte()).put(100).put(7).array())
        }
        val f = File.createTempFile("points", ".ply").apply { writeBytes(out.toByteArray()) }
        val seen = mutableListOf<List<Number>>()
        Align.readRecorded(f) { x, y, z, rgb -> seen.add(listOf(x, y, z, rgb)) }
        f.delete()
        val rgb = (200 shl 16) or (100 shl 8) or 7
        assertEquals(listOf(listOf<Number>(1.0, -2.0, .5, rgb), listOf<Number>(3.0, -2.0, .5, rgb)), seen)
    }
}
