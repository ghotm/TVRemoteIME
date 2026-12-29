#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <stdbool.h>
#include <stdio.h>
#include <time.h>

#ifdef __ANDROID__
#include <android/log.h>
#define LOG_TAG "QuickJsJni"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#else
#define LOGW(...) fprintf(stderr, __VA_ARGS__)
#endif

#include "quickjs.h"

#define MAX_PENDING 128
#define MAX_TIMERS 32

typedef struct PendingCall {
    int used;
    char *id;
    JSValue resolve_fn;
    JSValue reject_fn;
} PendingCall;

typedef struct TimerEntry {
    int used;
    int id;
    int repeat;
    JSValue cb;
} TimerEntry;

typedef struct QCtx {
    JSRuntime *rt;
    JSContext *ctx;
    int context_id;
    int seq;
    int timer_seq;
    PendingCall pending[MAX_PENDING];
    TimerEntry timers[MAX_TIMERS];
} QCtx;

typedef struct QRt {
    JSRuntime *rt;
    volatile int64_t deadline_ms;
} QRt;

static JavaVM *g_vm = NULL;
static jobject g_host = NULL;
static jmethodID mid_host_call = NULL;
static jmethodID mid_host_call_sync = NULL;
static jmethodID mid_invocation_settled = NULL;
static jmethodID mid_timer_schedule = NULL;
static jmethodID mid_timer_cancel = NULL;
static jmethodID mid_normalize_module = NULL;
static jmethodID mid_load_module = NULL;

static JNIEnv *jni_env(void) {
    if (!g_vm) return NULL;
    JNIEnv *env = NULL;
    jint rc = (*g_vm)->GetEnv(g_vm, (void **) &env, JNI_VERSION_1_6);
    if (rc == JNI_EDETACHED) {
        if ((*g_vm)->AttachCurrentThread(g_vm, (void **) &env, NULL) != JNI_OK) return NULL;
    } else if (rc != JNI_OK) {
        return NULL;
    }
    return env;
}

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

static JSValue js_host_call(JSContext *ctx, JSValueConst this_val, int argc, JSValueConst *argv) {
    QCtx *q = (QCtx *) JS_GetContextOpaque(ctx);
    if (!q) return JS_UNDEFINED;
    const char *method = JS_ToCString(ctx, argc > 0 ? argv[0] : JS_UNDEFINED);
    const char *args = JS_ToCString(ctx, argc > 1 ? argv[1] : JS_UNDEFINED);
    if (!method) return JS_EXCEPTION;
    char call_id[96];
    snprintf(call_id, sizeof(call_id), "h%d_%d", q->context_id, ++q->seq);
    int slot = -1;
    for (int i = 0; i < MAX_PENDING; i++) {
        if (!q->pending[i].used) { slot = i; break; }
    }
    if (slot < 0) {
        JS_FreeCString(ctx, method);
        if (args) JS_FreeCString(ctx, args);
        return JS_ThrowInternalError(ctx, "too-many-host-calls");
    }
    JSValue funcs[2];
    JSValue promise = JS_NewPromiseCapability(ctx, funcs);
    q->pending[slot].used = 1;
    q->pending[slot].id = strdup(call_id);
    q->pending[slot].resolve_fn = funcs[0];
    q->pending[slot].reject_fn = funcs[1];
    if (g_host) {
        JNIEnv *env = jni_env();
        if (env) {
            (*env)->PushLocalFrame(env, 16);
            jstring jcid = (*env)->NewStringUTF(env, call_id);
            jstring jm = (*env)->NewStringUTF(env, method);
            jstring ja = (*env)->NewStringUTF(env, args ? args : "{}");
            (*env)->CallVoidMethod(env, g_host, mid_host_call, q->context_id, jcid, jm, ja);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionDescribe(env);
                (*env)->ExceptionClear(env);
            }
            (*env)->PopLocalFrame(env, NULL);
        }
    }
    JS_FreeCString(ctx, method);
    if (args) JS_FreeCString(ctx, args);
    return promise;
}

static JSValue js_host_call_sync(JSContext *ctx, JSValueConst this_val, int argc, JSValueConst *argv) {
    QCtx *q = (QCtx *) JS_GetContextOpaque(ctx);
    if (!q) return JS_UNDEFINED;
    const char *method = JS_ToCString(ctx, argc > 0 ? argv[0] : JS_UNDEFINED);
    const char *args = JS_ToCString(ctx, argc > 1 ? argv[1] : JS_UNDEFINED);
    if (!method) return JS_EXCEPTION;
    char *result = NULL;
    if (g_host) {
        JNIEnv *env = jni_env();
        if (env) {
            (*env)->PushLocalFrame(env, 16);
            jstring jm = (*env)->NewStringUTF(env, method);
            jstring ja = (*env)->NewStringUTF(env, args ? args : "{}");
            jstring jr = (jstring) (*env)->CallObjectMethod(env, g_host, mid_host_call_sync, q->context_id, jm, ja);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionDescribe(env);
                (*env)->ExceptionClear(env);
                jr = NULL;
            }
            if (jr) {
                const char *utf = (*env)->GetStringUTFChars(env, jr, NULL);
                if (utf) {
                    result = strdup(utf);
                    (*env)->ReleaseStringUTFChars(env, jr, utf);
                }
            }
            (*env)->PopLocalFrame(env, NULL);
        }
    }
    JS_FreeCString(ctx, method);
    if (args) JS_FreeCString(ctx, args);
    JSValue ret = result ? JS_NewString(ctx, result) : JS_UNDEFINED;
    free(result);
    return ret;
}

static JSValue js_invocation_settle(JSContext *ctx, JSValueConst this_val, int argc, JSValueConst *argv) {
    QCtx *q = (QCtx *) JS_GetContextOpaque(ctx);
    if (!q) return JS_UNDEFINED;
    const char *call_id = JS_ToCString(ctx, argc > 0 ? argv[0] : JS_UNDEFINED);
    int ok = JS_ToBool(ctx, argc > 1 ? argv[1] : JS_FALSE);
    const char *payload = JS_ToCString(ctx, argc > 2 ? argv[2] : JS_UNDEFINED);
    if (g_host && call_id) {
        JNIEnv *env = jni_env();
        if (env) {
            (*env)->PushLocalFrame(env, 16);
            jstring jc = (*env)->NewStringUTF(env, call_id);
            jstring jp = (*env)->NewStringUTF(env, payload ? payload : "null");
            (*env)->CallVoidMethod(env, g_host, mid_invocation_settled, q->context_id, jc, ok ? JNI_TRUE : JNI_FALSE, jp);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionDescribe(env);
                (*env)->ExceptionClear(env);
            }
            (*env)->PopLocalFrame(env, NULL);
        }
    }
    if (call_id) JS_FreeCString(ctx, call_id);
    if (payload) JS_FreeCString(ctx, payload);
    return JS_UNDEFINED;
}

static JSValue js_timer_set(JSContext *ctx, JSValueConst this_val, int argc, JSValueConst *argv) {
    QCtx *q = (QCtx *) JS_GetContextOpaque(ctx);
    if (!q) return JS_UNDEFINED;
    int64_t delay = 0;
    if (argc > 0) JS_ToInt64(ctx, &delay, argv[0]);
    if (delay < 0) delay = 0;
    if (delay > 600000) delay = 600000;
    int repeat = argc > 1 ? JS_ToBool(ctx, argv[1]) : 0;
    if (argc < 3 || !JS_IsFunction(ctx, argv[2])) {
        return JS_ThrowTypeError(ctx, "timer callback must be function");
    }
    int slot = -1;
    for (int i = 0; i < MAX_TIMERS; i++) {
        if (!q->timers[i].used) { slot = i; break; }
    }
    if (slot < 0) return JS_ThrowInternalError(ctx, "too-many-timers");
    int id = ++q->timer_seq;
    q->timers[slot].used = 1;
    q->timers[slot].id = id;
    q->timers[slot].repeat = repeat ? 1 : 0;
    q->timers[slot].cb = JS_DupValue(ctx, argv[2]);
    if (g_host) {
        JNIEnv *env = jni_env();
        if (env) {
            (*env)->PushLocalFrame(env, 8);
            (*env)->CallVoidMethod(env, g_host, mid_timer_schedule, q->context_id, (jlong) id, (jlong) delay, repeat ? JNI_TRUE : JNI_FALSE);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionDescribe(env);
                (*env)->ExceptionClear(env);
            }
            (*env)->PopLocalFrame(env, NULL);
        }
    }
    return JS_NewInt32(ctx, id);
}

static JSValue js_timer_clear(JSContext *ctx, JSValueConst this_val, int argc, JSValueConst *argv) {
    QCtx *q = (QCtx *) JS_GetContextOpaque(ctx);
    if (!q) return JS_UNDEFINED;
    int32_t tmpid = 0; if (argc > 0) JS_ToInt32(ctx, &tmpid, argv[0]); int id = (int) tmpid;
    for (int i = 0; i < MAX_TIMERS; i++) {
        if (q->timers[i].used && q->timers[i].id == id) {
            JS_FreeValue(ctx, q->timers[i].cb);
            q->timers[i].used = 0;
            q->timers[i].cb = JS_UNDEFINED;
            break;
        }
    }
    if (g_host) {
        JNIEnv *env = jni_env();
        if (env) {
            (*env)->PushLocalFrame(env, 8);
            (*env)->CallVoidMethod(env, g_host, mid_timer_cancel, q->context_id, (jlong) id);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionDescribe(env);
                (*env)->ExceptionClear(env);
            }
            (*env)->PopLocalFrame(env, NULL);
        }
    }
    return JS_UNDEFINED;
}

static void pump_jobs(JSContext *ctx, int max_jobs) {
    if (!ctx) return;
    JSRuntime *rt = JS_GetRuntime(ctx);
    for (int i = 0; i < max_jobs; i++) {
        JSContext *pctx = NULL;
        int rc = JS_ExecutePendingJob(rt, &pctx);
        if (rc <= 0) {
            if (rc < 0 && pctx) {
                JSValue exc = JS_GetException(pctx);
                const char *msg = JS_ToCString(pctx, exc);
                if (msg) { LOGW("unhandled job error: %s\n", msg); JS_FreeCString(pctx, msg); }
                JS_FreeValue(pctx, exc);
            }
            break;
        }
    }
}

static char *exception_text(JSContext *ctx) {
    JSValue exc = JS_GetException(ctx);
    const char *msg = JS_ToCString(ctx, exc);
    char *out = strdup(msg ? msg : "unknown error");
    if (msg) JS_FreeCString(ctx, msg);
    JS_FreeValue(ctx, exc);
    return out;
}

static void set_deadline_local(JSRuntime *rt, int64_t ms) {
    QRt *q = (QRt *) JS_GetRuntimeOpaque(rt);
    if (q) q->deadline_ms = ms > 0 ? now_ms() + ms : 0;
}

static char *make_result_json(JSContext *ctx, int ok, const char *code, const char *message) {
    JSValue obj = JS_NewObject(ctx);
    JS_SetPropertyStr(ctx, obj, "ok", JS_NewBool(ctx, ok != 0));
    if (code) JS_SetPropertyStr(ctx, obj, "error", JS_NewString(ctx, code));
    if (message) JS_SetPropertyStr(ctx, obj, "message", JS_NewString(ctx, message));
    JSValue str = JS_JSONStringify(ctx, obj, JS_UNDEFINED, JS_UNDEFINED);
    JS_FreeValue(ctx, obj);
    char *out = NULL;
    if (!JS_IsException(str)) {
        const char *s = JS_ToCString(ctx, str);
        if (s) { out = strdup(s); JS_FreeCString(ctx, s); }
    } else {
        JS_FreeValue(ctx, JS_GetException(ctx));
    }
    JS_FreeValue(ctx, str);
    if (!out) out = strdup(ok ? "{\"ok\":true}" : "{\"ok\":false,\"error\":\"error\",\"message\":\"error\"}");
    return out;
}

static char *module_error_json(JSContext *ctx, const char *code, const char *message) {
    return make_result_json(ctx, 0, code, message);
}

static void java_on_host_call(int context_id, const char *call_id, const char *method, const char *args) {
    if (!g_host) return;
    JNIEnv *env = jni_env();
    if (!env) return;
    (*env)->PushLocalFrame(env, 16);
    jstring jc = (*env)->NewStringUTF(env, call_id);
    jstring jm = (*env)->NewStringUTF(env, method);
    jstring ja = (*env)->NewStringUTF(env, args ? args : "{}");
    (*env)->CallVoidMethod(env, g_host, mid_host_call, context_id, jc, jm, ja);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionDescribe(env); (*env)->ExceptionClear(env); }
    (*env)->PopLocalFrame(env, NULL);
}

static void java_on_invocation_settled(int context_id, const char *call_id, int ok, const char *payload) {
    if (!g_host) return;
    JNIEnv *env = jni_env();
    if (!env) return;
    (*env)->PushLocalFrame(env, 16);
    jstring jc = (*env)->NewStringUTF(env, call_id);
    jstring jp = (*env)->NewStringUTF(env, payload ? payload : "null");
    (*env)->CallVoidMethod(env, g_host, mid_invocation_settled, context_id, jc, ok ? JNI_TRUE : JNI_FALSE, jp);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionDescribe(env); (*env)->ExceptionClear(env); }
    (*env)->PopLocalFrame(env, NULL);
}

static char *java_call_string(jmethodID mid, int context_id, const char *a, const char *b) {
    if (!g_host) return NULL;
    JNIEnv *env = jni_env();
    if (!env) return NULL;
    (*env)->PushLocalFrame(env, 16);
    jstring ja = (*env)->NewStringUTF(env, a ? a : "");
    jstring jb = b ? (*env)->NewStringUTF(env, b) : NULL;
    jstring jr = (jstring) (*env)->CallObjectMethod(env, g_host, mid, context_id, ja, jb);
    char *out = NULL;
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
        jr = NULL;
    }
    if (jr) {
        const char *utf = (*env)->GetStringUTFChars(env, jr, NULL);
        if (utf) { out = strdup(utf); (*env)->ReleaseStringUTFChars(env, jr, utf); }
    }
    (*env)->PopLocalFrame(env, NULL);
    return out;
}

static char *java_normalize_module(int context_id, const char *base, const char *spec) {
    if (!g_host) return NULL;
    JNIEnv *env = jni_env();
    if (!env) return NULL;
    (*env)->PushLocalFrame(env, 16);
    jstring jb = (*env)->NewStringUTF(env, base ? base : "");
    jstring js = (*env)->NewStringUTF(env, spec ? spec : "");
    jstring jr = (jstring) (*env)->CallObjectMethod(env, g_host, mid_normalize_module, context_id, jb, js);
    char *out = NULL;
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
        jr = NULL;
    }
    if (jr) {
        const char *utf = (*env)->GetStringUTFChars(env, jr, NULL);
        if (utf) { out = strdup(utf); (*env)->ReleaseStringUTFChars(env, jr, utf); }
    }
    (*env)->PopLocalFrame(env, NULL);
    return out;
}

static char *java_load_module(int context_id, const char *module_name) {
    if (!g_host) return NULL;
    JNIEnv *env = jni_env();
    if (!env) return NULL;
    (*env)->PushLocalFrame(env, 16);
    jstring jm = (*env)->NewStringUTF(env, module_name ? module_name : "");
    jstring jr = (jstring) (*env)->CallObjectMethod(env, g_host, mid_load_module, context_id, jm);
    char *out = NULL;
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
        jr = NULL;
    }
    if (jr) {
        const char *utf = (*env)->GetStringUTFChars(env, jr, NULL);
        if (utf) { out = strdup(utf); (*env)->ReleaseStringUTFChars(env, jr, utf); }
    }
    (*env)->PopLocalFrame(env, NULL);
    return out;
}

/* 从 loadModule 的 JSON 取 source；失败时返回 NULL 并写出错误。 */
static char *take_module_source(JSContext *ctx, const char *json, char **err_code, char **err_msg) {
    if (!json) {
        *err_code = strdup("import-not-found");
        *err_msg = strdup("module not found");
        return NULL;
    }
    JSValue obj = JS_ParseJSON(ctx, json, strlen(json), "<module-loader>");
    if (JS_IsException(obj)) {
        JS_FreeValue(ctx, JS_GetException(ctx));
        *err_code = strdup("module-load-error");
        *err_msg = strdup("invalid module loader response");
        return NULL;
    }
    JSValue okv = JS_GetPropertyStr(ctx, obj, "ok");
    int ok = JS_ToBool(ctx, okv);
    JS_FreeValue(ctx, okv);
    if (!ok) {
        JSValue cv = JS_GetPropertyStr(ctx, obj, "error");
        JSValue mv = JS_GetPropertyStr(ctx, obj, "message");
        const char *c = JS_ToCString(ctx, cv);
        const char *m = JS_ToCString(ctx, mv);
        *err_code = strdup(c ? c : "module-load-error");
        *err_msg = strdup(m ? m : "module load failed");
        if (c) JS_FreeCString(ctx, c);
        if (m) JS_FreeCString(ctx, m);
        JS_FreeValue(ctx, cv);
        JS_FreeValue(ctx, mv);
        JS_FreeValue(ctx, obj);
        return NULL;
    }
    JSValue sv = JS_GetPropertyStr(ctx, obj, "source");
    const char *src = JS_ToCString(ctx, sv);
    char *out = src ? strdup(src) : NULL;
    if (src) JS_FreeCString(ctx, src);
    JS_FreeValue(ctx, sv);
    JS_FreeValue(ctx, obj);
    if (!out) {
        *err_code = strdup("module-load-error");
        *err_msg = strdup("empty module source");
    }
    return out;
}

static char *module_normalize(JSContext *ctx, const char *base_name, const char *module_name, void *opaque) {
    QCtx *q = (QCtx *) JS_GetContextOpaque(ctx);
    if (!q) return NULL;
    char *norm = java_normalize_module(q->context_id, base_name, module_name);
    if (!norm || !*norm) {
        free(norm);
        JS_ThrowReferenceError(ctx, "import-not-allowed: %s", module_name ? module_name : "");
        return NULL;
    }
    char *out = js_strdup(ctx, norm);
    free(norm);
    return out;
}

static JSModuleDef *module_loader(JSContext *ctx, const char *module_name, void *opaque, JSValueConst attrs) {
    QCtx *q = (QCtx *) JS_GetContextOpaque(ctx);
    if (!q) return NULL;
    char *json = java_load_module(q->context_id, module_name);
    char *err_code = NULL;
    char *err_msg = NULL;
    char *src = take_module_source(ctx, json, &err_code, &err_msg);
    free(json);
    if (!src) {
        JS_ThrowReferenceError(ctx, "%s: %s", err_code ? err_code : "import-failed", err_msg ? err_msg : "");
        free(err_code);
        free(err_msg);
        return NULL;
    }
    JSValue val = JS_Eval(ctx, src, strlen(src), module_name, JS_EVAL_TYPE_MODULE | JS_EVAL_FLAG_COMPILE_ONLY);
    free(src);
    if (JS_IsException(val)) return NULL;
    JSModuleDef *m = (JSModuleDef *) JS_VALUE_GET_PTR(val);
    JS_FreeValue(ctx, val);
    return m;
}

static int module_check_attrs(JSContext *ctx, void *opaque, JSValueConst attributes) {
    return 0;
}

static void dynamic_import(JSContext *ctx, const char *base_name, const char *filename,
                           JSValue token, JSValueConst attributes, void *opaque) {
    JSValue exception = JS_UNDEFINED;
    JSValue promise = JS_LoadModule(ctx, base_name, filename, attributes);
    if (JS_IsException(promise)) {
        exception = JS_GetException(ctx);
    }
    JS_FinishDynamicImport(ctx, token, promise, exception);
}

static int interrupt_handler(JSContext *ctx, void *opaque) {
    QRt *q = (QRt *) opaque;
    if (!q || q->deadline_ms <= 0) return 0;
    return now_ms() > q->deadline_ms ? 1 : 0;
}

static jmethodID get_required_method(JNIEnv *env, jclass c, const char *name, const char *sig) {
    jmethodID id = (*env)->GetMethodID(env, c, name, sig);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
        LOGW("nativeSetHost: missing host method %s%s\n", name, sig);
        return NULL;
    }
    return id;
}

JNIEXPORT void JNICALL Java_com_android_tvremoteime_quickjs_QuickJsNative_nativeSetHost(
        JNIEnv *env, jclass cls, jobject host) {
    if (g_vm == NULL) (*env)->GetJavaVM(env, &g_vm);
    if (g_host) { (*env)->DeleteGlobalRef(env, g_host); g_host = NULL; }
    if (!host) return;
    g_host = (*env)->NewGlobalRef(env, host);
    if (!g_host) return;
    jclass c = (*env)->GetObjectClass(env, host);
    mid_host_call = get_required_method(env, c, "onHostCall", "(ILjava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
    mid_host_call_sync = get_required_method(env, c, "onHostCallSync", "(ILjava/lang/String;Ljava/lang/String;)Ljava/lang/String;");
    mid_invocation_settled = get_required_method(env, c, "onInvocationSettled", "(ILjava/lang/String;ZLjava/lang/String;)V");
    mid_timer_schedule = get_required_method(env, c, "onTimerSchedule", "(IJJZ)V");
    mid_timer_cancel = get_required_method(env, c, "onTimerCancel", "(IJ)V");
    mid_normalize_module = get_required_method(env, c, "normalizeModule", "(ILjava/lang/String;Ljava/lang/String;)Ljava/lang/String;");
    mid_load_module = get_required_method(env, c, "loadModule", "(ILjava/lang/String;)Ljava/lang/String;");
    (*env)->DeleteLocalRef(env, c);
    if (!mid_host_call || !mid_host_call_sync || !mid_invocation_settled || !mid_timer_schedule
            || !mid_timer_cancel || !mid_normalize_module || !mid_load_module) {
        (*env)->DeleteGlobalRef(env, g_host);
        g_host = NULL;
    }
}

JNIEXPORT jlong JNICALL Java_com_android_tvremoteime_quickjs_QuickJsNative_nativeCreateRuntime(
        JNIEnv *env, jclass cls) {
    QRt *q = (QRt *) calloc(1, sizeof(QRt));
    if (!q) return 0;
    JSRuntime *rt = JS_NewRuntime();
    if (!rt) { free(q); return 0; }
    q->rt = rt;
    q->deadline_ms = 0;
    JS_SetRuntimeOpaque(rt, q);
    JS_SetMemoryLimit(rt, 64LL * 1024 * 1024);
    JS_SetMaxStackSize(rt, 512LL * 1024);
    JS_SetInterruptHandler(rt, interrupt_handler, q);
    JS_SetModuleLoaderFunc2(rt, module_normalize, module_loader, module_check_attrs, NULL);
    JS_SetDynamicImportFunc(rt, dynamic_import, NULL);
    return (jlong) (intptr_t) q;
}

JNIEXPORT void JNICALL Java_com_android_tvremoteime_quickjs_QuickJsNative_nativeDestroyRuntime(
        JNIEnv *env, jclass cls, jlong rt_ptr) {
    QRt *q = (QRt *) (intptr_t) rt_ptr;
    if (!q) return;
    if (q->rt) JS_FreeRuntime(q->rt);
    free(q);
}

JNIEXPORT void JNICALL Java_com_android_tvremoteime_quickjs_QuickJsNative_nativeSetDeadline(
        JNIEnv *env, jclass cls, jlong rt_ptr, jlong duration_ms) {
    QRt *q = (QRt *) (intptr_t) rt_ptr;
    if (!q) return;
    q->deadline_ms = duration_ms > 0 ? now_ms() + duration_ms : 0;
}

JNIEXPORT jlong JNICALL Java_com_android_tvremoteime_quickjs_QuickJsNative_nativeCreateContext(
        JNIEnv *env, jclass cls, jlong rt_ptr, jint context_id, jstring bootstrap) {
    QRt *qr = (QRt *) (intptr_t) rt_ptr;
    if (!qr || !qr->rt) return 0;
    JSContext *ctx = JS_NewContext(qr->rt);
    if (!ctx) return 0;
    QCtx *q = (QCtx *) calloc(1, sizeof(QCtx));
    if (!q) { JS_FreeContext(ctx); return 0; }
    q->rt = qr->rt;
    q->ctx = ctx;
    q->context_id = context_id;
    for (int i = 0; i < MAX_PENDING; i++) {
        q->pending[i].used = 0;
        q->pending[i].id = NULL;
        q->pending[i].resolve_fn = JS_UNDEFINED;
        q->pending[i].reject_fn = JS_UNDEFINED;
    }
    for (int i = 0; i < MAX_TIMERS; i++) {
        q->timers[i].used = 0;
        q->timers[i].cb = JS_UNDEFINED;
    }
    JS_SetContextOpaque(ctx, q);
    JSValue global = JS_GetGlobalObject(ctx);
    JS_SetPropertyStr(ctx, global, "__tvHostCall",
                      JS_NewCFunction(ctx, js_host_call, "__tvHostCall", 2));
    JS_SetPropertyStr(ctx, global, "__tvHostCallSync",
                      JS_NewCFunction(ctx, js_host_call_sync, "__tvHostCallSync", 2));
    JS_SetPropertyStr(ctx, global, "__tvInvokeSettle",
                      JS_NewCFunction(ctx, js_invocation_settle, "__tvInvokeSettle", 3));
    JS_SetPropertyStr(ctx, global, "__tvTimerSet",
                      JS_NewCFunction(ctx, js_timer_set, "__tvTimerSet", 3));
    JS_SetPropertyStr(ctx, global, "__tvTimerClear",
                      JS_NewCFunction(ctx, js_timer_clear, "__tvTimerClear", 1));
    JS_FreeValue(ctx, global);

    const char *bs = bootstrap ? (*env)->GetStringUTFChars(env, bootstrap, NULL) : NULL;
    if (!bs) {
        JS_FreeContext(ctx);
        free(q);
        return 0;
    }
    JSValue ret = JS_Eval(ctx, bs, strlen(bs), "quickjs://bootstrap.js", JS_EVAL_TYPE_GLOBAL);
    (*env)->ReleaseStringUTFChars(env, bootstrap, bs);
    if (JS_IsException(ret)) {
        char *msg = exception_text(ctx);
        LOGW("bootstrap eval failed: %s\n", msg);
        free(msg);
        JS_FreeContext(ctx);
        free(q);
        return 0;
    }
    JS_FreeValue(ctx, ret);
    return (jlong) (intptr_t) q;
}

JNIEXPORT void JNICALL Java_com_android_tvremoteime_quickjs_QuickJsNative_nativeDestroyContext(
        JNIEnv *env, jclass cls, jlong ctx_ptr) {
    QCtx *q = (QCtx *) (intptr_t) ctx_ptr;
    if (!q) return;
    for (int i = 0; i < MAX_PENDING; i++) {
        if (q->pending[i].used) {
            JS_FreeValue(q->ctx, q->pending[i].resolve_fn);
            JS_FreeValue(q->ctx, q->pending[i].reject_fn);
            free(q->pending[i].id);
            q->pending[i].used = 0;
        }
    }
    for (int i = 0; i < MAX_TIMERS; i++) {
        if (q->timers[i].used) {
            JS_FreeValue(q->ctx, q->timers[i].cb);
            q->timers[i].used = 0;
        }
    }
    JS_FreeContext(q->ctx);
    free(q);
}

JNIEXPORT jstring JNICALL Java_com_android_tvremoteime_quickjs_QuickJsNative_nativeLoadEntry(
        JNIEnv *env, jclass cls, jlong ctx_ptr, jstring module_name) {
    QCtx *q = (QCtx *) (intptr_t) ctx_ptr;
    if (!q) return (*env)->NewStringUTF(env, "{\"ok\":false,\"error\":\"runtime-error\",\"message\":\"context missing\"}");
    JSContext *ctx = q->ctx;
    JSRuntime *rt = q->rt;
    const char *mn = module_name ? (*env)->GetStringUTFChars(env, module_name, NULL) : NULL;
    if (!mn) return (*env)->NewStringUTF(env, "{\"ok\":false,\"error\":\"plugin-load-error\",\"message\":\"empty module name\"}");

    set_deadline_local(rt, 15000);
    char *json = java_load_module(q->context_id, mn);
    char *err_code = NULL;
    char *err_msg = NULL;
    char *src = take_module_source(ctx, json, &err_code, &err_msg);
    free(json);
    char *out_json = NULL;
    if (!src) {
        out_json = module_error_json(ctx, err_code ? err_code : "module-load-error", err_msg ? err_msg : "load failed");
    } else {
        JSValue mod = JS_Eval(ctx, src, strlen(src), mn, JS_EVAL_TYPE_MODULE | JS_EVAL_FLAG_COMPILE_ONLY);
        free(src);
        if (JS_IsException(mod)) {
            char *m = exception_text(ctx);
            out_json = module_error_json(ctx, "module-parse-error", m ? m : "parse error");
            free(m);
        } else if (JS_ResolveModule(ctx, mod) < 0) {
            char *m = exception_text(ctx);
            out_json = module_error_json(ctx, "module-load-error", m ? m : "resolve error");
            free(m);
            JS_FreeValue(ctx, mod);
        } else {
            JSValue eval = JS_EvalFunction(ctx, JS_DupValue(ctx, mod));
            if (JS_IsException(eval)) {
                char *m = exception_text(ctx);
                out_json = module_error_json(ctx, "module-eval-error", m ? m : "eval error");
                free(m);
            } else {
                pump_jobs(ctx, 20000);
                JSModuleDef *mdef = (JSModuleDef *) JS_VALUE_GET_PTR(mod);
                JSValue ns = JS_GetModuleNamespace(ctx, mdef);
                if (JS_IsException(ns)) {
                    char *m = exception_text(ctx);
                    out_json = module_error_json(ctx, "plugin-load-error", m ? m : "namespace error");
                    free(m);
                } else {
                    JSValue global = JS_GetGlobalObject(ctx);
                    JS_SetPropertyStr(ctx, global, "__tvModuleExports", ns);
                    JS_FreeValue(ctx, global);
                    out_json = make_result_json(ctx, 1, NULL, NULL);
                }
                JS_FreeValue(ctx, eval);
            }
            JS_FreeValue(ctx, mod);
        }
    }
    free(err_code);
    free(err_msg);
    if (mn) (*env)->ReleaseStringUTFChars(env, module_name, mn);
    set_deadline_local(rt, 0);
    jstring ret = (*env)->NewStringUTF(env, out_json ? out_json : "{\"ok\":false,\"error\":\"plugin-load-error\"}");
    free(out_json);
    return ret;
}

JNIEXPORT void JNICALL Java_com_android_tvremoteime_quickjs_QuickJsNative_nativeCallExport(
        JNIEnv *env, jclass cls, jlong ctx_ptr, jstring call_id, jstring export_name,
        jstring args_json, jstring env_json, jstring mode, jstring method, jstring group, jstring params_json) {
    QCtx *q = (QCtx *) (intptr_t) ctx_ptr;
    if (!q) return;
    JSContext *ctx = q->ctx;
    const char *cid = call_id ? (*env)->GetStringUTFChars(env, call_id, NULL) : NULL;
    const char *exp = export_name ? (*env)->GetStringUTFChars(env, export_name, NULL) : NULL;
    const char *args = args_json ? (*env)->GetStringUTFChars(env, args_json, NULL) : "[]";
    const char *envs = env_json ? (*env)->GetStringUTFChars(env, env_json, NULL) : "{}";
    const char *mode_s = mode ? (*env)->GetStringUTFChars(env, mode, NULL) : "player";
    const char *method_s = method ? (*env)->GetStringUTFChars(env, method, NULL) : "";
    const char *group_s = group ? (*env)->GetStringUTFChars(env, group, NULL) : "";
    const char *params_s = params_json ? (*env)->GetStringUTFChars(env, params_json, NULL) : "{}";
    if (!cid || !exp) {
        if (cid) (*env)->ReleaseStringUTFChars(env, call_id, cid);
        if (exp) (*env)->ReleaseStringUTFChars(env, export_name, exp);
        return;
    }
    JSValue global = JS_GetGlobalObject(ctx);
    JSValue fn = JS_GetPropertyStr(ctx, global, "__tvInvokeExport");
    if (!JS_IsFunction(ctx, fn)) {
        JS_FreeValue(ctx, fn);
        JS_FreeValue(ctx, global);
        java_on_invocation_settled(q->context_id, cid, 0, "{\"code\":\"plugin-load-error\",\"message\":\"bootstrap invoke missing\"}");
    } else {
        JSValue argv[8];
        int n = 0;
        argv[n++] = JS_NewString(ctx, exp);
        argv[n++] = JS_NewString(ctx, cid);
        argv[n++] = JS_NewString(ctx, args ? args : "[]");
        argv[n++] = JS_NewString(ctx, envs ? envs : "{}");
        argv[n++] = JS_NewString(ctx, mode_s ? mode_s : "player");
        argv[n++] = JS_NewString(ctx, method_s ? method_s : "");
        argv[n++] = JS_NewString(ctx, group_s ? group_s : "");
        argv[n++] = JS_NewString(ctx, params_s ? params_s : "{}");
        JSValue ret = JS_Call(ctx, fn, JS_UNDEFINED, n, argv);
        for (int i = 0; i < n; i++) JS_FreeValue(ctx, argv[i]);
        if (JS_IsException(ret)) {
            char *m = exception_text(ctx);
            QRt *qr = (QRt *) JS_GetRuntimeOpaque(q->rt);
            int timedOut = (qr && qr->deadline_ms > 0 && now_ms() > qr->deadline_ms) ? 1 : 0;
            char *esc = make_result_json(ctx, 0, timedOut ? "execution-timeout" : "plugin-error", m ? m : "export call failed");
            free(m);
            java_on_invocation_settled(q->context_id, cid, 0, esc);
            free(esc);
        } else {
            JS_FreeValue(ctx, ret);
        }
        JS_FreeValue(ctx, fn);
        JS_FreeValue(ctx, global);
        pump_jobs(ctx, 20000);
    }
    set_deadline_local(q->rt, 0);
    (*env)->ReleaseStringUTFChars(env, call_id, cid);
    (*env)->ReleaseStringUTFChars(env, export_name, exp);
    if (args_json) (*env)->ReleaseStringUTFChars(env, args_json, args);
    if (env_json) (*env)->ReleaseStringUTFChars(env, env_json, envs);
    if (mode) (*env)->ReleaseStringUTFChars(env, mode, mode_s);
    if (method) (*env)->ReleaseStringUTFChars(env, method, method_s);
    if (group) (*env)->ReleaseStringUTFChars(env, group, group_s);
    if (params_json) (*env)->ReleaseStringUTFChars(env, params_json, params_s);
}

JNIEXPORT void JNICALL Java_com_android_tvremoteime_quickjs_QuickJsNative_nativeResolveHostCall(
        JNIEnv *env, jclass cls, jlong ctx_ptr, jstring call_id, jboolean ok, jstring payload_json) {
    QCtx *q = (QCtx *) (intptr_t) ctx_ptr;
    if (!q) return;
    const char *cid = call_id ? (*env)->GetStringUTFChars(env, call_id, NULL) : NULL;
    const char *payload = payload_json ? (*env)->GetStringUTFChars(env, payload_json, NULL) : NULL;
    if (!cid) return;
    QCtx *qq = q;
    JSContext *ctx = q->ctx;
    int slot = -1;
    for (int i = 0; i < MAX_PENDING; i++) {
        if (q->pending[i].used && q->pending[i].id && strcmp(q->pending[i].id, cid) == 0) { slot = i; break; }
    }
    set_deadline_local(qq->rt, 2000);
    if (slot >= 0) {
        JSValue resolve_fn = q->pending[slot].resolve_fn;
        JSValue reject_fn = q->pending[slot].reject_fn;
        free(q->pending[slot].id);
        q->pending[slot].id = NULL;
        q->pending[slot].used = 0;
        q->pending[slot].resolve_fn = JS_UNDEFINED;
        q->pending[slot].reject_fn = JS_UNDEFINED;
        if (ok) {
            JSValue val = JS_UNDEFINED;
            if (payload) {
                val = JS_ParseJSON(ctx, payload, strlen(payload), "<host-result>");
                if (JS_IsException(val)) {
                    JS_FreeValue(ctx, JS_GetException(ctx));
                    val = JS_NewString(ctx, payload);
                }
            }
            JSValue r = JS_Call(ctx, resolve_fn, JS_UNDEFINED, 1, &val);
            if (JS_IsException(r)) { JS_FreeValue(ctx, JS_GetException(ctx)); }
            JS_FreeValue(ctx, r);
            JS_FreeValue(ctx, val);
            JS_FreeValue(ctx, reject_fn);
        } else {
            JSValue err = JS_NewError(ctx);
            const char *code = "host-error";
            const char *msg = payload ? payload : "host call failed";
            if (payload) {
                JSValue obj = JS_ParseJSON(ctx, payload, strlen(payload), "<host-error>");
                if (!JS_IsException(obj)) {
                    JSValue cv = JS_GetPropertyStr(ctx, obj, "code");
                    JSValue mv = JS_GetPropertyStr(ctx, obj, "message");
                    const char *cs = JS_ToCString(ctx, cv);
                    const char *ms = JS_ToCString(ctx, mv);
                    if (cs && *cs) code = cs;
                    if (ms && *ms) msg = ms;
                    if (cs || ms) {
                        JS_SetPropertyStr(ctx, err, "code", JS_NewString(ctx, cs ? cs : code));
                        JS_SetPropertyStr(ctx, err, "message", JS_NewString(ctx, ms ? ms : msg));
                    }
                    if (cs) JS_FreeCString(ctx, cs);
                    if (ms) JS_FreeCString(ctx, ms);
                    JS_FreeValue(ctx, cv);
                    JS_FreeValue(ctx, mv);
                    JS_FreeValue(ctx, obj);
                } else {
                    JS_FreeValue(ctx, JS_GetException(ctx));
                }
            }
            JSValue oldCode = JS_GetPropertyStr(ctx, err, "code");
            if (JS_IsUndefined(oldCode)) {
                JS_SetPropertyStr(ctx, err, "code", JS_NewString(ctx, code));
            }
            JS_FreeValue(ctx, oldCode);
            JS_SetPropertyStr(ctx, err, "message", JS_NewString(ctx, msg));
            JSValue r = JS_Call(ctx, reject_fn, JS_UNDEFINED, 1, &err);
            if (JS_IsException(r)) { JS_FreeValue(ctx, JS_GetException(ctx)); }
            JS_FreeValue(ctx, r);
            JS_FreeValue(ctx, err);
            JS_FreeValue(ctx, resolve_fn);
        }
    }
    pump_jobs(ctx, 20000);
    set_deadline_local(qq->rt, 0);
    (*env)->ReleaseStringUTFChars(env, call_id, cid);
    if (payload_json) (*env)->ReleaseStringUTFChars(env, payload_json, payload);
}

JNIEXPORT void JNICALL Java_com_android_tvremoteime_quickjs_QuickJsNative_nativeDeliverEvent(
        JNIEnv *env, jclass cls, jlong ctx_ptr, jstring event_json) {
    QCtx *q = (QCtx *) (intptr_t) ctx_ptr;
    if (!q) return;
    JSContext *ctx = q->ctx;
    const char *js = event_json ? (*env)->GetStringUTFChars(env, event_json, NULL) : "";
    JSValue global = JS_GetGlobalObject(ctx);
    JSValue fn = JS_GetPropertyStr(ctx, global, "__tvHostDeliverEvent");
    if (JS_IsFunction(ctx, fn)) {
        set_deadline_local(q->rt, 3000);
        JSValue arg = JS_NewString(ctx, js ? js : "{}");
        JSValue r = JS_Call(ctx, fn, JS_UNDEFINED, 1, &arg);
        JS_FreeValue(ctx, arg);
        if (JS_IsException(r)) {
            char *m = exception_text(ctx);
            LOGW("event handler failed: %s\n", m);
            free(m);
        }
        JS_FreeValue(ctx, r);
        pump_jobs(ctx, 10000);
        set_deadline_local(q->rt, 0);
    }
    JS_FreeValue(ctx, fn);
    JS_FreeValue(ctx, global);
    if (event_json) (*env)->ReleaseStringUTFChars(env, event_json, js);
}

JNIEXPORT void JNICALL Java_com_android_tvremoteime_quickjs_QuickJsNative_nativeFireTimer(
        JNIEnv *env, jclass cls, jlong ctx_ptr, jlong timer_id) {
    QCtx *q = (QCtx *) (intptr_t) ctx_ptr;
    if (!q) return;
    JSContext *ctx = q->ctx;
    int slot = -1;
    for (int i = 0; i < MAX_TIMERS; i++) {
        if (q->timers[i].used && q->timers[i].id == (int) timer_id) { slot = i; break; }
    }
    if (slot < 0) return;
    JSValue cb = JS_DupValue(ctx, q->timers[slot].cb);
    if (!q->timers[slot].repeat) {
        JS_FreeValue(ctx, q->timers[slot].cb);
        q->timers[slot].used = 0;
        q->timers[slot].cb = JS_UNDEFINED;
    }
    set_deadline_local(q->rt, 3000);
    JSValue r = JS_Call(ctx, cb, JS_UNDEFINED, 0, NULL);
    if (JS_IsException(r)) {
        char *m = exception_text(ctx);
        LOGW("timer callback failed: %s\n", m);
        free(m);
    }
    JS_FreeValue(ctx, r);
    JS_FreeValue(ctx, cb);
    pump_jobs(ctx, 10000);
    set_deadline_local(q->rt, 0);
}
