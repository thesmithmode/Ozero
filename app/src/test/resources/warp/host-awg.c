#include <jni.h>

// The JVM resolves these symbols through the actual GoBackend native declarations.
// Only the test controls the returned handles and failures. No sockets or descriptors are opened.
static jint event(JNIEnv *env, const char *name, jint value) {
    jclass host = (*env)->FindClass(env, "ru/ozero/app/warp/HostAwg");
    if (host == NULL) return -1;
    jmethodID call = (*env)->GetStaticMethodID(env, host, "record", "(Ljava/lang/String;I)I");
    if (call == NULL) return -1;
    jstring key = (*env)->NewStringUTF(env, name);
    if (key == NULL) return -1;
    return (*env)->CallStaticIntMethod(env, host, call, key, value);
}

JNIEXPORT jint JNICALL Java_org_amnezia_awg_GoBackend_awgTurnOn(
    JNIEnv *env, jclass type, jstring name, jint fd, jstring ini, jstring path) {
    return event(env, "on", fd);
}

JNIEXPORT void JNICALL Java_org_amnezia_awg_GoBackend_awgTurnOff(JNIEnv *env, jclass type, jint handle) {
    event(env, "off", handle);
}

JNIEXPORT jint JNICALL Java_org_amnezia_awg_GoBackend_awgGetSocketV4(JNIEnv *env, jclass type, jint handle) {
    return event(env, "v4", handle);
}

JNIEXPORT jint JNICALL Java_org_amnezia_awg_GoBackend_awgGetSocketV6(JNIEnv *env, jclass type, jint handle) {
    return event(env, "v6", handle);
}

JNIEXPORT jstring JNICALL Java_org_amnezia_awg_GoBackend_awgVersion(JNIEnv *env, jclass type) {
    jint version = event(env, "version", 0);
    if ((*env)->ExceptionCheck(env) || !version) return NULL;
    return (*env)->NewStringUTF(env, "test-awg");
}

JNIEXPORT void JNICALL Java_org_amnezia_awg_ProxyGoBackend_awgSetSocketProtector(
    JNIEnv *env, jclass type, jobject protector) {
    jclass api = (*env)->GetObjectClass(env, protector);
    if (api == NULL) return;
    jmethodID bypass = (*env)->GetMethodID(env, api, "bypass", "(I)I");
    if (bypass == NULL) return;
    jint protection = (*env)->CallIntMethod(env, protector, bypass, 11);
    if (!(*env)->ExceptionCheck(env)) event(env, "protect", protection);
}

JNIEXPORT jint JNICALL Java_org_amnezia_awg_ProxyGoBackend_awgStartProxy(
    JNIEnv *env, jclass type, jstring name, jstring ini, jstring path, jint port) {
    return event(env, "proxy", port);
}

JNIEXPORT void JNICALL Java_org_amnezia_awg_ProxyGoBackend_awgStopProxy(JNIEnv *env, jclass type) {
    event(env, "stop", 0);
}

JNIEXPORT void JNICALL Java_org_amnezia_awg_ProxyGoBackend_awgResetJNIGlobals(JNIEnv *env, jclass type) {
    event(env, "reset", 0);
}
