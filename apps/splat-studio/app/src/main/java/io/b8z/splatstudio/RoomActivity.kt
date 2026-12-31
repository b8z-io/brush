package io.b8z.splatstudio

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Camera
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.FatalException
import com.google.ar.core.exceptions.UnavailableException
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Measures a room for Recurve. You aim a ring at each corner of the ceiling and at the speakers from
 * two places, and cpp/room.cpp works out where the lines cross. Bare walls have nothing for a camera
 * to hold on to, but their corners can always be aimed at.
 *
 * Everything about the marks is touched on the GL thread only.
 */
class RoomActivity : Activity(), GLSurfaceView.Renderer {
    /** Something noted in ARCore's world, which moves with it when ARCore corrects its map. */
    private class Pin(private val anchor: Anchor?, private val start: Pose) {
        fun correction(): Pose =
            (anchor?.takeIf { it.trackingState != TrackingState.STOPPED }?.pose ?: start).compose(start.inverse())
        fun drop() { anchor?.detach() }
    }

    private class Sight(private val pin: Pin, private val from: FloatArray, private val dir: FloatArray) {
        fun direction(): FloatArray = pin.correction().rotateVector(dir)
        fun numbers(): List<Double> = (pin.correction().transformPoint(from).toList() + direction().toList()).map { it.toDouble() }
        fun drop() = pin.drop()
    }

    private enum class How { FLOOR, AIM, HERE }

    private class Target(val name: String, val say: String, val how: How, val apart: Float = 40f) {
        val sights = ArrayList<Sight>()
        var fixed: Sight? = null // marked in one go: [Sight.numbers] starts with the place
        val done: Boolean get() = fixed != null || sights.size >= 2
        fun lines() = sights.flatMap { it.numbers() }.toDoubleArray()
        fun at(): List<Double> = fixed?.numbers()?.take(3) ?: RoomMath.meet(lines()).take(3)
        fun clear() {
            sights.forEach { it.drop() }
            sights.clear()
            fixed?.drop()
            fixed = null
        }
    }

    /** What can be added. The shapes are those of cpp/room.h. */
    private class Kind(val label: String, val name: String, val shape: Int, val soft: Boolean)

    private class Thing(val kind: Kind, val a: Target, val b: Target)

    private class Ring(context: Context) : View(context) {
        var ready = false
            set(value) { if (field != value) { field = value; invalidate() } }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        override fun onDraw(canvas: Canvas) {
            val d = resources.displayMetrics.density
            val x = width / 2f
            val y = height / 2f
            for ((colour, wide) in listOf(Color.BLACK to 4f, (if (ready) Color.rgb(90, 255, 140) else Color.WHITE) to 2f)) {
                paint.color = colour
                paint.strokeWidth = wide * d
                canvas.drawCircle(x, y, 22 * d, paint)
                canvas.drawLine(x - 7 * d, y, x + 7 * d, y, paint)
                canvas.drawLine(x, y - 7 * d, x, y + 7 * d, paint)
            }
        }
    }

    private lateinit var gl: GLSurfaceView
    private lateinit var status: TextView
    private lateinit var ring: Ring
    private lateinit var markBtn: Button
    private lateinit var undoBtn: Button
    private lateinit var doneBtn: Button

    private var session: Session? = null
    private var installRequested = false
    private val background = BackgroundRenderer()
    private val dots = PointRenderer(256)
    private var viewportW = 1
    private var viewportH = 1
    private var viewportChanged = false
    private var lastStatus = 0L

    private val steps = listOf(
        Target("Floor", "Aim at the floor, where the leg of a chair or the corner of a wall meets it.", How.FLOOR),
        Target("Front left corner", "Face the speakers. Aim at the corner of the ceiling in front of you on the left.", How.AIM),
        Target("Front right corner", "Aim at the corner of the ceiling in front on the right.", How.AIM),
        Target("Back right corner", "Aim at the corner of the ceiling behind you, on the side of the right speaker.", How.AIM),
        Target("Back left corner", "Aim at the corner of the ceiling behind you, on the side of the left speaker.", How.AIM),
        Target("Left speaker", "Aim at the tweeter of the left speaker.", How.AIM),
        Target("Right speaker", "Aim at the tweeter of the right speaker.", How.AIM),
        Target("Seat", "Hold the phone where your head is when you listen.", How.HERE),
    )
    private val things = ArrayList<Thing>()
    private var frames: ArrayList<FloatArray>? = null // being gathered for a mark
    private var note = ""
    @Volatile private var started = false
    @Volatile private var unsaved = false

    // ------------------------------------------------------------------ lifecycle
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        gl = GLSurfaceView(this).apply {
            preserveEGLContextOnPause = true
            setEGLContextClientVersion(2)
            setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            setRenderer(this@RoomActivity)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
        ring = Ring(this)
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(170, 0, 0, 0))
            textSize = 16f
            text = "Starting AR…"
        }
        undoBtn = button("Undo") { gl.queueEvent { undo() } }
        markBtn = button("Mark") { gl.queueEvent { if (current() == null) runOnUiThread { chooseThing() } else mark() } }
        markBtn.isEnabled = false
        undoBtn.isEnabled = false
        doneBtn = button("Library") { gl.queueEvent { if (steps.all { it.done }) finishRoom() else runOnUiThread { leave() } } }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(170, 0, 0, 0))
            for (b in listOf(undoBtn, markBtn, doneBtn)) {
                addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(8, 0, 8, 0) })
            }
        }
        val root = FrameLayout(this)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            status.setPadding(32 + b.left, 24 + b.top, 32 + b.right, 24)
            bar.setPadding(12 + b.left, 12, 12 + b.right, 32 + b.bottom)
            insets
        }
        val fill = FrameLayout.LayoutParams.MATCH_PARENT
        val wrap = FrameLayout.LayoutParams.WRAP_CONTENT
        root.addView(gl)
        root.addView(ring, FrameLayout.LayoutParams(fill, fill))
        root.addView(status, FrameLayout.LayoutParams(fill, wrap, Gravity.TOP))
        root.addView(bar, FrameLayout.LayoutParams(fill, wrap, Gravity.BOTTOM))
        setContentView(root)
        AlertDialog.Builder(this)
            .setTitle("Measuring a room")
            .setMessage(
                "Aim the ring at each corner of the ceiling and tap Mark. Then walk to another part of the room, " +
                    "aim at the same corner and tap Mark again. The phone works out where the two lines cross.\n\n" +
                    "The speakers are done the same way. For the seat, hold the phone where your head is.\n\n" +
                    "Turn the lights on, hold the phone with both hands, and walk slowly.",
            )
            .setPositiveButton("Start", null)
            .show()
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
            return
        }
        if (session == null) {
            try {
                when (ArCoreApk.getInstance().requestInstall(this, !installRequested)) {
                    ArCoreApk.InstallStatus.INSTALL_REQUESTED -> { installRequested = true; return }
                    else -> {}
                }
                session = Session(this).also { s ->
                    s.configure(Config(s).apply {
                        updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                        focusMode = Config.FocusMode.AUTO
                        planeFindingMode = Config.PlaneFindingMode.HORIZONTAL
                        lightEstimationMode = Config.LightEstimationMode.DISABLED
                    })
                }
            } catch (e: UnavailableException) {
                status.text = "Measuring needs ARCore, which is not available: ${e.javaClass.simpleName}"
                return
            } catch (e: FatalException) { // no Play Store to install it from
                status.text = "Measuring needs Google Play Services for AR, which could not be installed: ${e.message}"
                return
            }
        }
        try {
            session?.resume()
        } catch (e: CameraNotAvailableException) {
            status.text = "The camera is busy. Close other camera apps and open this again."
            session?.close()
            session = null
            return
        }
        gl.onResume()
        started = true
    }

    override fun onPause() {
        super.onPause()
        if (started) gl.onPause()
        session?.pause()
    }

    override fun onDestroy() {
        session?.close()
        session = null
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isEmpty() || grantResults[0] != PackageManager.PERMISSION_GRANTED) {
            status.text = "Measuring a room needs the camera."
        }
    }

    // ------------------------------------------------------------------ GL
    override fun onSurfaceCreated(unused: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        background.create()
        dots.create()
    }

    override fun onSurfaceChanged(unused: GL10?, width: Int, height: Int) {
        viewportW = width
        viewportH = height
        viewportChanged = true
        GLES20.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(unused: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        if (viewportChanged) {
            s.setDisplayGeometry(display?.rotation ?: 0, viewportW, viewportH)
            viewportChanged = false
        }
        s.setCameraTextureName(background.textureId)
        val frame = try { s.update() } catch (_: Exception) { return }
        val camera = frame.camera
        background.draw(frame)
        if (camera.trackingState != TrackingState.TRACKING) {
            if (frames != null) {
                frames = null
                note = "Lost my place. Try that one again."
            }
            tell(when (camera.trackingFailureReason) {
                TrackingFailureReason.INSUFFICIENT_LIGHT -> "Too dark. Turn on more lights."
                TrackingFailureReason.EXCESSIVE_MOTION -> "Moving too fast. Hold still for a moment."
                TrackingFailureReason.INSUFFICIENT_FEATURES -> "Point at furniture for a moment, not at a bare wall."
                else -> "Move the phone slowly from side to side to start."
            }, false)
            return
        }

        val proj = FloatArray(16)
        val view = FloatArray(16)
        camera.getProjectionMatrix(proj, 0, 0.05f, 50f)
        camera.getViewMatrix(view, 0)
        val sight = through(camera, proj)
        frames?.let {
            it.add(sight)
            if (it.size >= STEADY) {
                frames = null
                record(s, frame, camera, it)
            }
        }
        dots.update(places())
        dots.draw(view, proj, 0.35f, 1f, 0.55f, 0.95f, 26f)

        val target = current()
        if (target == null) {
            tell("Everything needed is marked. Add furniture, a TV or a window if you like, then tap Finish.", true)
            return
        }
        val first = target.sights.firstOrNull()
        val turned = if (first == null) target.apart else degrees(first.direction(), sight.copyOfRange(3, 6))
        val say = when {
            first == null -> target.say
            turned < target.apart -> String.format(Locale.UK, "Now aim at the same place from another part of the room. %.0f° of %.0f°.", turned, target.apart)
            else -> "Far enough. Aim at the same place and tap Mark."
        }
        tell("${heading(target)}\n$say", turned >= target.apart)
    }

    /** Where the camera is, and which way the middle of the screen looks. */
    private fun through(camera: Camera, proj: FloatArray): FloatArray {
        val pose = camera.displayOrientedPose
        // The middle of the screen is not quite the middle of the lens.
        val d = pose.rotateVector(floatArrayOf(proj[8] / proj[0], proj[9] / proj[5], -1f))
        val l = sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2])
        return floatArrayOf(pose.tx(), pose.ty(), pose.tz(), d[0] / l, d[1] / l, d[2] / l)
    }

    private fun degrees(a: FloatArray, b: FloatArray): Float {
        val dot = (a[0] * b[0] + a[1] * b[1] + a[2] * b[2]).coerceIn(-1f, 1f)
        return Math.toDegrees(acos(dot.toDouble())).toFloat()
    }

    private fun tell(text: String, ready: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastStatus < 150) return
        lastStatus = now
        val shown = if (note.isEmpty()) text else "$note\n$text"
        val finishing = steps.all { it.done }
        val adding = current() == null
        val busy = frames != null
        val any = steps.first().let { it.done || it.sights.isNotEmpty() }
        runOnUiThread {
            status.text = shown
            ring.ready = ready
            markBtn.text = if (busy) "Hold still…" else if (adding) "Add a thing" else "Mark"
            markBtn.isEnabled = ready && !busy
            undoBtn.isEnabled = any && !busy
            doneBtn.text = if (finishing) "Finish" else "Library"
            doneBtn.isEnabled = !busy && (!finishing || adding)
        }
    }

    // ------------------------------------------------------------------ marks (GL thread)
    private fun targets(): List<Target> = steps + things.flatMap { listOf(it.a, it.b) }

    private fun current(): Target? = targets().firstOrNull { !it.done }

    private fun heading(t: Target): String {
        val i = steps.indexOf(t)
        return if (i >= 0) "${i + 1} of ${steps.size}: ${t.name}" else t.name
    }

    private fun places(): FloatArray = targets().filter { it.done }.flatMap { it.at() }.map { it.toFloat() }.toFloatArray()

    private fun mark() {
        if (frames == null) frames = ArrayList()
        note = ""
    }

    private fun record(s: Session, frame: Frame, camera: Camera, seen: List<FloatArray>) {
        val target = current() ?: return
        // The average of a few frames: a tap shakes the phone.
        unsaved = true
        val mean = FloatArray(6) { k -> seen.map { it[k] }.average().toFloat() }
        val from = mean.copyOfRange(0, 3)
        val dir = mean.copyOfRange(3, 6)
        val pose = camera.pose
        val pin = { Pin(try { s.createAnchor(pose) } catch (_: Exception) { null }, pose) }
        if (target.how == How.HERE) {
            target.fixed = Sight(pin(), from, dir)
            return
        }
        if (target.how == How.FLOOR && target.sights.isEmpty()) {
            val hit = frame.hitTest(viewportW / 2f, viewportH / 2f).firstOrNull {
                val plane = it.trackable as? Plane
                plane != null && plane.type == Plane.Type.HORIZONTAL_UPWARD_FACING && plane.isPoseInPolygon(it.hitPose) &&
                    it.hitPose.ty() < from[1] - 0.6f // not the table
            }
            if (hit != null) {
                target.fixed = Sight(pin(), hit.hitPose.translation, dir)
                return
            }
        }
        target.sights.add(Sight(pin(), from, dir))
        if (target.sights.size < 2) return
        val m = RoomMath.meet(target.lines())
        if (m[5] == 0.0 || m[3] > MISS_M) {
            target.clear()
            note = "Those two did not point at the same place. Aim at it again from the start."
        }
    }

    private fun undo() {
        frames = null
        note = ""
        val now = current()
        if (now != null && now.sights.isNotEmpty()) {
            now.clear()
            return
        }
        val all = targets()
        val at = if (now == null) all.size else all.indexOf(now)
        val last = things.lastOrNull()
        if (last != null && at <= all.size && !last.a.done) {
            things.remove(last) // nothing of it is marked yet
            return
        }
        all.getOrNull(at - 1)?.clear()
    }

    // ------------------------------------------------------------------ furniture
    private fun chooseThing() {
        AlertDialog.Builder(this)
            .setTitle("What is it?")
            .setItems(KINDS.map { it.label }.toTypedArray()) { _, i -> gl.queueEvent { add(KINDS[i]) } }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun add(kind: Kind) {
        val what = if (kind.shape == UPRIGHT) "" else " of its top"
        things.add(Thing(
            kind,
            Target(kind.label, "Aim at one corner$what.", How.AIM, 25f),
            Target(kind.label, "Aim at the corner$what furthest from the first.", How.AIM, 25f),
        ))
    }

    // ------------------------------------------------------------------ the result
    private fun finishRoom() {
        if (current() != null) return
        val numbers = things.flatMap { t ->
            listOf(t.kind.shape.toDouble(), if (t.kind.soft) 1.0 else 0.0) + t.a.at() + t.b.at()
        }
        val result = RoomMath.solve(
            steps[0].at()[1],
            Array(4) { steps[1 + it].lines() },
            (steps[5].at() + steps[6].at() + steps[7].at()).toDoubleArray(),
            things.map { it.kind.name }.toTypedArray(),
            numbers.toDoubleArray(),
        )
        runOnUiThread { if (result.startsWith("!")) refuse(result.drop(1)) else keep(result) }
    }

    private fun refuse(why: String) {
        AlertDialog.Builder(this)
            .setTitle("That does not add up")
            .setMessage("$why\n\nUndo goes back one mark at a time.")
            .setPositiveButton("OK", null)
            .show()
    }

    private fun keep(text: String) {
        val name = "room_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.UK).format(Date()) + ".json"
        val file = File(Library.roomsDir(this), name)
        try {
            file.writeText(text)
        } catch (e: java.io.IOException) {
            refuse("The room could not be saved: ${e.message}")
            return
        }
        unsaved = false
        val room = JSONObject(text)
        val width = room.getDouble("width")
        val length = room.getDouble("length")
        val within = room.getJSONObject("measured").getDouble("corners_within_m")
        val message = buildString {
            append(String.format(Locale.UK, "%.2f m wide, %.2f m long, %.2f m high.\n\n", width, length, room.getDouble("height")))
            if (within > 0.04 + 0.01 * max(width, length)) {
                append(String.format(Locale.UK, "The corners disagree by %.0f cm, so one may be wrong, or the room is not a plain box. Check it with a tape measure.\n\n", within * 100))
            } else {
                append("Check one wall with a tape measure.\n\n")
            }
            append("Share it to your computer, then in Recurve choose Open a room file on the Room page.")
        }
        AlertDialog.Builder(this)
            .setTitle("Room saved")
            .setMessage(message)
            .setPositiveButton("Share") { _, _ -> Actions.share(this, file) }
            .setNeutralButton("Library") { _, _ -> finish() }
            .setNegativeButton("Go on measuring", null)
            .show()
    }

    private fun leave() {
        if (!unsaved) return finish()
        Actions.confirm(this, "Leave without saving? The marks are lost.", "Leave") { finish() }
    }

    @Deprecated("Plain Activity back handling")
    override fun onBackPressed() = leave()

    companion object {
        private const val STEADY = 10 // frames for one mark, a third of a second
        private const val MISS_M = 0.12
        private const val TOP = 0
        private const val UPRIGHT = 1
        private const val BOX = 2
        private val KINDS = listOf(
            Kind("Table or desk", "table", TOP, false),
            Kind("Sofa or armchair", "sofa", BOX, true),
            Kind("Cabinet", "cabinet", BOX, false),
            Kind("Bookcase", "bookcase", BOX, false),
            Kind("Bed", "bed", BOX, true),
            Kind("TV or screen", "TV", UPRIGHT, false),
            Kind("Window", "window", UPRIGHT, false),
            Kind("Curtain", "curtain", UPRIGHT, true),
            Kind("Something else on the floor", "other", BOX, false),
            Kind("Something else on a wall", "other", UPRIGHT, false),
        )
    }
}
