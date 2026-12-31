package io.b8z.splatstudio

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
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
import kotlin.concurrent.thread

class RecordActivity : Activity(), GLSurfaceView.Renderer {
    private lateinit var gl: GLSurfaceView
    private lateinit var status: TextView
    private lateinit var recordBtn: Button
    private lateinit var prefs: SharedPreferences

    private var session: Session? = null
    private var installRequested = false
    private val background = BackgroundRenderer()
    private val pointsRenderer = PointRenderer()
    private val pathRenderer = PointRenderer(20_000)
    private var viewportW = 1
    private var viewportH = 1
    private var viewportChanged = false

    @Volatile private var capture: CaptureSession? = null
    @Volatile private var finishing = false
    private var lastOverlayUpdate = 0L
    private var lastStatus = 0L
    private var cameraInfo = ""

    // ------------------------------------------------------------------ lifecycle
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Actions.prefs(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        gl = GLSurfaceView(this).apply {
            preserveEGLContextOnPause = true
            setEGLContextClientVersion(2)
            setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            setRenderer(this@RecordActivity)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            typeface = Typeface.MONOSPACE
            textSize = 13f
            setPadding(24, 24, 24, 24)
            text = "Starting AR…"
        }
        recordBtn = button("● Record") { toggleRecording() }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            setPadding(12, 12, 12, 32)
            addView(recordBtn, weighted())
            addView(button("Tips") { Tips.show(this@RecordActivity) }, weighted())
            addView(button("Library") { finish() }, weighted())
        }
        val root = FrameLayout(this)
        // targetSdk 35 draws edge to edge: keep the status text and buttons clear of the bars.
        root.setOnApplyWindowInsetsListener { _, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            status.setPadding(24 + b.left, 24 + b.top, 24 + b.right, 24)
            bar.setPadding(12 + b.left, 12, 12 + b.right, 32 + b.bottom)
            insets
        }
        root.addView(gl)
        root.addView(status, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        root.addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        setContentView(root)
        Tips.showOnce(this)
    }

    private fun weighted() = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(8, 0, 8, 0) }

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
                session = Session(this).also { configure(it) }
            } catch (e: UnavailableException) {
                status.text = "ARCore unavailable: ${e.javaClass.simpleName}\n${e.message}"
                return
            } catch (e: FatalException) { // no Play Store to install it from
                status.text = "Recording needs Google Play Services for AR, which could not be installed: ${e.message}"
                return
            }
        }
        try {
            session?.resume()
        } catch (e: CameraNotAvailableException) {
            status.text = "Camera not available - close other camera apps and reopen."
            session = null
            return
        }
        gl.onResume()
    }

    override fun onPause() {
        super.onPause()
        gl.onPause()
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
            status.text = "Camera permission is needed to record."
        }
    }

    private fun configure(s: Session) {
        // highest-resolution CPU image the device offers: more detail for the splat
        val filter = CameraConfigFilter(s)
        val configs = s.getSupportedCameraConfigs(filter)
        val best: CameraConfig? = configs.maxByOrNull { it.imageSize.width * it.imageSize.height }
        if (best != null) {
            s.cameraConfig = best
            cameraInfo = "${best.imageSize.width}x${best.imageSize.height}"
        }
        val cfg = Config(s).apply {
            updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
            focusMode = if (prefs.getBoolean("autofocus", false)) Config.FocusMode.AUTO else Config.FocusMode.FIXED
            planeFindingMode = Config.PlaneFindingMode.DISABLED
            lightEstimationMode = Config.LightEstimationMode.DISABLED
            depthMode = if (prefs.getBoolean("depth", true) && s.isDepthModeSupported(Config.DepthMode.AUTOMATIC))
                Config.DepthMode.AUTOMATIC else Config.DepthMode.DISABLED
        }
        s.configure(cfg)
    }

    // ------------------------------------------------------------------ GL
    override fun onSurfaceCreated(unused: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        background.create()
        pointsRenderer.create()
        pathRenderer.create()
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
            val rotation = if (Build.VERSION.SDK_INT >= 30) display?.rotation ?: 0 else @Suppress("DEPRECATION") windowManager.defaultDisplay.rotation
            s.setDisplayGeometry(rotation, viewportW, viewportH)
            viewportChanged = false
        }
        s.setCameraTextureName(background.textureId)
        val frame = try { s.update() } catch (e: Exception) { return }
        val camera = frame.camera
        background.draw(frame)

        val cap = capture
        if (cap != null && !finishing) cap.onFrame(s, frame, camera)

        if (camera.trackingState == TrackingState.TRACKING) {
            val view = FloatArray(16)
            val proj = FloatArray(16)
            camera.getViewMatrix(view, 0)
            camera.getProjectionMatrix(proj, 0, 0.05f, 50f)
            val now = System.currentTimeMillis()
            if (cap != null && now - lastOverlayUpdate > 500) {
                pointsRenderer.update(cap.pointsXyz())
                pathRenderer.update(cap.cameraPathXyz())
                lastOverlayUpdate = now
            }
            if (cap != null) {
                pointsRenderer.draw(view, proj, 0.2f, 1f, 0.4f, 0.55f, 5f)
                pathRenderer.draw(view, proj, 0.2f, 0.8f, 1f, 0.9f, 10f)
            }
        }
        updateStatus(camera.trackingState, camera.trackingFailureReason, cap)
    }

    private fun updateStatus(state: TrackingState, reason: TrackingFailureReason, cap: CaptureSession?) {
        val now = System.currentTimeMillis()
        if (now - lastStatus < 250) return
        lastStatus = now
        val track = when (state) {
            TrackingState.TRACKING -> "tracking"
            TrackingState.PAUSED -> "paused: " + when (reason) {
                TrackingFailureReason.INSUFFICIENT_LIGHT -> "too dark"
                TrackingFailureReason.EXCESSIVE_MOTION -> "moving too fast"
                TrackingFailureReason.INSUFFICIENT_FEATURES -> "point at something with texture"
                TrackingFailureReason.CAMERA_UNAVAILABLE -> "camera unavailable"
                else -> "move slowly to start"
            }
            else -> "stopped"
        }
        val text = buildString {
            append("AR $track  |  camera $cameraInfo\n")
            if (cap == null) {
                append("Move sideways and slowly; do not turn on the spot.\nTap Record to start, or Tips for how to scan a room.")
            } else {
                append(String.format(Locale.UK, "REC  frames %d  path %.1f m  points %,d\n", cap.frameCount, cap.pathLength, cap.pointCount))
                append("blurry skipped ${cap.rejectedBlur}  writing ${cap.pendingWrites}\n")
                append("Green = seen, blue = your path. Overlap a lot, end where you began.")
            }
        }
        runOnUiThread { status.text = text }
    }

    // ------------------------------------------------------------------ recording
    private fun capturesDir() = Library.capturesDir(this)

    private fun toggleRecording() {
        if (finishing) return
        val cap = capture
        if (cap == null) {
            val name = "capture_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.UK).format(Date())
            capture = CaptureSession(File(capturesDir(), name), CaptureSettings(
                intervalMs = prefs.getInt("interval_ms", 250).toLong(),
                maxFrames = prefs.getInt("max_frames", 800),
                useDepth = prefs.getBoolean("depth", true),
            ))
            recordBtn.text = "■ Stop"
            return
        }
        finishing = true
        recordBtn.text = "Saving…"
        thread {
            val zip = try {
                cap.finish(JSONObject().put("camera_config", cameraInfo))
            } catch (e: Exception) {
                runOnUiThread { toast("Save failed: ${e.message}") }
                null
            }
            capture = null
            finishing = false
            runOnUiThread {
                recordBtn.text = "● Record"
                if (zip != null) {
                    toast("Saved ${zip.name} (${cap.frameCount} frames, ${zip.length() / 1_000_000} MB)")
                    offerNext(zip)
                }
            }
        }
    }

    private fun offerNext(zip: File) {
        val name = zip.nameWithoutExtension
        AlertDialog.Builder(this)
            .setTitle(name)
            .setMessage("Saved. Train a splat from it on this phone now, or send it to your splatkit inbox?")
            .setPositiveButton("Train on phone") { _, _ ->
                // Training replaces the recorder: closing Brush lands back in the library.
                Library.captures(this).firstOrNull { it.name == name }?.let { Actions.chooseTraining(this, it) { finish() } }
            }
            .setNeutralButton("Upload") { _, _ -> Actions.upload(this, zip) { status.text = it } }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    @Deprecated("Plain Activity back handling")
    override fun onBackPressed() {
        if (capture != null || finishing) {
            toast("Stop the recording first")
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }
}
