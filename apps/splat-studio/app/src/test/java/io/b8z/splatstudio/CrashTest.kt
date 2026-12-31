package io.b8z.splatstudio

import org.junit.Assert.assertEquals
import org.junit.Test

class CrashTest {
    @Test
    fun findsTheWordsInATombstone() {
        val bytes = byteArrayOf(8, 1) + "Abort message".toByteArray() + byteArrayOf(0, -3) + "ab".toByteArray() +
            byteArrayOf(9) + "libbrush_app.so".toByteArray()
        assertEquals(listOf("Abort message", "libbrush_app.so"), Crash.readable(bytes))
        assertEquals(listOf("Abort message"), Crash.readable(bytes, most = 1))
    }
}
