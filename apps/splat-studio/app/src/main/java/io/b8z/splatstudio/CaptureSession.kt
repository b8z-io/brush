package io.b8z.splatstudio

import android.media.Image
import android.os.Build
import com.google.ar.core.Anchor
import com.google.ar.core.Camera
import com.google.ar.core.Frame
import com.google.ar.core.ImageMetadata
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt

data class CaptureSettings(
    val intervalMs: Long = 250,
    val minMoveM: Float = 0.03f,
    val minRotateDeg: Float = 4f,
    val maxFrames: Int = 800,
    val jpegQuality: Int = 92,
    val useDepth: Boolean = true,
    val blurReject: Double = 0.45,   // reject frames sharper than this fraction of the running median
)

/**
 * One recording. Writes a Nerfstudio-format dataset that Brush trains on directly:
 *
 *   <dir>/images/frame_00000.jpg     CPU camera images, sensor orientation
 *   <dir>/transforms.json            corrected per-frame OpenGL camera-to-world poses (metres) + intrinsics
 *   <dir>/points.ply                 coloured starting points (ARCore features + depth), metric
 *   <dir>/capture.json               device, settings and stats
 *
 * ARCore's Camera.getPose() is an OpenGL camera (+X right, +Y up, -Z forward)
 * relative to the image readout, exactly the Nerfstudio convention, and in metres.
 *
 * ARCore goes on correcting its map, so a pose noted early no longer agrees with later
 * ones. Every few keyframes therefore hang on an [Anchor], which ARCore moves along with
 * its map, and the poses are worked out from the anchors when the recording ends.
 */
class CaptureSession(val dir: File, private val settings: CaptureSettings) {
    /** Neighbouring keyframes that are corrected together. [start] is where the anchor was made. */
    private class Group(val anchor: Anchor?, val start: Pose) {
        var frames = 0
        fun now(): Pose = anchor?.takeIf { it.trackingState != TrackingState.STOPPED }?.pose ?: start
        /** Moves something noted while the group was new to where it belongs now. */
        fun correction(): Pose = now().compose(start.inverse())
    }

    private class Keyframe(val group: Int, val pose: Pose, val json: JSONObject)

    private val groups = ArrayList<Group>()
    private val images = File(dir, "images").apply { mkdirs() }
    private val io = Executors.newSingleThreadExecutor()
    private val frames = ArrayList<Keyframe>()
    private val pending = AtomicInteger(0)
    private var lastPose: Pose? = null
    private var lastTime = 0L
    private val sharpHistory = ArrayList<Double>()
    private var imgW = 0
    private var imgH = 0
    private var fx = 0f
    private var fy = 0f
    private var cx = 0f
    private var cy = 0f

    var pathLength = 0f
        private set
    var rejectedBlur = 0
        private set
    var rejectedTracking = 0
        private set
    val frameCount: Int get() = frames.size
    val pointCount: Int @Synchronized get() = points.size
    val pendingWrites: Int get() = pending.get()

    // voxel-deduplicated coloured points: key -> x,y,z,r,g,b,group
    private val points = HashMap<Long, FloatArray>()
    private val cameraPath = ArrayList<Float>()
    private val voxel = 0.01f
    private val maxPoints = 1_500_000
    private val startTime = System.currentTimeMillis()

    @Synchronized
    fun pointsXyz(maxN: Int = 150_000): FloatArray {
        val n = min(points.size, maxN)
        val out = FloatArray(n * 3)
        var i = 0
        val stride = maxOf(1, points.size / maxN)
        var k = 0
        for (p in points.values) {
            if (k++ % stride != 0) continue
            if (i >= n) break
            out[i * 3] = p[0]; out[i * 3 + 1] = p[1]; out[i * 3 + 2] = p[2]
            i++
        }
        return if (i == n) out else out.copyOf(i * 3)
    }

    @Synchronized
    fun cameraPathXyz(): FloatArray = cameraPath.toFloatArray()

    /** Call every GL frame while recording. Returns true when a keyframe was taken. */
    fun onFrame(session: Session, frame: Frame, camera: Camera): Boolean {
        if (frames.size >= settings.maxFrames) return false
        if (camera.trackingState != TrackingState.TRACKING) {
            rejectedTracking++
            return false
        }
        val now = System.currentTimeMillis()
        if (now - lastTime < settings.intervalMs) return false
        val pose = camera.pose
        val last = lastPose
        if (last != null) {
            val dist = distance(pose, last)
            val rot = angleDeg(pose, last)
            if (dist < settings.minMoveM && rot < settings.minRotateDeg) return false
        }
        val image: Image = try {
            frame.acquireCameraImage()
        } catch (e: NotYetAvailableException) {
            return false
        }
        val w = image.width
        val h = image.height
        val nv21 = try { ImageUtil.yuvToNv21(image) } finally { image.close() }

        // reject motion blur relative to this capture's own running median
        val sharp = ImageUtil.sharpness(nv21, w, h)
        if (sharpHistory.size >= 8) {
            val med = sharpHistory.sorted()[sharpHistory.size / 2]
            if (sharp < settings.blurReject * med) {
                rejectedBlur++
                sharpHistory.add(sharp)
                return false
            }
        }
        sharpHistory.add(sharp)

        val intr = camera.imageIntrinsics
        val f = intr.focalLength
        val pp = intr.principalPoint
        val dims = intr.imageDimensions
        // intrinsics are reported for imageDimensions; rescale if the CPU image differs
        val sx = w.toFloat() / dims[0]
        val sy = h.toFloat() / dims[1]
        imgW = w; imgH = h
        fx = f[0] * sx; fy = f[1] * sy; cx = pp[0] * sx; cy = pp[1] * sy

        val idx = frames.size
        val name = String.format("images/frame_%05d.jpg", idx)
        joinGroup(session, pose)
        frames.add(Keyframe(groups.size - 1, pose, JSONObject().apply {
            put("file_path", name)
            put("fl_x", fx.toDouble()); put("fl_y", fy.toDouble())
            put("cx", cx.toDouble()); put("cy", cy.toDouble())
            put("w", w); put("h", h)
            put("timestamp_ns", frame.timestamp)
            put("sharpness", sharp)
            // How the camera was set: the light in a room is seldom even.
            try {
                val meta = frame.imageMetadata
                put("exposure_ns", meta.getLong(ImageMetadata.SENSOR_EXPOSURE_TIME))
                put("iso", meta.getInt(ImageMetadata.SENSOR_SENSITIVITY))
            } catch (_: Exception) {
                // not every phone tells
            }
        }))

        val fileOut = File(dir, name)
        pending.incrementAndGet()
        val q = settings.jpegQuality
        io.execute {
            try { ImageUtil.writeJpeg(nv21, w, h, fileOut, q) } finally { pending.decrementAndGet() }
        }

        collectFeaturePoints(frame, pose, nv21, w, h)
        if (settings.useDepth) collectDepth(frame, pose, nv21, w, h)
        synchronized(this) {
            val t = pose.translation
            cameraPath.add(t[0]); cameraPath.add(t[1]); cameraPath.add(t[2])
        }
        if (last != null) pathLength += distance(pose, last)
        lastPose = pose
        lastTime = now
        return true
    }

    private fun joinGroup(session: Session, pose: Pose) {
        val last = groups.lastOrNull()
        if (last == null || last.frames >= GROUP_FRAMES || distance(pose, last.start) > GROUP_M || angleDeg(pose, last.start) > GROUP_DEG) {
            val anchor = try { session.createAnchor(pose) } catch (_: Exception) { null }
            groups.add(Group(anchor, pose))
        }
        groups.last().frames++
    }

    /**
     * ARCore's world is Y-up; splatkit, Blender and the rest of the pipeline use Z-up.
     * Rotate the world (not the camera): x' = x, y' = -z, z' = y.
     */
    private fun zUp(pose: Pose): JSONArray {
        val m = FloatArray(16)
        pose.toMatrix(m, 0) // column-major
        val rows = JSONArray()
        for (r in 0 until 4) rows.put(JSONArray().apply {
            for (c in 0 until 4) {
                val v = when (r) {
                    1 -> -m[c * 4 + 2]
                    2 -> m[c * 4 + 1]
                    else -> m[c * 4 + r]
                }
                put(v.toDouble())
            }
        })
        return rows
    }

    private fun project(pose: Pose, x: Float, y: Float, z: Float): FloatArray? {
        val c = pose.inverse().transformPoint(floatArrayOf(x, y, z))
        if (c[2] >= -0.05f) return null // OpenGL camera looks down -Z
        val u = fx * c[0] / -c[2] + cx
        val v = cy - fy * c[1] / -c[2]
        if (u < 0 || v < 0 || u >= imgW || v >= imgH) return null
        return floatArrayOf(u, v)
    }

    @Synchronized
    private fun addPoint(x: Float, y: Float, z: Float, rgb: IntArray) {
        if (points.size >= maxPoints) return
        if (!x.isFinite() || !y.isFinite() || !z.isFinite()) return // ARCore can very occasionally hand back NaN
        val kx = floor(x / voxel).toLong() and 0x1FFFFF
        val ky = floor(y / voxel).toLong() and 0x1FFFFF
        val kz = floor(z / voxel).toLong() and 0x1FFFFF
        val key = (kx shl 42) or (ky shl 21) or kz
        if (!points.containsKey(key)) points[key] = floatArrayOf(x, y, z, rgb[0].toFloat(), rgb[1].toFloat(), rgb[2].toFloat(), (groups.size - 1).toFloat())
    }

    private fun collectFeaturePoints(frame: Frame, pose: Pose, nv21: ByteArray, w: Int, h: Int) {
        try {
            frame.acquirePointCloud().use { pc ->
                val buf = pc.points
                val n = buf.remaining() / 4
                for (i in 0 until n) {
                    val x = buf.get(i * 4); val y = buf.get(i * 4 + 1); val z = buf.get(i * 4 + 2); val conf = buf.get(i * 4 + 3)
                    if (conf < 0.3f) continue
                    val uv = project(pose, x, y, z) ?: continue
                    addPoint(x, y, z, ImageUtil.rgbAt(nv21, w, h, uv[0].toInt(), uv[1].toInt()))
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun collectDepth(frame: Frame, pose: Pose, nv21: ByteArray, w: Int, h: Int) {
        try {
            frame.acquireRawDepthImage16Bits().use { depth ->
                frame.acquireRawDepthConfidenceImage().use { conf ->
                    val dw = depth.width
                    val dh = depth.height
                    val dPlane = depth.planes[0]
                    val dBuf = dPlane.buffer.order(ByteOrder.LITTLE_ENDIAN)
                    val dRow = dPlane.rowStride
                    val dPix = dPlane.pixelStride
                    val cPlane = conf.planes[0]
                    val cBuf = cPlane.buffer
                    val cRow = cPlane.rowStride
                    val cPix = cPlane.pixelStride
                    // depth is aligned with the camera image at a lower resolution
                    val fxd = fx * dw / imgW
                    val fyd = fy * dh / imgH
                    val cxd = cx * dw / imgW
                    val cyd = cy * dh / imgH
                    val step = 3
                    var v = 0
                    while (v < dh) {
                        var u = 0
                        while (u < dw) {
                            val c = cBuf.get(v * cRow + u * cPix).toInt() and 0xff
                            if (c >= 200 && u + step < dw && v + step < dh) {
                                val mm = dBuf.getShort(v * dRow + u * dPix).toInt() and 0xffff
                                val d = mm / 1000f
                                // reject "flying pixels" on depth edges: the streaks that radiate from the
                                // camera in raw phone depth. A real surface point agrees with its neighbours.
                                val mr = dBuf.getShort(v * dRow + (u + step) * dPix).toInt() and 0xffff
                                val md = dBuf.getShort((v + step) * dRow + u * dPix).toInt() and 0xffff
                                val smooth = mr > 0 && md > 0 && abs(mr - mm) < 0.04f * mm && abs(md - mm) < 0.04f * mm
                                if (smooth && d in 0.15f..5f) {
                                    val xc = (u - cxd) / fxd * d
                                    val yc = -(v - cyd) / fyd * d
                                    val world = pose.transformPoint(floatArrayOf(xc, yc, -d))
                                    val rgb = ImageUtil.rgbAt(nv21, w, h, (u * imgW / dw), (v * imgH / dh))
                                    addPoint(world[0], world[1], world[2], rgb)
                                }
                            }
                            u += step
                        }
                        v += step
                    }
                }
            }
        } catch (_: Exception) {
            // depth not available on this frame / device
        }
    }

    /** Finish writing; returns the zip ready to upload or share. */
    fun finish(deviceInfo: JSONObject): File {
        io.shutdown()
        io.awaitTermination(2, TimeUnit.MINUTES)
        val corrections = groups.map { it.correction() }
        var movedM = 0f
        var turnedDeg = 0f
        for (k in frames) {
            val pose = corrections[k.group].compose(k.pose)
            movedM = maxOf(movedM, distance(pose, k.pose))
            turnedDeg = maxOf(turnedDeg, angleDeg(pose, k.pose))
            k.json.put("transform_matrix", zUp(pose))
            k.json.put("arcore_live_matrix", zUp(k.pose))
        }
        val hasPoints = writePly(File(dir, "points.ply"), corrections)
        val tf = JSONObject().apply {
            put("camera_model", "OPENCV")
            put("fl_x", fx.toDouble()); put("fl_y", fy.toDouble())
            put("cx", cx.toDouble()); put("cy", cy.toDouble())
            put("w", imgW); put("h", imgH)
            put("k1", 0.0); put("k2", 0.0); put("p1", 0.0); put("p2", 0.0)
            if (hasPoints) put("ply_file_path", "points.ply")
            put("splat_recorder", JSONObject().apply {
                put("metric", true)
                put("units", "metres")
                put("pose_source", "ARCore Camera.getPose, corrected by anchors at the end")
                put("world_up", "+Z")
                put("converted_from", "ARCore world (Y-up): x'=x, y'=-z, z'=y")
            })
            put("frames", JSONArray(frames.map { it.json }))
        }
        File(dir, "transforms.json").writeText(tf.toString(1))
        val info = JSONObject().apply {
            put("app", "splat-studio")
            put("app_version", BuildConfig.VERSION_NAME)
            put("device", Build.MANUFACTURER + " " + Build.MODEL)
            put("android", Build.VERSION.RELEASE)
            put("frames", frames.size)
            put("points", points.size)
            put("path_length_m", pathLength.toDouble())
            put("rejected_blur", rejectedBlur)
            put("anchors", groups.count { it.anchor != null })
            put("corrected_by_m", movedM.toDouble())
            put("corrected_by_deg", turnedDeg.toDouble())
            put("duration_s", (System.currentTimeMillis() - startTime) / 1000.0)
            put("image_size", JSONArray(listOf(imgW, imgH)))
            put("settings", JSONObject().apply {
                put("interval_ms", settings.intervalMs); put("min_move_m", settings.minMoveM.toDouble())
                put("min_rotate_deg", settings.minRotateDeg.toDouble()); put("use_depth", settings.useDepth)
            })
            put("extra", deviceInfo)
        }
        File(dir, "capture.json").writeText(info.toString(2))
        groups.forEach { it.anchor?.detach() }
        return zip()
    }

    @Synchronized
    private fun writePly(file: File, corrections: List<Pose>): Boolean {
        if (points.isEmpty()) return false
        val n = points.size
        BufferedOutputStream(FileOutputStream(file), 1 shl 16).use { out ->
            out.write(("ply\nformat binary_little_endian 1.0\ncomment splat-recorder ARCore points (metres)\n${Align.UP}\n" +
                "element vertex $n\nproperty float x\nproperty float y\nproperty float z\n" +
                "property uchar red\nproperty uchar green\nproperty uchar blue\nend_header\n").toByteArray())
            val bb = ByteBuffer.allocate(15).order(ByteOrder.LITTLE_ENDIAN)
            for (p in points.values) {
                bb.clear()
                val at = corrections[p[6].toInt()].transformPoint(floatArrayOf(p[0], p[1], p[2]))
                bb.putFloat(at[0]); bb.putFloat(-at[2]); bb.putFloat(at[1]) // Y-up -> Z-up, as the poses
                bb.put(p[3].toInt().toByte()); bb.put(p[4].toInt().toByte()); bb.put(p[5].toInt().toByte())
                out.write(bb.array(), 0, 15)
            }
        }
        return true
    }

    private fun zip(): File {
        val zf = File(dir.parentFile, dir.name + ".zip")
        ZipOutputStream(BufferedOutputStream(FileOutputStream(zf), 1 shl 16)).use { zos ->
            dir.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = f.relativeTo(dir).path.replace(File.separatorChar, '/')
                val e = ZipEntry(rel)
                if (f.extension.lowercase() == "jpg") {
                    zos.setLevel(0)
                } else {
                    zos.setLevel(6)
                }
                zos.putNextEntry(e)
                FileInputStream(f).use { it.copyTo(zos, 1 shl 16) }
                zos.closeEntry()
            }
        }
        return zf
    }

    companion object {
        // Small enough to be stiff, few enough for ARCore to follow them all.
        private const val GROUP_FRAMES = 12
        private const val GROUP_M = 0.4f
        private const val GROUP_DEG = 30f

        fun distance(a: Pose, b: Pose): Float {
            val dx = a.tx() - b.tx(); val dy = a.ty() - b.ty(); val dz = a.tz() - b.tz()
            return sqrt(dx * dx + dy * dy + dz * dz)
        }

        fun angleDeg(a: Pose, b: Pose): Float {
            val qa = a.rotationQuaternion
            val qb = b.rotationQuaternion
            val dot = abs(qa[0] * qb[0] + qa[1] * qb[1] + qa[2] * qb[2] + qa[3] * qb[3]).coerceAtMost(1f)
            return Math.toDegrees(2.0 * acos(dot.toDouble())).toFloat()
        }
    }
}
