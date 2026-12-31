package io.b8z.splatstudio

import android.app.Activity
import android.app.AlertDialog

/** How to record a scan that trains well. Shown before the first one, then from the Tips button. */
object Tips {
    private const val SEEN = "tips_seen"

    private val TEXT = """
        Before you start
        • Turn on every light you will use. Stop screens, fans and lamps that change colour, and keep people and pets out.
        • Wipe the lens.

        Moving
        • Step or slide sideways. Turning on the spot shows no depth.
        • Go slowly, slower still in dim light. Each view should share most of what the last one showed.
        • Keep furniture or edges in view, not only bare wall, glass or a mirror.

        A room
        • Keep your back near the wall and look across to the far side.
        • Go round three times: at chest height, then high looking down, then low looking up.

        One object
        • Circle it at two or three heights and keep it in the middle.

        To finish
        • Move in smoothly on anything that matters.
        • End looking at what you started on. It helps to correct drift.
        • Two to three minutes is plenty.
    """.trimIndent()

    fun show(activity: Activity) {
        Actions.prefs(activity).edit().putBoolean(SEEN, true).apply()
        AlertDialog.Builder(activity)
            .setTitle("Recording a good scan")
            .setMessage(TEXT)
            .setPositiveButton("Got it", null)
            .show()
    }

    fun showOnce(activity: Activity) {
        if (!Actions.prefs(activity).getBoolean(SEEN, false)) show(activity)
    }
}
