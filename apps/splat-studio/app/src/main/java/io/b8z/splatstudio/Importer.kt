package io.b8z.splatstudio

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Brings files from other apps (share sheet, "Open with", or the Import button) into the
 * library. Brush opens 3DGS .ply files and capture zips; .splat files (the antimatter15
 * web format, 32 bytes per splat) are converted to .ply here.
 */
object Importer {
    sealed class Result {
        data class Splat(val file: File) : Result()
        data class Capture(val zip: File) : Result()
        data class Failed(val reason: String) : Result()
    }

    fun import(ctx: Context, uri: Uri): Result {
        val name = displayName(ctx, uri) ?: "import_${System.currentTimeMillis()}"
        val base = safeName(name.substringBeforeLast('.'))
        val tmp = File(ctx.cacheDir, "import_${System.nanoTime()}")
        try {
            ctx.contentResolver.openInputStream(uri)?.use { inp -> tmp.outputStream().use { inp.copyTo(it, 1 shl 16) } }
                ?: return Result.Failed("could not open $name")
            val kind = sniff(tmp, name)
            val dir = Library.importedDir(ctx)
            return when (kind) {
                "ply" -> Result.Splat(moveInto(tmp, unique(dir, base, "ply")))
                "splat" -> {
                    val out = unique(dir, base, "ply")
                    val n = splatToPly(tmp, out)
                    if (n == 0) { out.delete(); Result.Failed("$name has no splats") } else Result.Splat(out)
                }
                "zip" -> if (isCaptureZip(tmp)) Result.Capture(moveInto(tmp, unique(dir, base, "zip")))
                    else Result.Failed("$name is a zip without transforms.json (not a capture)")
                else -> Result.Failed("$name is not a .ply, .splat or capture .zip")
            }
        } catch (e: Exception) {
            return Result.Failed("${e.javaClass.simpleName}: ${e.message}")
        } finally {
            tmp.delete()
        }
    }

    private fun sniff(f: File, name: String): String? {
        val head = ByteArray(4)
        val n = f.inputStream().use { it.read(head) }
        return when {
            n >= 3 && String(head, 0, 3, Charsets.US_ASCII) == "ply" -> "ply"
            n >= 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() -> "zip"
            name.endsWith(".splat", true) && f.length() > 0 && f.length() % 32 == 0L -> "splat"
            else -> null
        }
    }

    private fun isCaptureZip(f: File): Boolean = try {
        ZipFile(f).use { z -> z.entries().asSequence().any { it.name.substringAfterLast('/') == "transforms.json" } }
    } catch (_: Exception) {
        false
    }

    private fun moveInto(src: File, dst: File): File {
        if (!src.renameTo(dst)) {
            src.copyTo(dst, overwrite = true)
        }
        return dst
    }

    private fun unique(dir: File, base: String, ext: String): File {
        var f = File(dir, "$base.$ext")
        var i = 2
        while (f.exists()) f = File(dir, "${base}_${i++}.$ext")
        return f
    }

    fun safeName(s: String): String = s.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_', '.').take(80).ifBlank { "import" }

    private fun displayName(ctx: Context, uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        return try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            uri.lastPathSegment
        }
    }

    // ------------------------------------------------------------------ .splat -> .ply

    private const val SH_C0 = 0.28209479177387814f

    /**
     * antimatter15 .splat: per splat position (3 f32), linear scale (3 f32), RGBA u8
     * (colour = 0.5 + SH_C0 * dc, alpha = sigmoid(opacity)), rotation 4 u8 (w,x,y,z as
     * q*128+128). Written back as the standard 3DGS fields Brush reads.
     */
    fun splatToPly(src: File, dst: File): Int {
        val count = (src.length() / 32).toInt()
        if (count == 0) return 0
        val header = buildString {
            append("ply\nformat binary_little_endian 1.0\ncomment converted from .splat by Splat Studio\n")
            append("element vertex $count\n")
            for (p in listOf("x", "y", "z", "f_dc_0", "f_dc_1", "f_dc_2", "opacity",
                "scale_0", "scale_1", "scale_2", "rot_0", "rot_1", "rot_2", "rot_3")) {
                append("property float $p\n")
            }
            append("end_header\n")
        }
        val inBuf = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        val outBuf = ByteBuffer.allocate(14 * 4).order(ByteOrder.LITTLE_ENDIAN)
        DataInputStream(BufferedInputStream(src.inputStream(), 1 shl 16)).use { inp ->
            BufferedOutputStream(FileOutputStream(dst), 1 shl 16).use { out ->
                out.write(header.toByteArray(Charsets.US_ASCII))
                repeat(count) {
                    inBuf.clear()
                    readFully(inp, inBuf.array())
                    outBuf.clear()
                    for (i in 0 until 3) outBuf.putFloat(inBuf.getFloat(i * 4))
                    for (i in 0 until 3) {
                        val c = (inBuf.get(24 + i).toInt() and 0xff) / 255f
                        outBuf.putFloat((c - 0.5f) / SH_C0)
                    }
                    val a = ((inBuf.get(27).toInt() and 0xff) / 255f).coerceIn(1e-4f, 1f - 1e-4f)
                    outBuf.putFloat(ln(a / (1f - a)))
                    for (i in 0 until 3) outBuf.putFloat(ln(max(inBuf.getFloat(12 + i * 4), 1e-8f)))
                    val q = FloatArray(4) { ((inBuf.get(28 + it).toInt() and 0xff) - 128) / 128f }
                    val norm = sqrt(q.sumOf { (it * it).toDouble() }).toFloat()
                    if (norm > 1e-8f) {
                        for (v in q) outBuf.putFloat(v / norm)
                    } else {
                        outBuf.putFloat(1f); repeat(3) { outBuf.putFloat(0f) }
                    }
                    out.write(outBuf.array())
                }
            }
        }
        return count
    }

    private fun readFully(inp: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = inp.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException()
            off += n
        }
    }
}
