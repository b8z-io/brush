package io.b8z.splatstudio

import android.opengl.GLES20
import android.opengl.Matrix
import java.nio.FloatBuffer

/**
 * Draws world-space points over the camera image: green = already captured
 * (coverage feedback), cyan = keyframe camera positions (your path).
 */
class PointRenderer(private val capacity: Int = 200_000) {
    private var program = 0
    private var aPos = 0
    private var uMvp = 0
    private var uColor = 0
    private var uSize = 0
    private val buf: FloatBuffer = GlUtil.floatBuffer(capacity * 3)
    private var count = 0
    private val mvp = FloatArray(16)

    fun create() {
        program = GlUtil.program(
            """
            uniform mat4 u_Mvp;
            uniform float u_Size;
            attribute vec4 a_Position;
            void main() { gl_Position = u_Mvp * vec4(a_Position.xyz, 1.0); gl_PointSize = u_Size; }
            """.trimIndent(),
            """
            precision mediump float;
            uniform vec4 u_Color;
            void main() { gl_FragColor = u_Color; }
            """.trimIndent()
        )
        aPos = GLES20.glGetAttribLocation(program, "a_Position")
        uMvp = GLES20.glGetUniformLocation(program, "u_Mvp")
        uColor = GLES20.glGetUniformLocation(program, "u_Color")
        uSize = GLES20.glGetUniformLocation(program, "u_Size")
    }

    /** xyz triples */
    fun update(points: FloatArray) {
        val n = minOf(points.size / 3, capacity)
        buf.position(0)
        buf.put(points, 0, n * 3)
        buf.position(0)
        count = n
    }

    fun draw(view: FloatArray, proj: FloatArray, r: Float, g: Float, b: Float, a: Float, size: Float) {
        if (count == 0) return
        Matrix.multiplyMM(mvp, 0, proj, 0, view, 0)
        GLES20.glUseProgram(program)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        GLES20.glUniform4f(uColor, r, g, b, a)
        GLES20.glUniform1f(uSize, size)
        buf.position(0)
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, buf)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glDrawArrays(GLES20.GL_POINTS, 0, count)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisable(GLES20.GL_BLEND)
    }
}
