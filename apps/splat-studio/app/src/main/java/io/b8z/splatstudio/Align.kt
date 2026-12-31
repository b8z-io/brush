package io.b8z.splatstudio

import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Corrects the camera positions of a scan before it is trained. ARCore's drift by a few degrees
 * over a minute, which trains into a blur; cpp/align.cpp lines the photos up with each other. It
 * also works out how bright and how warm each photo is next to the others.
 *
 * It changes the capture's folder only: transforms.json gets the new positions (the recorded ones
 * stay in `arcore_matrix`), `light` for each photo, which Brush multiplies its colours by, and a
 * new point file. The photos stay as they are, and the zip keeps the whole scan as recorded.
 */
object Align {
    /** Goes up when a scan that was done before deserves another go. */
    private const val VERSION = 2 // 2: says which way is up
    private const val WIDTH = 960
    /** For Brush, which otherwise guesses from how the camera was held, and a phone is held on its side. */
    const val UP = "comment Vertical axis: z"
    private const val MAX_M = 8.0
    private const val HEADER = 9 // numbers before the poses in what solve() returns

    private external fun create(photos: Int, w: Int, h: Int, fx: Double, fy: Double, cx: Double, cy: Double, threads: Int): Long
    private external fun set(handle: Long, i: Int, argb: IntArray, pose: DoubleArray, seconds: Double)
    private external fun solve(handle: Long): DoubleArray
    private external fun free(handle: Long)

    fun isOurs(transforms: JSONObject) = transforms.has("splat_recorder")

    /** What to tell the person, or null when there was nothing to do. Throws with the scan untouched. */
    fun run(dir: File, progress: (String) -> Unit): String? {
        val file = File(dir, "transforms.json")
        val t = JSONObject(file.readText())
        val info = t.optJSONObject("splat_recorder") ?: return null
        if (info.optJSONObject("aligned")?.optInt("version") == VERSION) return null
        val frames = t.getJSONArray("frames").let { a -> List(a.length()) { a.getJSONObject(it) } }
        if (frames.size < 25) return null
        val recorded = frames.map { matrix(it.optJSONArray("arcore_matrix") ?: it.getJSONArray("transform_matrix")) }

        val out = solve(dir, t, frames, recorded, progress)
        val improved = out[0] == 1.0
        val lit = out[6] == 1.0
        val lightAt = HEADER + frames.size * 12
        info.put("aligned", JSONObject().apply {
            put("version", VERSION)
            put("improved", improved)
            put("pairs_checked", out[1].toInt())
            put("close_before", out[2]); put("close_after", out[3])
            put("moved_m", out[4]); put("turned_deg", out[5])
            put("light_matched", lit)
            put("colour_before", out[7]); put("colour_after", out[8])
        })
        if (improved) {
            val poses = List(frames.size) { i -> out.copyOfRange(HEADER + i * 12, HEADER + 12 + i * 12) }
            progress("Moving the points\u2026")
            // Brush starts from init.ply when there is one, whatever transforms.json names.
            writePoints(File(dir, "init.ply"), File(dir, "points.ply"), recorded, poses, out, lightAt + frames.size * 3)
            frames.forEachIndexed { i, f ->
                f.put("arcore_matrix", rows(recorded[i]))
                f.put("transform_matrix", rows(poses[i]))
            }
            t.put("ply_file_path", "init.ply")
        }
        if (lit) frames.forEachIndexed { i, f ->
            f.put("light", JSONArray().apply { for (k in 0 until 3) put(out[lightAt + i * 3 + k]) })
        }
        val tmp = File(dir, "transforms.json.tmp")
        tmp.writeText(t.toString(1))
        if (!tmp.renameTo(file)) throw IOException("could not save the new positions")
        val light = if (lit) " Their light was evened out too." else ""
        return if (improved) "Photos lined up: matching details that agree went from ${percent(out[2])} to ${percent(out[3])}.$light"
        else "The photos could not be lined up any better than recorded.$light"
    }

    private fun percent(share: Double) = "${Math.round(share * 100)} %"

    private fun solve(dir: File, t: JSONObject, frames: List<JSONObject>, poses: List<DoubleArray>, progress: (String) -> Unit): DoubleArray {
        System.loadLibrary("studio_align")
        val w = t.getInt("w")
        val h = t.getInt("h")
        var shrink = 1
        while (w / (shrink * 2) >= WIDTH) shrink *= 2
        val sw = w / shrink
        val sh = h / shrink
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        val handle = create(
            frames.size, sw, sh, t.getDouble("fl_x") / shrink, t.getDouble("fl_y") / shrink,
            (t.getDouble("cx") + .5) / shrink - .5, (t.getDouble("cy") + .5) / shrink - .5, threads,
        )
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val done = AtomicInteger()
            val pixels = ThreadLocal.withInitial { IntArray(sw * sh) }
            pool.invokeAll(frames.mapIndexed { i, f ->
                Callable {
                    val name = f.getString("file_path")
                    val b = BitmapFactory.decodeFile(File(dir, name).path, BitmapFactory.Options().apply { inSampleSize = shrink })
                        ?: throw IOException("$name cannot be read")
                    if (b.width < sw || b.height < sh) throw IOException("$name has another size")
                    val p = pixels.get()!!
                    b.getPixels(p, 0, sw, 0, 0, sw, sh)
                    b.recycle()
                    set(handle, i, p, poses[i], f.optLong("timestamp_ns", i * 250_000_000L) / 1e9)
                    val n = done.incrementAndGet()
                    if (n % 10 == 0) progress("Finding details: $n of ${frames.size} photos")
                }
            }).forEach { it.get() }
            progress("Lining them up\u2026")
            return solve(handle)
        } catch (e: ExecutionException) {
            throw e.cause as? Exception ?: e
        } finally {
            pool.shutdown()
            free(handle)
        }
    }

    /** The details that the solver placed, then ARCore's points, each moved with the photo that saw it best. */
    private fun writePoints(to: File, from: File, old: List<DoubleArray>, new: List<DoubleArray>, solved: DoubleArray, start: Int) {
        val body = ByteBuffer.allocate((solved.size - start) / 4 * 15 + from.length().toInt() + 15).order(ByteOrder.LITTLE_ENDIAN)
        var n = 0
        fun put(x: Double, y: Double, z: Double, rgb: Int) {
            body.putFloat(x.toFloat()).putFloat(y.toFloat()).putFloat(z.toFloat())
            body.put((rgb shr 16).toByte()).put((rgb shr 8).toByte()).put(rgb.toByte())
            n++
        }
        for (i in start until solved.size - 3 step 4) put(solved[i], solved[i + 1], solved[i + 2], solved[i + 3].toInt())
        val some = old.indices step maxOf(1, old.size / 100)
        readRecorded(from) { x, y, z, rgb ->
            var best = MAX_M
            var who = -1
            for (i in some) {
                val m = old[i]
                val dx = x - m[3]; val dy = y - m[7]; val dz = z - m[11]
                val ahead = -(m[2] * dx + m[6] * dy + m[10] * dz)
                if (ahead < .1 || ahead >= best) continue
                val side = Math.abs(m[0] * dx + m[4] * dy + m[8] * dz)
                val up = Math.abs(m[1] * dx + m[5] * dy + m[9] * dz)
                if (side < ahead * .8 && up < ahead * .8) { best = ahead; who = i }
            }
            if (who >= 0) {
                val p = moved(old[who], new[who], x, y, z)
                put(p[0], p[1], p[2], rgb)
            }
        }
        BufferedOutputStream(to.outputStream(), 1 shl 16).use { out ->
            out.write(("ply\nformat binary_little_endian 1.0\n$UP\nelement vertex $n\nproperty float x\nproperty float y\nproperty float z\n" +
                "property uchar red\nproperty uchar green\nproperty uchar blue\nend_header\n").toByteArray())
            out.write(body.array(), 0, body.position())
        }
    }

    /** Where a point goes when the camera that saw it moves. */
    internal fun moved(old: DoubleArray, new: DoubleArray, x: Double, y: Double, z: Double): DoubleArray {
        val d = doubleArrayOf(x - old[3], y - old[7], z - old[11])
        val c = DoubleArray(3) { k -> old[k] * d[0] + old[4 + k] * d[1] + old[8 + k] * d[2] }
        return DoubleArray(3) { r -> new[r * 4] * c[0] + new[r * 4 + 1] * c[1] + new[r * 4 + 2] * c[2] + new[r * 4 + 3] }
    }

    /** Reads the recorder's own points.ply: 15 bytes a point. Leaves out points that are not numbers. */
    internal fun readRecorded(file: File, each: (Double, Double, Double, Int) -> Unit) {
        if (!file.exists()) return
        val bytes = file.readBytes()
        val end = "end_header\n".toByteArray()
        val at = (0..minOf(bytes.size - end.size, 4096)).firstOrNull { i -> end.indices.all { bytes[i + it] == end[it] } } ?: return
        val b = ByteBuffer.wrap(bytes, at + end.size, bytes.size - at - end.size).order(ByteOrder.LITTLE_ENDIAN)
        while (b.remaining() >= 15) {
            val x = b.float.toDouble(); val y = b.float.toDouble(); val z = b.float.toDouble()
            val rgb = (b.get().toInt() and 255 shl 16) or (b.get().toInt() and 255 shl 8) or (b.get().toInt() and 255)
            if (x.isFinite() && y.isFinite() && z.isFinite()) each(x, y, z, rgb)
        }
    }

    private fun matrix(a: JSONArray) = DoubleArray(12) { a.getJSONArray(it / 4).getDouble(it % 4) }

    private fun rows(m: DoubleArray) = JSONArray().apply {
        for (r in 0 until 3) put(JSONArray().apply { for (c in 0 until 4) put(m[r * 4 + c]) })
        put(JSONArray(listOf(0.0, 0.0, 0.0, 1.0)))
    }
}
