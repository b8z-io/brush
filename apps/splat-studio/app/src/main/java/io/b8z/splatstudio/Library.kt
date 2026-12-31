package io.b8z.splatstudio

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/**
 * Everything Splat Studio keeps lives in the app's external files dir, so it shows up
 * over USB under Android/data/io.b8z.splatstudio/files and is removed with the app:
 *
 *   captures/<name>/          recorder output (images/, transforms.json, points.ply, capture.json)
 *   captures/<name>.zip       the same capture zipped, for sharing and the splatkit inbox
 *   splats/<name>_<preset>/   Brush exports while training on the phone (<name>_<iter>.ply)
 *   splats/<name>_<preset>.json  which capture and settings a training run came from
 *   imported/                 splats and capture zips brought in from other apps
 *   rooms/                    rooms measured for Recurve (RoomActivity)
 */
object Library {
    fun root(ctx: Context): File = ctx.getExternalFilesDir(null) ?: ctx.filesDir
    fun capturesDir(ctx: Context) = File(root(ctx), "captures").apply { mkdirs() }
    fun splatsDir(ctx: Context) = File(root(ctx), "splats").apply { mkdirs() }
    fun importedDir(ctx: Context) = File(root(ctx), "imported").apply { mkdirs() }

    fun roomsDir(ctx: Context) = File(root(ctx), "rooms").apply { mkdirs() }

    fun rooms(ctx: Context): List<File> =
        roomsDir(ctx).listFiles { f -> f.isFile && f.extension.equals("json", true) }.orEmpty().sortedByDescending { it.lastModified() }

    data class Capture(
        val name: String,
        /** Unzipped capture folder; preferred for training (no unzip on the phone). */
        val dir: File?,
        val zip: File?,
        val frames: Int,
        val bytes: Long,
        val modified: Long,
    ) {
        /** What Brush should load: the folder if we have it, else the zip. */
        val source: File get() = dir ?: zip!!
        val thumbnail: File? get() = dir?.let { File(it, "images/frame_00000.jpg") }?.takeIf { it.exists() }
    }

    data class Splat(
        val name: String,
        /** The file to open: the latest checkpoint for trained splats. */
        val file: File,
        /** All checkpoints, oldest first (one entry for imported files). */
        val checkpoints: List<File>,
        /** Folder holding a trained splat's checkpoints, null for imported files. */
        val folder: File?,
        /** Training step of [file], when known. */
        val step: Int?,
        val capture: String?,
        val bytes: Long,
        val modified: Long,
    )

    private val stepRegex = Regex("""_(\d+)\.ply$""")

    fun stepOf(f: File): Int? = stepRegex.find(f.name)?.groupValues?.get(1)?.toIntOrNull()

    fun captures(ctx: Context): List<Capture> {
        val dir = capturesDir(ctx)
        val imported = importedDir(ctx)
        val folders = dir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") && File(f, "transforms.json").exists() }.orEmpty()
            .associateBy { it.name }
        val isZip = { f: File -> f.isFile && f.extension.equals("zip", true) }
        val zips = (dir.listFiles().orEmpty().filter(isZip) + imported.listFiles().orEmpty().filter(isZip))
            .associateBy { it.nameWithoutExtension }
        return (folders.keys + zips.keys).map { name ->
            val folder = folders[name]
            val zip = zips[name]
            Capture(
                name = name,
                dir = folder,
                zip = zip,
                frames = folder?.let { frameCount(it) } ?: -1,
                bytes = zip?.length() ?: folder?.let { sizeOf(it) } ?: 0L,
                modified = (zip ?: folder)!!.lastModified(),
            )
        }.sortedByDescending { it.modified }
    }

    fun splats(ctx: Context): List<Splat> {
        val trained = splatsDir(ctx).listFiles { f -> f.isDirectory }.orEmpty().mapNotNull { folder ->
            val plys = folder.listFiles { f -> f.isFile && f.extension.equals("ply", true) }.orEmpty()
                .sortedWith(compareBy({ stepOf(it) ?: Int.MAX_VALUE }, { it.lastModified() }))
            val latest = plys.lastOrNull() ?: return@mapNotNull null
            Splat(
                name = folder.name,
                file = latest,
                checkpoints = plys,
                folder = folder,
                step = stepOf(latest),
                capture = readOrigin(folder),
                bytes = latest.length(),
                modified = latest.lastModified(),
            )
        }
        val imported = importedDir(ctx).listFiles { f -> f.isFile && f.extension.equals("ply", true) }.orEmpty().map {
            Splat(it.nameWithoutExtension, it, listOf(it), null, null, null, it.length(), it.lastModified())
        }
        return (trained + imported).sortedByDescending { it.modified }
    }

    /** Folder for a training run's exports, recording which capture it came from. */
    fun trainingFolder(ctx: Context, capture: Capture, preset: Preset): File {
        val folder = File(splatsDir(ctx), "${capture.name}_${preset.key}").apply { mkdirs() }
        // Kept beside the folder, not in it: Brush plays a folder of only .ply files as a sequence.
        File(splatsDir(ctx), "${folder.name}.json").writeText(
            JSONObject().put("capture", capture.name).put("preset", preset.key)
                .put("args", preset.args.joinToString(" ")).toString(2)
        )
        return folder
    }

    fun thumbnailFor(ctx: Context, splat: Splat): File? {
        val cap = splat.capture ?: return null
        return File(capturesDir(ctx), "$cap/images/frame_00000.jpg").takeIf { it.exists() }
    }

    /**
     * The folder of a capture made by one of our recorders, unzipping it if there is only a zip.
     * Null for a capture from elsewhere, whose positions are left alone.
     */
    fun unpacked(ctx: Context, c: Capture): File? {
        c.dir?.let { return it }
        ZipFile(c.zip ?: return null).use { zip ->
            val main = zip.entries().asSequence().firstOrNull { it.name.substringAfterLast('/') == "transforms.json" } ?: return null
            if (!Align.isOurs(JSONObject(zip.getInputStream(main).bufferedReader().readText()))) return null
            val prefix = main.name.removeSuffix("transforms.json")
            val out = File(capturesDir(ctx), c.name)
            val tmp = File(capturesDir(ctx), ".${c.name}.tmp").apply { deleteRecursively(); mkdirs() }
            for (e in zip.entries()) {
                if (e.isDirectory || !e.name.startsWith(prefix)) continue
                val f = File(tmp, e.name.removePrefix(prefix))
                if (!f.canonicalPath.startsWith(tmp.canonicalPath + File.separator)) continue
                f.parentFile?.mkdirs()
                zip.getInputStream(e).use { i -> f.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
            }
            if (!tmp.renameTo(out)) {
                tmp.deleteRecursively()
                throw IOException("could not unpack ${c.name}")
            }
            return out
        }
    }

    fun deleteCapture(c: Capture) {
        c.dir?.deleteRecursively()
        c.zip?.delete()
    }

    fun deleteSplat(s: Splat) {
        if (s.folder != null) {
            s.folder.deleteRecursively()
            File(s.folder.parentFile, "${s.folder.name}.json").delete()
        } else {
            s.file.delete()
        }
    }

    private fun readOrigin(folder: File): String? = try {
        JSONObject(File(folder.parentFile, "${folder.name}.json").readText()).optString("capture").ifBlank { null }
    } catch (_: Exception) {
        null
    }

    private fun frameCount(dir: File): Int = try {
        JSONObject(File(dir, "capture.json").readText()).optInt("frames", -1)
    } catch (_: Exception) {
        File(dir, "images").list()?.size ?: -1
    }

    private fun sizeOf(dir: File): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun humanSize(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> String.format(java.util.Locale.UK, "%.1f GB", bytes / 1e9)
        bytes >= 1_000_000 -> String.format(java.util.Locale.UK, "%.0f MB", bytes / 1e6)
        else -> String.format(java.util.Locale.UK, "%.0f kB", bytes / 1e3)
    }
}
