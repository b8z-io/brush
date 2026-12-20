package io.b8z.splatstudio

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.view.KeyEvent
import androidx.activity.OnBackPressedCallback
import com.splats.app.FilePicker

/**
 * Brush itself: upstream Brush's GameActivity host (com.splats.app.MainActivity, used
 * unchanged) running in its own ":brush" process, with three phone-friendly additions:
 *
 *  - Back asks before closing, because closing stops any training in progress.
 *  - Closing ends the process, so the next launch starts Brush fresh (winit allows one
 *    event loop per process).
 *  - Cancelling Brush's own file picker no longer crashes (upstream reads a null Intent).
 */
class BrushActivity : com.splats.app.MainActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = confirmClose()
        })
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Catch Back before GameActivity hands it to the native side.
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) confirmClose()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private var asking = false

    private fun confirmClose() {
        if (asking || isFinishing) return
        asking = true
        AlertDialog.Builder(this)
            .setTitle("Back to Studio?")
            .setMessage("This closes Brush and stops any training. Splats exported so far stay in your library.")
            .setPositiveButton("Close Brush") { _, _ -> finish() }
            .setNegativeButton("Stay", null)
            .setOnDismissListener { asking = false }
            .show()
    }

    @Deprecated("Brush uses the classic result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == FilePicker.REQUEST_CODE_PICK_FILE && data?.data == null) {
            FilePicker.onPicked(requestCode, -1)
            return
        }
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onDestroy() {
        val closing = isFinishing
        super.onDestroy()
        if (closing) {
            // The library is underneath in the same task; end this process so Brush starts
            // clean next time.
            Process.killProcess(Process.myPid())
        }
    }
}
