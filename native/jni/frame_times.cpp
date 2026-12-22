// When the system took each picture drawn into a window (EGL_ANDROID_get_frame_timestamps): the rendered cast's lip
// sync (CastLipSync) needs to know which drawn picture each composition carries.
#include <jni.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>

namespace {

PFNEGLGETNEXTFRAMEIDANDROIDPROC nextFrameId = nullptr;
PFNEGLGETFRAMETIMESTAMPSANDROIDPROC frameTimestamps = nullptr;

bool load() {
    if (nextFrameId == nullptr || frameTimestamps == nullptr) {
        nextFrameId = reinterpret_cast<PFNEGLGETNEXTFRAMEIDANDROIDPROC>(
            eglGetProcAddress("eglGetNextFrameIdANDROID"));
        frameTimestamps = reinterpret_cast<PFNEGLGETFRAMETIMESTAMPSANDROIDPROC>(
            eglGetProcAddress("eglGetFrameTimestampsANDROID"));
    }
    return nextFrameId != nullptr && frameTimestamps != nullptr;
}

}  // namespace

extern "C" {

// The id the next picture swapped into the surface will have; -1 where it cannot be told.
JNIEXPORT jlong JNICALL Java_com_hawkynt_mediadroyd_player_FrameTimes_nextFrame(
    JNIEnv*, jobject, jlong display, jlong surface) {
    if (!load()) return -1;
    EGLuint64KHR id = 0;
    if (!nextFrameId(reinterpret_cast<EGLDisplay>(display), reinterpret_cast<EGLSurface>(surface), &id)) return -1;
    return static_cast<jlong>(id);
}

// When the system took the picture [frame] for a composition, in System.nanoTime's ns; -2 while not yet known,
// -1 where it never will be.
JNIEXPORT jlong JNICALL Java_com_hawkynt_mediadroyd_player_FrameTimes_latchedAt(
    JNIEnv*, jobject, jlong display, jlong surface, jlong frame) {
    if (!load()) return -1;
    const EGLint names[] = {EGL_COMPOSITION_LATCH_TIME_ANDROID};
    EGLnsecsANDROID values[] = {EGL_TIMESTAMP_INVALID_ANDROID};
    if (!frameTimestamps(reinterpret_cast<EGLDisplay>(display), reinterpret_cast<EGLSurface>(surface),
                         static_cast<EGLuint64KHR>(frame), 1, names, values)) {
        return -1;
    }
    return static_cast<jlong>(values[0]);
}

}
