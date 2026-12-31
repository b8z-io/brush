package io.b8z.splatstudio

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Home screen: the library of captures and splats, with Record, Import and Brush.
 *
 * Captures can be trained on the phone (Brush, see [BrushLauncher]) or sent to a
 * splatkit inbox; splats open in Brush's viewer to explore.
 */
class StudioActivity : Activity() {
    private lateinit var list: LinearLayout
    private lateinit var banner: LinearLayout
    private lateinit var bannerText: TextView
    private lateinit var status: TextView
    private val thumbs = LruCache<String, Bitmap>(48)
    private val thumbLoader = Executors.newSingleThreadExecutor()
    private val dateFmt = SimpleDateFormat("d MMM HH:mm", Locale.UK)

    private val bg = Color.rgb(16, 17, 20)
    private val card = Color.rgb(30, 32, 38)
    private val accent = Color.rgb(98, 160, 255)
    private val dim = Color.rgb(150, 155, 165)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            // targetSdk 35 draws edge to edge: keep content clear of the status and nav bars.
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(dp(16) + bars.left, dp(16) + bars.top, dp(16) + bars.right, bars.bottom)
                insets
            }
        }
        root.addView(text("Splat Studio", 26f, Color.WHITE, bold = true))
        root.addView(text("Record → train on the phone → explore", 14f, dim).apply { setPadding(0, dp(2), 0, dp(14)) })

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(pill("● Record", filled = true) { startActivity(Intent(this, RecordActivity::class.java)) }, weight())
        actions.addView(pill("Import") { pickImport() }, weight())
        actions.addView(pill("Brush") { BrushLauncher.open(this) }, weight())
        root.addView(actions)
        val actions2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(6), 0, 0) }
        actions2.addView(pill("Stage (projector)") { startActivity(Intent(this, StageActivity::class.java)) }, weight())
        actions2.addView(pill("Settings") { Actions.showSettings(this) }, weight())
        root.addView(actions2)
        root.addView(pill("Measure a room for Recurve") { startActivity(Intent(this, RoomActivity::class.java)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(3), dp(6), dp(3), 0) })

        bannerText = text("", 14f, Color.WHITE)
        banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Color.rgb(28, 54, 96))
            setPadding(dp(14), dp(8), dp(8), dp(8))
            addView(bannerText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(pill("Open") { BrushLauncher.resume(this@StudioActivity) })
            addView(pill("Stop") {
                Actions.confirm(this@StudioActivity, "Stop Brush? Any training in progress ends; exports so far are kept.", "Stop") {
                    thread { BrushLauncher.stop(this@StudioActivity); runOnUiThread { refresh() } }
                }
            })
            visibility = View.GONE
        }
        root.addView(banner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })

        status = text("", 13f, accent).apply { visibility = View.GONE; setPadding(0, dp(8), 0, 0) }
        root.addView(status)

        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(32)) }
        root.addView(ScrollView(this).apply { addView(list); isVerticalScrollBarEnabled = false },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        refresh()
        Crash.showLast(this)
    }

    override fun onDestroy() {
        thumbLoader.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ list

    private fun refresh() {
        val running = BrushLauncher.isRunning(this)
        banner.visibility = if (running) View.VISIBLE else View.GONE
        bannerText.text = "Brush is running (training or viewing)."

        val splats = Library.splats(this)
        val captures = Library.captures(this)
        val rooms = Library.rooms(this)
        list.removeAllViews()

        if (splats.isEmpty() && captures.isEmpty() && rooms.isEmpty()) {
            list.addView(text(
                "Nothing here yet.\n\nTap Record and go slowly round a room or an object, stepping " +
                    "sideways rather than turning on the spot. Tips on the recording screen says how " +
                    "to get a good one. Then train it here on the phone.\n\n" +
                    "Import opens .ply and .splat files and capture zips from other apps.",
                15f, dim,
            ).apply { setPadding(0, dp(28), 0, 0) })
            return
        }

        if (splats.isNotEmpty()) {
            list.addView(section("Splats  ${splats.size}"))
            for (s in splats) {
                val sub = buildList {
                    if (s.step != null) add("step ${String.format(Locale.UK, "%,d", s.step)}") else add("imported")
                    if (s.checkpoints.size > 1) add("${s.checkpoints.size} checkpoints")
                    add(Library.humanSize(s.bytes))
                    add(dateFmt.format(Date(s.modified)))
                }.joinToString("  ·  ")
                list.addView(row(s.name, sub, Library.thumbnailFor(this, s), "Explore",
                    onMain = { BrushLauncher.view(this, s.file) }, onTap = { splatMenu(s) }))
            }
        }
        if (captures.isNotEmpty()) {
            list.addView(section("Captures  ${captures.size}"))
            for (c in captures) {
                val sub = buildList {
                    if (c.frames >= 0) add("${c.frames} frames")
                    add(Library.humanSize(c.bytes))
                    add(dateFmt.format(Date(c.modified)))
                }.joinToString("  ·  ")
                list.addView(row(c.name, sub, c.thumbnail, "Train",
                    onMain = { Actions.chooseTraining(this, c) }, onTap = { captureMenu(c) }))
            }
        }
        if (rooms.isNotEmpty()) {
            list.addView(section("Rooms  ${rooms.size}"))
            for (r in rooms) {
                val share = { Actions.share(this, r) }
                list.addView(row(r.nameWithoutExtension, "for Recurve  ·  ${dateFmt.format(Date(r.lastModified()))}", null, "Share", onMain = share, onTap = {
                    menu(r.nameWithoutExtension, listOf("Share" to share, "Delete" to {
                        Actions.confirm(this, "Delete ${r.nameWithoutExtension}? This cannot be undone.", "Delete") { r.delete(); refresh() }
                    }))
                }))
            }
        }
        list.addView(text("Files: Android/data/$packageName/files", 12f, dim).apply { setPadding(0, dp(24), 0, 0) })
    }

    private fun splatMenu(s: Library.Splat) {
        val items = mutableListOf<Pair<String, () -> Unit>>()
        items += "Explore in Brush" to { BrushLauncher.view(this, s.file) }
        if (s.folder != null && s.checkpoints.size > 1) {
            items += "Play all ${s.checkpoints.size} checkpoints" to { BrushLauncher.view(this, s.folder) }
        }
        items += "Share .ply" to { Actions.share(this, s.file) }
        items += "Upload to splatkit inbox" to { Actions.upload(this, s.file, ::showStatus) }
        items += "Delete" to {
            Actions.confirm(this, "Delete ${s.name}${if (s.checkpoints.size > 1) " and all its checkpoints" else ""}? This cannot be undone.", "Delete") {
                Library.deleteSplat(s); refresh()
            }
        }
        menu(s.name, items)
    }

    private fun captureMenu(c: Library.Capture) {
        val items = mutableListOf<Pair<String, () -> Unit>>()
        items += "Train on this phone…" to { Actions.chooseTraining(this, c) }
        c.zip?.let { zip ->
            items += "Share zip" to { Actions.share(this, zip) }
            items += "Upload to splatkit inbox" to { Actions.upload(this, zip, ::showStatus) }
        }
        items += "Delete" to {
            Actions.confirm(this, "Delete ${c.name}? Splats trained from it are kept. This cannot be undone.", "Delete") {
                Library.deleteCapture(c); refresh()
            }
        }
        menu(c.name, items)
    }

    private fun menu(title: String, items: List<Pair<String, () -> Unit>>) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
            .show()
    }

    private fun showStatus(t: String) {
        status.text = t
        status.visibility = if (t.isBlank()) View.GONE else View.VISIBLE
    }

    // ------------------------------------------------------------------ import

    private fun pickImport() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_IMPORT)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IMPORT || resultCode != RESULT_OK || data == null) return
        val uris = buildList {
            data.clipData?.let { clip -> for (k in 0 until clip.itemCount) add(clip.getItemAt(k).uri) }
            if (isEmpty()) data.data?.let { add(it) }
        }
        importAll(uris)
    }

    private fun importAll(uris: List<Uri>) {
        if (uris.isEmpty()) return
        showStatus("Importing ${uris.size} file(s)…")
        thread {
            val msgs = uris.map { uri ->
                when (val r = Importer.import(this, uri)) {
                    is Importer.Result.Splat -> "Added splat ${r.file.nameWithoutExtension}"
                    is Importer.Result.Capture -> "Added capture ${r.zip.nameWithoutExtension}"
                    is Importer.Result.Failed -> "Skipped: ${r.reason}"
                }
            }
            runOnUiThread {
                showStatus("")
                refresh()
                AlertDialog.Builder(this).setTitle("Import").setMessage(msgs.joinToString("\n")).setPositiveButton("OK", null).show()
            }
        }
    }

    // ------------------------------------------------------------------ views

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun weight() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(dp(3), 0, dp(3), 0) }

    private fun rounded(color: Int, radius: Int = 14) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    private fun text(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun pill(label: String, filled: Boolean = false, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        setTextColor(if (filled) Color.BLACK else Color.WHITE)
        background = rounded(if (filled) accent else card, 22)
        minHeight = dp(44)
        minimumHeight = dp(44)
        setPadding(dp(10), 0, dp(10), 0)
        stateListAnimator = null
        setOnClickListener { onClick() }
    }

    private fun section(t: String) = text(t, 13f, dim, bold = true).apply {
        letterSpacing = 0.08f
        setPadding(dp(4), dp(22), 0, dp(8))
    }

    private fun row(title: String, sub: String, thumb: File?, mainLabel: String, onMain: () -> Unit, onTap: () -> Unit): View {
        val size = dp(64)
        val image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(Color.rgb(44, 47, 56), 10)
            clipToOutline = true
        }
        if (thumb != null) loadThumb(thumb, image)
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
            addView(text(title, 15f, Color.WHITE, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
            addView(text(sub, 12.5f, dim).apply { setPadding(0, dp(3), 0, 0) })
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(card)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            isClickable = true
            setOnClickListener { onTap() }
            addView(image, LinearLayout.LayoutParams(size, size))
            addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(pill(mainLabel, filled = true, onClick = onMain))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }
    }

    private fun loadThumb(f: File, into: ImageView) {
        thumbs.get(f.path)?.let { into.setImageBitmap(it); return }
        into.tag = f.path
        thumbLoader.execute {
            val bmp = try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.path, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= 192) sample *= 2
                val raw = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
                // Recorder frames are stored in sensor orientation; the recorder runs in portrait.
                if (raw != null && raw.width > raw.height) {
                    Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(90f) }, true)
                } else raw
            } catch (_: Exception) {
                null
            } ?: return@execute
            thumbs.put(f.path, bmp)
            runOnUiThread { if (into.tag == f.path) into.setImageBitmap(bmp) }
        }
    }

    companion object {
        private const val REQ_IMPORT = 7
    }
}
