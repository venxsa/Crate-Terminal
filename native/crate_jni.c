#include <android/bitmap.h>
#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "crate.h"

#define TAG "crate-jni"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define CRATE_SYMBOLS(X)                                                                          \
    X(crate_api_version)                                                                          \
    X(crate_last_error)                                                                           \
    X(crate_set_log_callback)                                                                     \
    X(crate_config_new)                                                                           \
    X(crate_config_free)                                                                          \
    X(crate_config_set_cpu_backend)                                                               \
    X(crate_config_set_cpus)                                                                      \
    X(crate_config_set_memory)                                                                    \
    X(crate_config_set_jit_size)                                                                  \
    X(crate_config_set_kernel)                                                                    \
    X(crate_config_set_initrd)                                                                    \
    X(crate_config_set_cmdline)                                                                   \
    X(crate_config_add_disk)                                                                      \
    X(crate_config_add_network)                                                                   \
    X(crate_config_add_port_forward)                                                              \
    X(crate_config_add_console)                                                                   \
    X(crate_console_write)                                                                        \
    X(crate_config_add_display)                                                                   \
    X(crate_config_set_display_modes)                                                             \
    X(crate_display_set_active)                                                                   \
    X(crate_display_set_modes)                                                                    \
    X(crate_config_add_input)                                                                     \
    X(crate_input_key)                                                                            \
    X(crate_input_pointer)                                                                        \
    X(crate_input_scroll)                                                                         \
    X(crate_config_set_state_callback)                                                            \
    X(crate_machine_create)                                                                       \
    X(crate_machine_start)                                                                        \
    X(crate_machine_kill)                                                                         \
    X(crate_machine_wait)                                                                         \
    X(crate_machine_state)                                                                        \
    X(crate_machine_free)

#define DECLARE(n) static __typeof__(n) *n##_fp;
CRATE_SYMBOLS(DECLARE)
#undef DECLARE
#define C(n) n##_fp

static JavaVM *g_vm;
static jclass g_native_class;
static jmethodID g_on_console_output;
static jmethodID g_on_state;
static jmethodID g_on_frame;
static pthread_key_t g_detach_key;

static crate_machine *g_machine;
static uint32_t g_console_index;
static bool g_has_console;

static pthread_mutex_t g_input_lock = PTHREAD_MUTEX_INITIALIZER;
static uint8_t *g_input_buf;
static size_t g_input_len;
static size_t g_input_cap;

static pthread_mutex_t g_frame_lock = PTHREAD_MUTEX_INITIALIZER;
static uint8_t *g_frame_buf;
static uint32_t g_frame_w;
static uint32_t g_frame_h;
static atomic_int g_frame_pending;

static void detach_thread(void *unused) {
    (void)unused;
    if (g_vm) {
        (*g_vm)->DetachCurrentThread(g_vm);
    }
}

static JNIEnv *get_env(void) {
    JNIEnv *env = NULL;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) {
        return env;
    }
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) {
        return NULL;
    }
    pthread_setspecific(g_detach_key, (void *)1);
    return env;
}

static void log_callback(void *context, crate_log_level level, const char *message) {
    (void)context;
    int prio = ANDROID_LOG_INFO;
    switch (level) {
    case CRATE_LOG_ERROR:
        prio = ANDROID_LOG_ERROR;
        break;
    case CRATE_LOG_WARN:
        prio = ANDROID_LOG_WARN;
        break;
    case CRATE_LOG_INFO:
        prio = ANDROID_LOG_INFO;
        break;
    case CRATE_LOG_DEBUG:
        prio = ANDROID_LOG_DEBUG;
        break;
    }
    __android_log_write(prio, "crate", message);
}

static void flush_input_locked(void) {
    if (!g_machine || !g_has_console) {
        return;
    }
    while (g_input_len > 0) {
        size_t taken = C(crate_console_write)(g_machine, g_console_index, g_input_buf, g_input_len);
        if (taken == 0) {
            break;
        }
        memmove(g_input_buf, g_input_buf + taken, g_input_len - taken);
        g_input_len -= taken;
    }
}

static void console_output(void *context, uint32_t console, const uint8_t *bytes, size_t length) {
    (void)context;
    (void)console;
    JNIEnv *env = get_env();
    if (!env || length == 0) {
        return;
    }
    jbyteArray array = (*env)->NewByteArray(env, (jsize)length);
    if (!array) {
        return;
    }
    (*env)->SetByteArrayRegion(env, array, 0, (jsize)length, (const jbyte *)bytes);
    (*env)->CallStaticVoidMethod(env, g_native_class, g_on_console_output, array);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
    }
    (*env)->DeleteLocalRef(env, array);
}

static void console_input_ready(void *context, uint32_t console) {
    (void)context;
    (void)console;
    pthread_mutex_lock(&g_input_lock);
    flush_input_locked();
    pthread_mutex_unlock(&g_input_lock);
}

static void state_callback(void *context, crate_state state, crate_stop_reason reason) {
    (void)context;
    JNIEnv *env = get_env();
    if (!env) {
        return;
    }
    (*env)->CallStaticVoidMethod(env, g_native_class, g_on_state, (jint)state, (jint)reason);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
    }
}

static void frame_callback(void *context, uint32_t display, const crate_frame *frame) {
    (void)context;
    (void)display;
    if (!frame || !frame->pixels || frame->width == 0 || frame->height == 0) {
        return;
    }
    pthread_mutex_lock(&g_frame_lock);
    bool resized = g_frame_buf == NULL || g_frame_w != frame->width || g_frame_h != frame->height;
    if (resized) {
        free(g_frame_buf);
        g_frame_buf = malloc((size_t)frame->width * frame->height * 4);
        g_frame_w = frame->width;
        g_frame_h = frame->height;
    }
    if (g_frame_buf) {
        size_t row_bytes = (size_t)frame->width * 4;
        uint32_t y0 = 0;
        uint32_t y1 = frame->height;
        uint32_t x0 = 0;
        uint32_t x1 = frame->width;
        if (!resized && frame->dirty_width > 0 && frame->dirty_height > 0 &&
            frame->dirty_x + frame->dirty_width <= frame->width &&
            frame->dirty_y + frame->dirty_height <= frame->height) {
            x0 = frame->dirty_x;
            x1 = frame->dirty_x + frame->dirty_width;
            y0 = frame->dirty_y;
            y1 = frame->dirty_y + frame->dirty_height;
        }
        for (uint32_t y = y0; y < y1; y++) {
            memcpy(g_frame_buf + y * row_bytes + (size_t)x0 * 4,
                   frame->pixels + (size_t)y * frame->stride + (size_t)x0 * 4,
                   (size_t)(x1 - x0) * 4);
        }
    }
    uint32_t w = g_frame_w;
    uint32_t h = g_frame_h;
    pthread_mutex_unlock(&g_frame_lock);

    if (atomic_exchange(&g_frame_pending, 1) == 0) {
        JNIEnv *env = get_env();
        if (env) {
            (*env)->CallStaticVoidMethod(env, g_native_class, g_on_frame, (jint)w, (jint)h);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
            }
        }
    }
}

static jstring last_error_string(JNIEnv *env) {
    const char *err = C(crate_last_error)();
    return (*env)->NewStringUTF(env, err ? err : "unknown error");
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_vm = vm;
    pthread_key_create(&g_detach_key, detach_thread);
    return JNI_VERSION_1_6;
}

JNIEXPORT jstring JNICALL Java_com_android_virtualization_terminal_CrateNative_load(
    JNIEnv *env, jclass clazz, jstring path) {
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    void *handle = dlopen(p, RTLD_NOW | RTLD_GLOBAL);
    (*env)->ReleaseStringUTFChars(env, path, p);
    if (!handle) {
        const char *err = dlerror();
        return (*env)->NewStringUTF(env, err ? err : "dlopen failed");
    }
#define RESOLVE(n)                                                                                \
    n##_fp = (__typeof__(n) *)dlsym(handle, #n);                                                  \
    if (!n##_fp) {                                                                                \
        char msg[160];                                                                            \
        snprintf(msg, sizeof(msg), "missing symbol %s", #n);                                      \
        return (*env)->NewStringUTF(env, msg);                                                    \
    }
    CRATE_SYMBOLS(RESOLVE)
#undef RESOLVE
    g_native_class = (jclass)(*env)->NewGlobalRef(env, clazz);
    g_on_console_output =
        (*env)->GetStaticMethodID(env, clazz, "onConsoleOutput", "([B)V");
    g_on_state = (*env)->GetStaticMethodID(env, clazz, "onState", "(II)V");
    g_on_frame = (*env)->GetStaticMethodID(env, clazz, "onFrame", "(II)V");
    if (!g_on_console_output || !g_on_state || !g_on_frame) {
        return (*env)->NewStringUTF(env, "callback methods not found");
    }
    C(crate_set_log_callback)(log_callback, NULL, CRATE_LOG_INFO);
    return NULL;
}

JNIEXPORT jint JNICALL Java_com_android_virtualization_terminal_CrateNative_apiVersion(
    JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (jint)C(crate_api_version)();
}

JNIEXPORT jstring JNICALL Java_com_android_virtualization_terminal_CrateNative_create(
    JNIEnv *env, jclass clazz, jstring kernel, jstring initrd, jstring cmdline, jint cpus,
    jint memory_mib, jint jit_mib, jobjectArray disks, jintArray disk_flags, jboolean net,
    jobjectArray forwards, jint console_kind, jint gpu, jint display_w, jint display_h,
    jboolean input) {
    (void)clazz;
    if (g_machine) {
        return (*env)->NewStringUTF(env, "a machine already exists");
    }
    crate_config *config = C(crate_config_new)("virt");
    if (!config) {
        return last_error_string(env);
    }
    jstring result = NULL;
    crate_status st;

#define CHECK(call)                                                                               \
    st = (call);                                                                                  \
    if (st != CRATE_OK) {                                                                         \
        result = last_error_string(env);                                                          \
        goto done;                                                                                \
    }

    const char *k = (*env)->GetStringUTFChars(env, kernel, NULL);
    st = C(crate_config_set_kernel)(config, k);
    (*env)->ReleaseStringUTFChars(env, kernel, k);
    if (st != CRATE_OK) {
        result = last_error_string(env);
        goto done;
    }

    if (initrd) {
        const char *i = (*env)->GetStringUTFChars(env, initrd, NULL);
        st = C(crate_config_set_initrd)(config, i);
        (*env)->ReleaseStringUTFChars(env, initrd, i);
        if (st != CRATE_OK) {
            result = last_error_string(env);
            goto done;
        }
    }

    const char *c = (*env)->GetStringUTFChars(env, cmdline, NULL);
    st = C(crate_config_set_cmdline)(config, c);
    (*env)->ReleaseStringUTFChars(env, cmdline, c);
    if (st != CRATE_OK) {
        result = last_error_string(env);
        goto done;
    }

    CHECK(C(crate_config_set_cpu_backend)(config, CRATE_CPU_JIT));
    CHECK(C(crate_config_set_cpus)(config, (uint32_t)cpus));
    CHECK(C(crate_config_set_memory)(config, (uint64_t)memory_mib * 1024 * 1024));
    if (jit_mib > 0) {
        CHECK(C(crate_config_set_jit_size)(config, (size_t)jit_mib * 1024 * 1024));
    }

    jsize disk_count = disks ? (*env)->GetArrayLength(env, disks) : 0;
    jint *flags = disk_count > 0 ? (*env)->GetIntArrayElements(env, disk_flags, NULL) : NULL;
    for (jsize d = 0; d < disk_count; d++) {
        jstring js = (jstring)(*env)->GetObjectArrayElement(env, disks, d);
        const char *path = (*env)->GetStringUTFChars(env, js, NULL);
        st = C(crate_config_add_disk)(config, path, (uint32_t)flags[d]);
        (*env)->ReleaseStringUTFChars(env, js, path);
        (*env)->DeleteLocalRef(env, js);
        if (st != CRATE_OK) {
            (*env)->ReleaseIntArrayElements(env, disk_flags, flags, JNI_ABORT);
            result = last_error_string(env);
            goto done;
        }
    }
    if (flags) {
        (*env)->ReleaseIntArrayElements(env, disk_flags, flags, JNI_ABORT);
    }

    jsize forward_count = forwards ? (*env)->GetArrayLength(env, forwards) : 0;
    if (net || forward_count > 0) {
        uint32_t network = 0;
        CHECK(C(crate_config_add_network)(config, &network));
        for (jsize f = 0; f < forward_count; f++) {
            jstring js = (jstring)(*env)->GetObjectArrayElement(env, forwards, f);
            const char *spec = (*env)->GetStringUTFChars(env, js, NULL);
            char proto[8] = {0};
            char addr[64] = {0};
            unsigned host_port = 0;
            unsigned guest_port = 0;
            int n = sscanf(spec, "%7[^:]:%63[^:]:%u:%u", proto, addr, &host_port, &guest_port);
            (*env)->ReleaseStringUTFChars(env, js, spec);
            (*env)->DeleteLocalRef(env, js);
            if (n != 4 || host_port > 65535 || guest_port > 65535) {
                result = (*env)->NewStringUTF(env, "invalid port forward");
                goto done;
            }
            st = C(crate_config_add_port_forward)(
                config, network, strcmp(proto, "udp") == 0 ? CRATE_UDP : CRATE_TCP, addr,
                (uint16_t)host_port, (uint16_t)guest_port);
            if (st != CRATE_OK) {
                result = last_error_string(env);
                goto done;
            }
        }
    }

    crate_console_callbacks callbacks;
    memset(&callbacks, 0, sizeof(callbacks));
    callbacks.size = sizeof(callbacks);
    callbacks.output = console_output;
    callbacks.input_ready = console_input_ready;
    uint32_t console_index = 0;
    CHECK(C(crate_config_add_console)(
        config, console_kind == 1 ? CRATE_CONSOLE_VIRTIO : CRATE_CONSOLE_SERIAL, &callbacks,
        &console_index));

    if (gpu > 0) {
        crate_display_callbacks display_callbacks;
        memset(&display_callbacks, 0, sizeof(display_callbacks));
        display_callbacks.size = sizeof(display_callbacks);
        display_callbacks.frame = frame_callback;
        uint32_t display_index = 0;
        CHECK(C(crate_config_add_display)(config, gpu == 2 ? CRATE_GPU_VIRGL : CRATE_GPU_2D,
                                          &display_callbacks, &display_index));
        if (display_w >= 16 && display_h >= 16) {
            crate_display_mode mode = {(uint32_t)display_w, (uint32_t)display_h};
            CHECK(C(crate_config_set_display_modes)(config, display_index, &mode, 1));
        }
    }
    if (input) {
        CHECK(C(crate_config_add_input)(config, CRATE_INPUT_KEYBOARD | CRATE_INPUT_TABLET));
    }

    CHECK(C(crate_config_set_state_callback)(config, state_callback, NULL));

    crate_machine *machine = NULL;
    CHECK(C(crate_machine_create)(config, &machine));
    pthread_mutex_lock(&g_input_lock);
    g_machine = machine;
    g_console_index = console_index;
    g_has_console = true;
    g_input_len = 0;
    pthread_mutex_unlock(&g_input_lock);

done:
    C(crate_config_free)(config);
    return result;
#undef CHECK
}

JNIEXPORT jstring JNICALL Java_com_android_virtualization_terminal_CrateNative_start(
    JNIEnv *env, jclass clazz) {
    (void)clazz;
    if (!g_machine) {
        return (*env)->NewStringUTF(env, "no machine");
    }
    if (C(crate_machine_start)(g_machine) != CRATE_OK) {
        return last_error_string(env);
    }
    return NULL;
}

JNIEXPORT void JNICALL Java_com_android_virtualization_terminal_CrateNative_kill(JNIEnv *env,
                                                                                  jclass clazz) {
    (void)env;
    (void)clazz;
    if (g_machine) {
        C(crate_machine_kill)(g_machine);
    }
}

JNIEXPORT jboolean JNICALL Java_com_android_virtualization_terminal_CrateNative_waitStopped(
    JNIEnv *env, jclass clazz, jlong timeout_ms) {
    (void)env;
    (void)clazz;
    if (!g_machine) {
        return JNI_TRUE;
    }
    return C(crate_machine_wait)(g_machine, (int64_t)timeout_ms) == CRATE_OK ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL Java_com_android_virtualization_terminal_CrateNative_state(JNIEnv *env,
                                                                                   jclass clazz) {
    (void)env;
    (void)clazz;
    if (!g_machine) {
        return CRATE_STATE_STOPPED;
    }
    return (jint)C(crate_machine_state)(g_machine);
}

JNIEXPORT void JNICALL Java_com_android_virtualization_terminal_CrateNative_release(
    JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    crate_machine *machine = NULL;
    pthread_mutex_lock(&g_input_lock);
    machine = g_machine;
    g_machine = NULL;
    g_has_console = false;
    g_input_len = 0;
    pthread_mutex_unlock(&g_input_lock);
    if (machine) {
        C(crate_machine_free)(machine);
    }
    pthread_mutex_lock(&g_frame_lock);
    free(g_frame_buf);
    g_frame_buf = NULL;
    g_frame_w = 0;
    g_frame_h = 0;
    pthread_mutex_unlock(&g_frame_lock);
    atomic_store(&g_frame_pending, 0);
}

JNIEXPORT void JNICALL Java_com_android_virtualization_terminal_CrateNative_consoleWrite(
    JNIEnv *env, jclass clazz, jbyteArray data, jint offset, jint length) {
    (void)clazz;
    if (length <= 0) {
        return;
    }
    pthread_mutex_lock(&g_input_lock);
    if (g_has_console) {
        size_t need = g_input_len + (size_t)length;
        if (need > (1u << 20)) {
            pthread_mutex_unlock(&g_input_lock);
            return;
        }
        if (need > g_input_cap) {
            size_t cap = g_input_cap ? g_input_cap : 4096;
            while (cap < need) {
                cap *= 2;
            }
            uint8_t *grown = realloc(g_input_buf, cap);
            if (!grown) {
                pthread_mutex_unlock(&g_input_lock);
                return;
            }
            g_input_buf = grown;
            g_input_cap = cap;
        }
        (*env)->GetByteArrayRegion(env, data, offset, length, (jbyte *)(g_input_buf + g_input_len));
        g_input_len += (size_t)length;
        flush_input_locked();
    }
    pthread_mutex_unlock(&g_input_lock);
}

JNIEXPORT void JNICALL Java_com_android_virtualization_terminal_CrateNative_displaySetActive(
    JNIEnv *env, jclass clazz, jboolean active) {
    (void)env;
    (void)clazz;
    if (g_machine) {
        C(crate_display_set_active)(g_machine, 0, active == JNI_TRUE);
        if (active == JNI_TRUE) {
            atomic_store(&g_frame_pending, 0);
        }
    }
}

JNIEXPORT void JNICALL Java_com_android_virtualization_terminal_CrateNative_displaySetMode(
    JNIEnv *env, jclass clazz, jint width, jint height) {
    (void)env;
    (void)clazz;
    if (g_machine && width >= 16 && height >= 16) {
        crate_display_mode mode = {(uint32_t)width, (uint32_t)height};
        C(crate_display_set_modes)(g_machine, 0, &mode, 1);
    }
}

JNIEXPORT jboolean JNICALL Java_com_android_virtualization_terminal_CrateNative_blit(
    JNIEnv *env, jclass clazz, jobject bitmap) {
    (void)clazz;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return JNI_FALSE;
    }
    atomic_store(&g_frame_pending, 0);
    jboolean ok = JNI_FALSE;
    pthread_mutex_lock(&g_frame_lock);
    if (g_frame_buf && g_frame_w == info.width && g_frame_h == info.height) {
        void *pixels = NULL;
        if (AndroidBitmap_lockPixels(env, bitmap, &pixels) == ANDROID_BITMAP_RESULT_SUCCESS) {
            for (uint32_t y = 0; y < info.height; y++) {
                const uint32_t *src = (const uint32_t *)(g_frame_buf + (size_t)y * g_frame_w * 4);
                uint32_t *dst = (uint32_t *)((uint8_t *)pixels + (size_t)y * info.stride);
                for (uint32_t x = 0; x < info.width; x++) {
                    dst[x] = src[x] | 0xFF000000u;
                }
            }
            AndroidBitmap_unlockPixels(env, bitmap);
            ok = JNI_TRUE;
        }
    }
    pthread_mutex_unlock(&g_frame_lock);
    return ok;
}

JNIEXPORT void JNICALL Java_com_android_virtualization_terminal_CrateNative_inputKey(
    JNIEnv *env, jclass clazz, jint code, jboolean down) {
    (void)env;
    (void)clazz;
    if (g_machine) {
        C(crate_input_key)(g_machine, (uint16_t)code, down == JNI_TRUE);
    }
}

JNIEXPORT void JNICALL Java_com_android_virtualization_terminal_CrateNative_inputPointer(
    JNIEnv *env, jclass clazz, jint x, jint y, jint buttons) {
    (void)env;
    (void)clazz;
    if (g_machine) {
        C(crate_input_pointer)(g_machine, (uint32_t)x, (uint32_t)y, (uint32_t)buttons);
    }
}

JNIEXPORT void JNICALL Java_com_android_virtualization_terminal_CrateNative_inputScroll(
    JNIEnv *env, jclass clazz, jint dx, jint dy) {
    (void)env;
    (void)clazz;
    if (g_machine) {
        C(crate_input_scroll)(g_machine, dx, dy);
    }
}
