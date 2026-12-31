package io.b8z.splatstudio

/** cpp/room.cpp: where lines of sight meet, and the room they add up to. */
object RoomMath {
    init { System.loadLibrary("studio_align") }

    /** Six numbers for each sight. Gives x, y, z, metres they miss by, degrees between them, and 1 if they meet. */
    external fun meet(lines: DoubleArray): DoubleArray

    /** Recurve's room file, or "!" and what is wrong. See jni.cpp for the order of the numbers. */
    external fun solve(floor: Double, corners: Array<DoubleArray>, points: DoubleArray, names: Array<String>, things: DoubleArray): String
}
