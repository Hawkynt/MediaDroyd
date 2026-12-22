package com.hawkynt.mediadroyd.player

import android.opengl.EGL14
import android.opengl.EGLDisplay
import android.opengl.EGLSurface

/**
 * When the system took each picture drawn into an EGL window for a composition (EGL_ANDROID_get_frame_timestamps,
 * native/jni/frame_times.cpp): which drawn picture a composition carries, for the rendered cast's lip sync.
 */
internal object FrameTimes {
    private const val EGL_TIMESTAMPS_ANDROID = 0x3430

    /** A latch time not known yet. */
    const val PENDING = -2L

    private val loaded = runCatching { System.loadLibrary("mediadroyd_neural") }.isSuccess

    /** Whether [display] reports them; [window] then starts collecting them. */
    fun start(display: EGLDisplay, window: EGLSurface): Boolean =
        loaded && EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS)?.contains("EGL_ANDROID_get_frame_timestamps") ==
            true && EGL14.eglSurfaceAttrib(display, window, EGL_TIMESTAMPS_ANDROID, EGL14.EGL_TRUE)

    /** The id of the next picture swapped into [window]; -1 where it cannot be told. */
    fun next(display: EGLDisplay, window: EGLSurface): Long = nextFrame(display.nativeHandle, window.nativeHandle)

    /** When the system took the picture [frame] of [window]: System.nanoTime's ns, [PENDING], or -1 for never. */
    fun latched(display: EGLDisplay, window: EGLSurface, frame: Long): Long =
        latchedAt(display.nativeHandle, window.nativeHandle, frame)

    private external fun nextFrame(display: Long, surface: Long): Long

    private external fun latchedAt(display: Long, surface: Long, frame: Long): Long
}
