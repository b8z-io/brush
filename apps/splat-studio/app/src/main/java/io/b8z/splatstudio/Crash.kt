package io.b8z.splatstudio

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Base64
import java.io.File
import java.util.Date

/** Keeps the reason when either process dies of a Java error; see [Crash]. */
class StudioApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { Crash.javaError(this).writeText(error.stackTraceToString()) }
            next?.uncaughtException(thread, error)
        }
    }
}

/**
 * Says why the app or Brush closed by itself, the next time the library is on screen.
 * Java errors come from [StudioApp], Rust panics from Brush's own hook (android.rs), and
 * native crashes and memory kills from Android's list of past exits.
 */
object Crash {
    /** Written by apps/brush-app/src/android.rs. */
    private const val PANIC_FILE = "brush_panic.txt"
    private const val SEEN = "last_exit_seen"

    fun javaError(ctx: Context) = File(ctx.filesDir, "java_error.txt")

    /** Shows the newest unexpected exit, or a note Brush left without closing, once. */
    fun showLast(activity: Activity) {
        val prefs = activity.getSharedPreferences("crash", Context.MODE_PRIVATE)
        val am = activity.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val exit = am.getHistoricalProcessExitReasons(activity.packageName, 0, 10)
            .filter { it.timestamp > prefs.getLong(SEEN, 0L) }
            .firstOrNull { reason(it.reason) != null }

        val notes = listOf(javaError(activity), File(activity.filesDir, PANIC_FILE)).filter { it.exists() }
        val said = notes.joinToString("\n") { it.readText() }
        // Brush can stop training and stay open; then there is a note and no exit to go with it.
        if (exit == null && said.isBlank()) return
        if (exit != null) prefs.edit().putLong(SEEN, exit.timestamp).apply()
        notes.forEach { it.delete() }
        val trace = if (exit?.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
            runCatching { exit.traceInputStream?.use { it.readBytes() } }.getOrNull()
        } else null

        val report = buildString {
            appendLine("Splat Studio ${BuildConfig.VERSION_NAME}, ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
            if (exit != null) {
                appendLine("${exit.processName}: ${why(exit)} at ${Date(exit.timestamp)}, status ${exit.status}")
                appendLine("memory ${exit.pss / 1024} MB; ${exit.description.orEmpty()}")
            } else {
                appendLine("Brush stopped working but stayed open")
            }
            appendLine(said)
            if (trace != null) {
                appendLine(readable(trace).joinToString("\n"))
                appendLine("tombstone:")
                appendLine(Base64.encodeToString(trace, Base64.DEFAULT))
            }
        }
        val file = File(activity.getExternalFilesDir(null) ?: activity.filesDir, "last_crash.txt")
        file.writeText(report)

        val title = when {
            exit == null -> "Brush stopped working"
            exit.processName.endsWith(":brush") -> "Brush closed by itself"
            else -> "Splat Studio closed by itself"
        }
        val first = said.lineSequence().firstOrNull { it.isNotBlank() } ?: exit?.description.orEmpty()
        val why = exit?.let { why(it) } ?: "It stayed open, but training stopped. Splats saved so far are kept"
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage("$why.\n\n${first.take(400)}")
            .setPositiveButton("Share report") { _, _ -> Actions.share(activity, file) }
            .setNegativeButton("Close", null)
            .show()
    }

    /** Android often clears away an app that is out of sight; that is no fault of the app's. */
    private fun why(exit: ApplicationExitInfo): String? =
        if (exit.reason == ApplicationExitInfo.REASON_LOW_MEMORY && exit.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE)
            "Android closed it in the background to free memory. Splats saved so far are kept"
        else reason(exit.reason)

    /** Null for the ordinary ways to end, which include [BrushLauncher.stop]. */
    private fun reason(code: Int): String? = when (code) {
        ApplicationExitInfo.REASON_CRASH -> "It hit an error"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "It crashed"
        ApplicationExitInfo.REASON_ANR -> "It stopped responding"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "The phone ran out of memory"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Android stopped it for using too much"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "It could not start"
        else -> null
    }

    /** The words in a binary tombstone: the abort message, the libraries, the functions. */
    fun readable(bytes: ByteArray, most: Int = 400): List<String> {
        val found = LinkedHashSet<String>()
        val word = StringBuilder()
        for (b in bytes + 0) {
            if (b in 32..126) {
                word.append(b.toInt().toChar())
            } else {
                if (word.length >= 6) found.add(word.toString())
                if (found.size >= most) break
                word.clear()
            }
        }
        return found.toList()
    }
}
