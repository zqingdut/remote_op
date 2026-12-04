#include <jni.h>
#include "uinput_touch_injector.h"

static airgesture::UinputTouchInjector* gInjector = nullptr;

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_airgesture_whiteboard_touch_NativeTouchInjector_nativeInit(JNIEnv*, jobject) {
    if (!gInjector) {
        gInjector = new airgesture::UinputTouchInjector();
    }
    return gInjector->init() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_airgesture_whiteboard_touch_NativeTouchInjector_nativeUpdateSingleTouch(
    JNIEnv*, jobject, jboolean down, jfloat normX, jfloat normY) {
    if (gInjector) {
        gInjector->updateSingleTouch(down == JNI_TRUE, normX, normY);
    }
}

JNIEXPORT void JNICALL
Java_com_airgesture_whiteboard_touch_NativeTouchInjector_nativeUpdateTwoFingerTouch(
    JNIEnv*, jobject, jboolean down, jfloat x0, jfloat y0, jfloat x1, jfloat y1) {
    if (gInjector) {
        gInjector->updateTwoFingerTouch(down == JNI_TRUE, x0, y0, x1, y1);
    }
}

JNIEXPORT void JNICALL
Java_com_airgesture_whiteboard_touch_NativeTouchInjector_nativeTriggerSwipe(
    JNIEnv*, jobject, jfloat startX, jfloat startY, jfloat endX, jfloat endY, jint durationMs) {
    if (gInjector) {
        gInjector->triggerSwipe(startX, startY, endX, endY, durationMs);
    }
}

JNIEXPORT void JNICALL
Java_com_airgesture_whiteboard_touch_NativeTouchInjector_nativeReleaseAll(JNIEnv*, jobject) {
    if (gInjector) {
        gInjector->releaseAll();
    }
}

JNIEXPORT jlong JNICALL
Java_com_airgesture_whiteboard_touch_NativeTouchInjector_nativeGetTxFrameCount(JNIEnv*, jobject) {
    return gInjector ? static_cast<jlong>(gInjector->getTxFrameCount()) : 0L;
}

JNIEXPORT jint JNICALL
Java_com_airgesture_whiteboard_touch_NativeTouchInjector_nativeGetLastErrno(JNIEnv*, jobject) {
    return gInjector ? static_cast<jint>(gInjector->getLastErrno()) : -1;
}

JNIEXPORT void JNICALL
Java_com_airgesture_whiteboard_touch_NativeTouchInjector_nativeDestroy(JNIEnv*, jobject) {
    if (gInjector) {
        gInjector->destroy();
        delete gInjector;
        gInjector = nullptr;
    }
}

} // extern "C"
