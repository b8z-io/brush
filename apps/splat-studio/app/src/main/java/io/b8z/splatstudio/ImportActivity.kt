package io.b8z.splatstudio

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/**
 * Receives "Share to Splat Studio" and "Open with Splat Studio" from other apps, copies
 * the file into the library, then shows the library. A separate activity so the library
 * and a running Brush stay in their own task.
 */
class ImportActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = "Importing into Splat Studio…"
            textSize = 16f
            setPadding(60, 50, 60, 50)
        })
        val uris = incoming(intent)
        if (uris.isEmpty()) {
            finish()
            return
        }
        thread {
            val msgs = uris.map { uri ->
                when (val r = Importer.import(this, uri)) {
                    is Importer.Result.Splat -> "Added splat ${r.file.nameWithoutExtension}"
                    is Importer.Result.Capture -> "Added capture ${r.zip.nameWithoutExtension}"
                    is Importer.Result.Failed -> "Skipped: ${r.reason}"
                }
            }
            runOnUiThread {
                Toast.makeText(this, msgs.joinToString("\n"), Toast.LENGTH_LONG).show()
                startActivity(Intent(this, StudioActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                finish()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun incoming(i: Intent): List<Uri> = when (i.action) {
        Intent.ACTION_VIEW -> listOfNotNull(i.data)
        Intent.ACTION_SEND -> listOfNotNull(i.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
        Intent.ACTION_SEND_MULTIPLE -> i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
        else -> emptyList()
    }
}
