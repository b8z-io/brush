package io.b8z.splatstudio

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.text.InputType
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import kotlin.concurrent.thread

/** Things both the library and the recorder do: train, share, upload, settings. */
object Actions {
    fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences("splat-studio", Context.MODE_PRIVATE)

    fun toast(a: Activity, t: String) = a.runOnUiThread { Toast.makeText(a, t, Toast.LENGTH_LONG).show() }

    fun chooseTraining(a: Activity, capture: Library.Capture, then: () -> Unit = {}) {
        val presets = Preset.entries
        val labels = presets.map { "${it.label}\n${it.blurb}" }.toTypedArray()
        AlertDialog.Builder(a)
            .setTitle("Train ${capture.name} on this phone")
            .setItems(labels) { _, i -> straighten(a, capture) { ready -> BrushLauncher.train(a, ready, presets[i], then) } }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Corrects the capture's camera positions once, before its first training. */
    private fun straighten(a: Activity, capture: Library.Capture, then: (Library.Capture) -> Unit) {
        val dialog = AlertDialog.Builder(a).setTitle("Lining up the photos").setMessage("Starting\u2026").setCancelable(false).show()
        a.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        thread {
            var ready = capture
            val note = try {
                val dir = Library.unpacked(a, capture)
                if (dir == null) null else {
                    ready = capture.copy(dir = dir)
                    Align.run(dir) { t -> a.runOnUiThread { dialog.setMessage(t) } }
                }
            } catch (e: Exception) {
                // The scan is untouched; it can still be trained as it was recorded.
                "Could not line up the photos (${e.message}). Training with the recorded positions."
            }
            a.runOnUiThread {
                if (a.isDestroyed) return@runOnUiThread
                dialog.dismiss()
                note?.let { toast(a, it) }
                then(ready)
            }
        }
    }

    fun share(a: Activity, f: File) {
        val uri = FileProvider.getUriForFile(a, "${a.packageName}.files", f)
        val type = when (f.extension.lowercase()) {
            "zip" -> "application/zip"
            "json" -> "application/json"
            else -> "application/octet-stream"
        }
        val i = Intent(Intent.ACTION_SEND).apply {
            this.type = type
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        a.startActivity(Intent.createChooser(i, "Share ${f.name}"))
    }

    /** Send a capture zip or a .ply to a `splatkit serve` inbox on the LAN. */
    fun upload(a: Activity, f: File, status: (String) -> Unit) {
        val server = prefs(a).getString("server", "") ?: ""
        if (server.isBlank()) {
            toast(a, "Set the inbox address in Settings first")
            showSettings(a)
            return
        }
        thread {
            try {
                var lastPct = -1
                val res = Uploader.upload(server, f) { sent, total ->
                    val pct = (100 * sent / maxOf(total, 1)).toInt()
                    if (pct != lastPct && pct % 5 == 0) {
                        lastPct = pct
                        a.runOnUiThread { status("Uploading ${f.name}: $pct %") }
                    }
                }
                a.runOnUiThread { status("") }
                toast(a, "Uploaded ${f.name}: $res")
            } catch (e: Exception) {
                a.runOnUiThread { status("") }
                toast(a, "Upload failed: ${e.message}")
            }
        }
    }

    fun confirm(a: Activity, message: String, action: String, onYes: () -> Unit) {
        AlertDialog.Builder(a)
            .setMessage(message)
            .setPositiveButton(action) { _, _ -> onYes() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showSettings(a: Activity, onSaved: () -> Unit = {}) {
        val prefs = prefs(a)
        val pad = 40
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        fun label(t: String) = TextView(a).apply { text = t; setPadding(0, 24, 0, 0) }
        val server = EditText(a).apply {
            hint = "e.g. 192.168.68.22:8765"
            setText(prefs.getString("server", ""))
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        val interval = EditText(a).apply {
            setText(prefs.getInt("interval_ms", 250).toString())
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val maxFrames = EditText(a).apply {
            setText(prefs.getInt("max_frames", 800).toString())
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val depth = CheckBox(a).apply { text = "Use depth (if the phone supports it)"; isChecked = prefs.getBoolean("depth", true) }
        val af = CheckBox(a).apply { text = "Autofocus (off = fixed focus, steadier for splats)"; isChecked = prefs.getBoolean("autofocus", false) }
        listOf(label("splatkit inbox address (optional)"), server, label("Keyframe interval (ms)"), interval,
            label("Max frames per capture"), maxFrames, depth, af).forEach { box.addView(it) }
        AlertDialog.Builder(a)
            .setTitle("Settings")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                prefs.edit()
                    .putString("server", server.text.toString().trim())
                    .putInt("interval_ms", interval.text.toString().toIntOrNull()?.coerceIn(50, 5000) ?: 250)
                    .putInt("max_frames", maxFrames.text.toString().toIntOrNull()?.coerceIn(20, 5000) ?: 800)
                    .putBoolean("depth", depth.isChecked)
                    .putBoolean("autofocus", af.isChecked)
                    .apply()
                onSaved()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
