package io.b8z.splatstudio

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Process
import java.io.File
import kotlin.concurrent.thread

/**
 * Phone training presets. Each is just a set of Brush CLI flags (the same ones `brush`
 * takes on desktop), scaled down from Brush's 30k-step default so a phone GPU gets
 * somewhere useful: fewer steps, densification stopped halfway, smaller images and a
 * cap on splat count to stay inside phone memory.
 */
enum class Preset(
    val key: String,
    val label: String,
    val blurb: String,
    val steps: Int,
    private val growthStop: Int,
    private val maxResolution: Int,
    private val shDegree: Int,
    private val maxSplats: Int,
    private val exportEvery: Int,
) {
    QUICK("quick", "Quick look", "3k steps, 720 px - see if the capture worked", 3_000, 1_500, 720, 1, 500_000, 1_000),
    STANDARD("standard", "Standard", "8k steps, 1080 px - a decent splat", 8_000, 4_000, 1080, 2, 1_500_000, 1_000),
    DETAIL("detail", "Detail", "20k steps, 1440 px - leave it on charge", 20_000, 10_000, 1440, 3, 3_000_000, 2_000);

    val args: List<String>
        get() = listOf(
            "--total-train-iters", "$steps",
            "--growth-stop-iter", "$growthStop",
            "--max-resolution", "$maxResolution",
            "--sh-degree", "$shDegree",
            "--max-splats", "$maxSplats",
            "--export-every", "$exportEvery",
            // Brush would keep up to 6 GiB of photos; past this it reads them again instead.
            "--max-scene-batch-cache-size", "400M",
        )
}

/**
 * Starts Brush (its Rust app, in BrushActivity, in the separate ":brush" process).
 *
 * The hand-off is a file: Brush's android_main reads `files/brush_args.txt` once at
 * startup (one CLI argument per line) and starts exactly as `brush <args>` would on
 * desktop. See apps/brush-app/src/android.rs.
 *
 * winit can only create one event loop per process, so Brush always gets a fresh
 * process: any previous one is stopped first, and BrushActivity ends its process when
 * it closes.
 */
object BrushLauncher {
    const val ARGS_FILE = "brush_args.txt"

    fun train(activity: Activity, capture: Library.Capture, preset: Preset, then: () -> Unit = {}) {
        val out = Library.trainingFolder(activity, capture, preset)
        launch(
            activity,
            listOf(capture.source.absolutePath) + preset.args + listOf(
                "--export-path", out.absolutePath + "/",
                "--export-name", "${capture.name}_{iter}.ply",
            ),
            then,
        )
    }

    /** Open a splat (.ply) or a folder of .ply frames in Brush's viewer. */
    fun view(activity: Activity, file: File) = launch(activity, listOf(file.absolutePath))

    /** Plain Brush, with its own file picker. */
    fun open(activity: Activity) = launch(activity, emptyList())

    fun isRunning(ctx: Context) = runningPid(ctx) != null

    /** Bring a Brush that is already running back to the front. */
    fun resume(activity: Activity) {
        activity.startActivity(Intent(activity, BrushActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
    }

    fun stop(ctx: Context) {
        val pid = runningPid(ctx) ?: return
        Process.killProcess(pid)
        val until = System.currentTimeMillis() + 3000
        while (runningPid(ctx) != null && System.currentTimeMillis() < until) Thread.sleep(50)
    }

    private fun launch(activity: Activity, args: List<String>, then: () -> Unit = {}) {
        thread {
            stop(activity)
            val file = File(activity.filesDir, ARGS_FILE)
            if (args.isEmpty()) file.delete() else file.writeText(args.joinToString("\n", postfix = "\n"))
            activity.runOnUiThread {
                activity.startActivity(Intent(activity, BrushActivity::class.java))
                then()
            }
        }
    }

    private fun runningPid(ctx: Context): Int? {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val name = ctx.packageName + ":brush"
        return am.runningAppProcesses?.firstOrNull { it.processName == name }?.pid
    }
}
