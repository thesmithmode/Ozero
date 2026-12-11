#include <assert.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>

#include <jni.h>

#include "android/log.h"
#include "byedpi/error.h"
#include "listener-control.h"

typedef struct {
    const char *value;
} FakeString;

typedef struct {
    jsize length;
    FakeString *values[4];
} FakeArray;

static jboolean exception_pending;
static int throw_on_element = -1;
static int throw_on_chars = -1;
static int return_null_chars = -1;
static int release_calls;
static int delete_calls;
static FakeArray *active_array;
static int expected_count;
static const char *expected_values[4];
static int native_main_calls;
static int clear_calls;
static JNIEnv *current_env;
static int callback_checks_enabled;
static jint nested_start_result;
static jint stop_result;
static jint force_close_result;
static int requested_main_result = 23;
static int fail_next_calloc;
static const char *fail_strdup_value;

struct params params;

extern jint Java_ru_ozero_enginebyedpi_ByeDpiProxy_jniStartProxy(
    JNIEnv *env,
    jobject thiz,
    jobjectArray args
);
extern jint Java_ru_ozero_enginebyedpi_ByeDpiProxy_jniStopProxy(JNIEnv *env, jobject thiz);
extern jint Java_ru_ozero_enginebyedpi_ByeDpiProxy_jniForceClose(JNIEnv *env, jobject thiz);

extern void *__real_calloc(size_t count, size_t size);
extern char *__real_strdup(const char *value);

void *__wrap_calloc(size_t count, size_t size) {
    if (fail_next_calloc) {
        fail_next_calloc = 0;
        return NULL;
    }
    return __real_calloc(count, size);
}

char *__wrap_strdup(const char *value) {
    if (fail_strdup_value != NULL && strcmp(fail_strdup_value, value) == 0) {
        fail_strdup_value = NULL;
        return NULL;
    }
    return __real_strdup(value);
}

void clear_params(char *line, char **argv) {
    (void)line;
    (void)argv;
    clear_calls++;
    memset(&params, 0, sizeof(params));
}

int byedpi_main(int argc, char **argv) {
    native_main_calls++;
    assert(argc == expected_count + 1);
    assert(strcmp(argv[0], "byedpi") == 0);
    for (int i = 0; i < expected_count; i++) {
        if (expected_values[i] == NULL) {
            assert(argv[i + 1] == NULL);
        } else {
            assert(argv[i + 1] != NULL);
            assert(strcmp(argv[i + 1], expected_values[i]) == 0);
        }
    }

    if (callback_checks_enabled) {
        nested_start_result = Java_ru_ozero_enginebyedpi_ByeDpiProxy_jniStartProxy(
            current_env,
            NULL,
            (jobjectArray)active_array
        );
        stop_result = Java_ru_ozero_enginebyedpi_ByeDpiProxy_jniStopProxy(current_env, NULL);
        force_close_result = Java_ru_ozero_enginebyedpi_ByeDpiProxy_jniForceClose(current_env, NULL);
    }
    return requested_main_result;
}

int __android_log_print(int priority, const char *tag, const char *format, ...) {
    (void)priority;
    (void)tag;
    (void)format;
    return 0;
}

static jsize JNICALL fake_get_array_length(JNIEnv *env, jarray array) {
    (void)env;
    return ((FakeArray *)array)->length;
}

static jobject JNICALL fake_get_object_array_element(JNIEnv *env, jobjectArray array, jsize index) {
    (void)env;
    assert(array == (jobjectArray)active_array);
    if (index == throw_on_element) {
        exception_pending = JNI_TRUE;
    }
    return (jobject)active_array->values[index];
}

static jboolean JNICALL fake_exception_check(JNIEnv *env) {
    (void)env;
    return exception_pending;
}

static void JNICALL fake_exception_clear(JNIEnv *env) {
    (void)env;
    exception_pending = JNI_FALSE;
}

static const char *JNICALL fake_get_string_utf_chars(JNIEnv *env, jstring string, jboolean *is_copy) {
    (void)env;
    if (is_copy != NULL) {
        *is_copy = JNI_FALSE;
    }
    FakeString *value = (FakeString *)string;
    if (value == NULL) {
        return NULL;
    }
    if (throw_on_chars >= 0 && value == active_array->values[throw_on_chars]) {
        exception_pending = JNI_TRUE;
    }
    if (return_null_chars >= 0 && value == active_array->values[return_null_chars]) {
        return NULL;
    }
    return value->value;
}

static void JNICALL fake_release_string_utf_chars(JNIEnv *env, jstring string, const char *chars) {
    (void)env;
    (void)string;
    (void)chars;
    release_calls++;
}

static void JNICALL fake_delete_local_ref(JNIEnv *env, jobject reference) {
    (void)env;
    (void)reference;
    delete_calls++;
}

static const struct JNINativeInterface_ jni_functions = {
    .GetArrayLength = fake_get_array_length,
    .GetObjectArrayElement = fake_get_object_array_element,
    .ExceptionCheck = fake_exception_check,
    .ExceptionClear = fake_exception_clear,
    .GetStringUTFChars = fake_get_string_utf_chars,
    .ReleaseStringUTFChars = fake_release_string_utf_chars,
    .DeleteLocalRef = fake_delete_local_ref,
};

static JNIEnv jni_env_value = (JNIEnv)&jni_functions;

static FakeString string_value(const char *value) {
    FakeString result = {.value = value};
    return result;
}

static void configure_array(FakeArray *array, FakeString **values, int count) {
    memset(array, 0, sizeof(*array));
    array->length = count;
    for (int i = 0; i < count; i++) {
        array->values[i] = values[i];
    }
    active_array = array;
}

static void expect_values(const char **values, int count) {
    expected_count = count;
    memset(expected_values, 0, sizeof(expected_values));
    for (int i = 0; i < count; i++) {
        expected_values[i] = values[i];
    }
}

static jint start(FakeArray *array) {
    active_array = array;
    return Java_ru_ozero_enginebyedpi_ByeDpiProxy_jniStartProxy(
        current_env,
        NULL,
        (jobjectArray)array
    );
}

int main(void) {
    current_env = &jni_env_value;
    FakeArray array;

    assert(Java_ru_ozero_enginebyedpi_ByeDpiProxy_jniStopProxy(current_env, NULL) == -1);
    assert(Java_ru_ozero_enginebyedpi_ByeDpiProxy_jniForceClose(current_env, NULL) == -1);

    FakeString alpha = string_value("alpha");
    FakeString beta = string_value("beta");
    FakeString *values[] = {&alpha, &beta};
    configure_array(&array, values, 2);
    const char *expected[] = {"alpha", "beta"};
    expect_values(expected, 2);
    callback_checks_enabled = 1;
    assert(start(&array) == requested_main_result);
    assert(native_main_calls == 1);
    assert(clear_calls == 1);
    assert(release_calls == 2);
    assert(delete_calls == 2);
    assert(nested_start_result == -2);
    assert(stop_result == 0);
    assert(force_close_result == 0);
    assert(ozero_listener_stop() == -1);

    callback_checks_enabled = 0;
    FakeString *null_value[] = {NULL};
    configure_array(&array, null_value, 1);
    const char *expected_null[] = {NULL};
    expect_values(expected_null, 1);
    assert(start(&array) == requested_main_result);

    FakeString gamma = string_value("gamma");
    FakeString *single_value[] = {&gamma};
    configure_array(&array, single_value, 1);
    const char *expected_gamma[] = {"gamma"};
    expect_values(expected_gamma, 1);
    throw_on_element = 0;
    int calls_before_error = native_main_calls;
    assert(start(&array) == -1);
    assert(exception_pending == JNI_FALSE);
    assert(native_main_calls == calls_before_error);
    throw_on_element = -1;

    throw_on_chars = 0;
    int deletes_before_error = delete_calls;
    assert(start(&array) == -1);
    assert(exception_pending == JNI_FALSE);
    assert(delete_calls == deletes_before_error + 1);
    throw_on_chars = -1;

    return_null_chars = 0;
    deletes_before_error = delete_calls;
    assert(start(&array) == -1);
    assert(delete_calls == deletes_before_error + 1);
    return_null_chars = -1;

    fail_next_calloc = 1;
    assert(start(&array) == -1);
    fail_strdup_value = "byedpi";
    assert(start(&array) == -1);
    fail_strdup_value = "gamma";
    assert(start(&array) == -1);

    requested_main_result = 0;
    expect_values(expected_gamma, 1);
    assert(start(&array) == 0);
    assert(native_main_calls == calls_before_error + 1);
    return 0;
}
