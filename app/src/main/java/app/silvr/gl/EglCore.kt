package app.silvr.gl

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.view.Surface

/**
 * An OpenGL ES 3 context bound to the calling thread, with window or offscreen surfaces.
 * The config is recordable when the driver offers one, so a window surface on a video encoder's
 * input works too ([recordable]).
 */
class EglCore {
    val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val config: EGLConfig
    val context: EGLContext

    /** The config has EGL_RECORDABLE_ANDROID: its window surfaces can feed a MediaCodec input surface. */
    val recordable: Boolean

    init {
        check(display != EGL14.EGL_NO_DISPLAY) { "No EGL display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }
        val base = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val withRecordable = base + intArrayOf(EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE)
        recordable = EGL14.eglChooseConfig(display, withRecordable, 0, configs, 0, 1, count, 0) && count[0] > 0
        if (!recordable) {
            check(EGL14.eglChooseConfig(display, base + EGL14.EGL_NONE, 0, configs, 0, 1, count, 0) && count[0] > 0) { "No ES3 config" }
        }
        config = configs[0]!!
        android.util.Log.i("SilvrGl", "EGL config: ES3 RGBA8888, recordable=$recordable")
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
    }

    fun createWindowSurface(surface: Surface): EGLSurface =
        EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
            .also { check(it != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" } }

    fun createOffscreenSurface(): EGLSurface =
        EGL14.eglCreatePbufferSurface(
            display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
        )

    fun makeCurrent(surface: EGLSurface) {
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent failed" }
    }

    fun swap(surface: EGLSurface): Boolean = EGL14.eglSwapBuffers(display, surface)

    fun releaseSurface(surface: EGLSurface) {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, surface)
    }

    fun release() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
        EGL14.eglTerminate(display)
    }

    private companion object {
        /** EGL_ANDROID_recordable; not in EGL14 or EGLExt. */
        const val EGL_RECORDABLE_ANDROID = 0x3142
    }
}
