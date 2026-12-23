#include "jnienv.h"

#include <atomic>
#include <cstdlib>

static std::atomic<JavaVM*> s_java_vm{nullptr};

JNIEnv *getJniEnv() {
    JavaVM *vm = s_java_vm.load(std::memory_order_acquire);
    if (!vm) return nullptr;
    JNIEnv *env = nullptr;

    switch (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6)) {
        case JNI_OK:
            return env;
        case JNI_EDETACHED: {
            JavaVMAttachArgs args;
            args.name = nullptr;
            args.group = nullptr;
            args.version = JNI_VERSION_1_6;

            if (!vm->AttachCurrentThreadAsDaemon(&env, &args)) {
                return env;
            }
            break;
        }
    }
    return nullptr;
};

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *aJavaVM, void *aReserved) {
    (void) aReserved;
    s_java_vm.store(aJavaVM, std::memory_order_release);
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT void JNICALL JNI_OnUnload(JavaVM *aJavaVM, void *aReserved) {
    (void) aJavaVM;
    (void) aReserved;
    s_java_vm.store(nullptr, std::memory_order_release);
}
