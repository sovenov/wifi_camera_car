package local.videowifi.viewer

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20 as GL
import android.opengl.GLUtils
import android.view.Surface
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class EncoderSurface(private val target: Surface, private val size: VideoSize) : Closeable {
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var texture = 0
    private var program = 0
    private var oldWidth = 0
    private var oldHeight = 0

    init {
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 0))
            val attributes = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                0x3142, 1, EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] == 1)
            val config = checkNotNull(configs[0])
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            window = EGL14.eglCreateWindowSurface(display, config, target, intArrayOf(EGL14.EGL_NONE), 0)
            makeCurrent()
            setupProgram()
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private val vertices = ByteBuffer.allocateDirect(16 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 0f, 1f, 1f, -1f, 1f, 1f, -1f, 1f, 0f, 0f, 1f, 1f, 1f, 0f))
            rewind()
        }

    fun draw(bitmap: Bitmap, timeNs: Long) {
        makeCurrent()
        GL.glBindTexture(GL.GL_TEXTURE_2D, texture)
        if (bitmap.width != oldWidth || bitmap.height != oldHeight) {
            GLUtils.texImage2D(GL.GL_TEXTURE_2D, 0, bitmap, 0)
            oldWidth = bitmap.width
            oldHeight = bitmap.height
        } else GLUtils.texSubImage2D(GL.GL_TEXTURE_2D, 0, 0, 0, bitmap)
        GL.glViewport(0, 0, size.width, size.height)
        GL.glUseProgram(program)
        val position = GL.glGetAttribLocation(program, "position")
        val uv = GL.glGetAttribLocation(program, "uv")
        vertices.position(0)
        GL.glVertexAttribPointer(position, 2, GL.GL_FLOAT, false, 16, vertices)
        vertices.position(2)
        GL.glVertexAttribPointer(uv, 2, GL.GL_FLOAT, false, 16, vertices)
        GL.glEnableVertexAttribArray(position)
        GL.glEnableVertexAttribArray(uv)
        GL.glDrawArrays(GL.GL_TRIANGLE_STRIP, 0, 4)
        check(EGLExt.eglPresentationTimeANDROID(display, window, timeNs))
        check(EGL14.eglSwapBuffers(display, window))
    }

    private fun setupProgram() {
        val vertex = shader(GL.GL_VERTEX_SHADER, """
            attribute vec2 position;
            attribute vec2 uv;
            varying vec2 tex;
            void main() { tex = uv; gl_Position = vec4(position, 0.0, 1.0); }
        """.trimIndent())
        val fragment = shader(GL.GL_FRAGMENT_SHADER, """
            precision mediump float;
            uniform sampler2D image;
            varying vec2 tex;
            void main() { gl_FragColor = texture2D(image, tex); }
        """.trimIndent())
        program = GL.glCreateProgram()
        GL.glAttachShader(program, vertex)
        GL.glAttachShader(program, fragment)
        GL.glLinkProgram(program)
        GL.glDeleteShader(vertex)
        GL.glDeleteShader(fragment)
        val linked = IntArray(1)
        GL.glGetProgramiv(program, GL.GL_LINK_STATUS, linked, 0)
        check(linked[0] == 1)
        val textures = IntArray(1)
        GL.glGenTextures(1, textures, 0)
        texture = textures[0]
        GL.glBindTexture(GL.GL_TEXTURE_2D, texture)
        GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, GL.GL_LINEAR)
        GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, GL.GL_LINEAR)
        GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_S, GL.GL_CLAMP_TO_EDGE)
        GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_T, GL.GL_CLAMP_TO_EDGE)
    }

    private fun makeCurrent() {
        check(EGL14.eglMakeCurrent(display, window, window, context))
    }

    private fun shader(type: Int, source: String): Int {
        val shader = GL.glCreateShader(type)
        GL.glShaderSource(shader, source)
        GL.glCompileShader(shader)
        val compiled = IntArray(1)
        GL.glGetShaderiv(shader, GL.GL_COMPILE_STATUS, compiled, 0)
        check(compiled[0] == 1)
        return shader
    }

    override fun close() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
            EGL14.eglReleaseThread()
            display = EGL14.EGL_NO_DISPLAY
        }
        target.release()
    }
}
