// The JavaScript condition of a breakpoint (ADFA-7872), run by the QuickJS that ../sqlite-js vendors. It has the values of one
// statement and nothing else: no SQL, files or network. A library of its own, loaded by the first breakpoint that needs it.
#define _GNU_SOURCE  // pthread_getattr_np
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "quickjs.h"

#define BRIDGE_CLASS "org/appdevforall/sqlitedebugger/engine/JavaScriptBridge"
#define MEMORY_LIMIT (32 * 1024 * 1024)
// Far less than any thread's stack: Android gives a Java thread about 1 MB.
#define STACK_LIMIT (256 * 1024)
// What the rest of a call needs: QuickJS's own C functions, and ART's guard at the end of a Java thread's stack.
#define STACK_MARGIN (64 * 1024)
#define MAX_SAFE_INTEGER 9007199254740991LL

// Returns a function that tells whether the condition f is met. A value the statement does not have ends it: not met.
static const char PRELUDE[] =
    "(() => {\n"
    "const missing = {}, is = Object.is, truth = Boolean, lower = Function.call.bind(''.toLowerCase);\n"
    "const own = Function.call.bind(Object.prototype.hasOwnProperty), index = Function.call.bind(/^[0-9]+$/.test, /^[0-9]+$/);\n"
    "const P = Proxy, get = Reflect.get;\n"
    "return (f, args, names, stored) => {\n"
    "  const byName = { __proto__: null };\n"
    "  for (let i = 0; i < names.length; i++) byName[names[i]] = stored[i];\n"
    "  const values = new P(byName, {\n"
    "    get(t, k) { if (typeof k === 'symbol') return undefined; k = lower(k); if (k in t) return t[k]; throw missing; },\n"
    "    has(t, k) { return typeof k !== 'symbol' && lower(k) in t; },\n"
    "  });\n"
    "  const all = new P(args, {\n"
    "    get(t, k, r) { if (typeof k !== 'symbol' && index(k) && !own(t, k)) throw missing; return get(t, k, r); },\n"
    "  });\n"
    "  try { return truth(f(all, values)); } catch (e) { if (is(e, missing)) return false; throw e; }\n"
    "};\n"
    "})()";

static const char NO_MEMORY[] = "out of memory";

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
// Kept between statements, so a condition can count in globalThis. Both NULL after an error that may have left it broken.
static JSRuntime *g_rt;
static JSContext *g_ctx;
static JSValue g_run;
static int64_t g_deadline_ms;
static bool g_late;
// The evaluation that has g_lock, and the last one that another thread wants to end.
static int64_t g_run_id;
static _Atomic int64_t g_stop_id;

static int64_t now_ms(void) {
	struct timespec t;
	clock_gettime(CLOCK_MONOTONIC, &t);
	return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static int on_interrupt(JSRuntime *rt, void *opaque) {
	(void)rt;
	(void)opaque;
	if (now_ms() < g_deadline_ms && atomic_load(&g_stop_id) != g_run_id) return 0;
	g_late = true;
	return 1;
}

static void close_js(void) {
	if (g_ctx) {
		JS_FreeValue(g_ctx, g_run);
		JS_FreeContext(g_ctx);
	}
	if (g_rt) JS_FreeRuntime(g_rt);
	g_ctx = NULL;
	g_rt = NULL;
}

// How much of this thread's stack scripts may use; 0 if too little is left.
static size_t stack_for_js(void) {
	// For the main thread the system reads a file to tell.
	static __thread uintptr_t lowest;
	if (!lowest) {
		pthread_attr_t attr;
		void *start;
		size_t size;
		if (pthread_getattr_np(pthread_self(), &attr) != 0) return STACK_LIMIT;
		if (pthread_attr_getstack(&attr, &start, &size) == 0) lowest = (uintptr_t)start;
		pthread_attr_destroy(&attr);
		if (!lowest) return STACK_LIMIT;
	}
	uintptr_t here = (uintptr_t)__builtin_frame_address(0);
	if (here < lowest + 2 * STACK_MARGIN) return 0;
	size_t left = here - lowest - STACK_MARGIN;
	return left < STACK_LIMIT ? left : STACK_LIMIT;
}

// Returns NULL, or why no script can run now.
static const char *open_js(void) {
	size_t stack = stack_for_js();
	if (!stack) return "this thread has too little stack left";
	if (g_ctx) {
		// Each statement can come on another thread.
		JS_SetMaxStackSize(g_rt, stack);
		JS_UpdateStackTop(g_rt);
		return NULL;
	}
	g_rt = JS_NewRuntime();
	if (!g_rt) return NO_MEMORY;
	JS_SetMemoryLimit(g_rt, MEMORY_LIMIT);
	JS_SetMaxStackSize(g_rt, stack);
	JS_SetInterruptHandler(g_rt, on_interrupt, NULL);
	g_run = JS_UNDEFINED;
	g_ctx = JS_NewContext(g_rt);
	if (g_ctx) g_run = JS_Eval(g_ctx, PRELUDE, sizeof PRELUDE - 1, "debugger", JS_EVAL_TYPE_GLOBAL);
	if (g_ctx && JS_IsFunction(g_ctx, g_run)) return NULL;
	close_js();
	return NO_MEMORY;
}

// kind, then text in UTF-8. NULL with a Java exception pending if there is no memory.
static jbyteArray answer(JNIEnv *env, char kind, const char *text, size_t len) {
	jbyteArray bytes = (*env)->NewByteArray(env, (jsize)len + 1);
	if (!bytes) return NULL;
	(*env)->SetByteArrayRegion(env, bytes, 0, 1, (const jbyte *)&kind);
	if (len) (*env)->SetByteArrayRegion(env, bytes, 1, (jsize)len, (const jbyte *)text);
	return bytes;
}

static jbyteArray failure(JNIEnv *env) {
	if (g_late) {
		close_js();
		return answer(env, 'T', NULL, 0);
	}
	size_t len = 0;
	JSValue e = JS_GetException(g_ctx);
	const char *text = JS_ToCStringLen(g_ctx, &len, e);
	// Converting it can itself run on.
	jbyteArray bytes = g_late ? answer(env, 'T', NULL, 0) : text ? answer(env, 'E', text, len) : answer(env, 'E', NO_MEMORY, strlen(NO_MEMORY));
	if (text) JS_FreeCString(g_ctx, text);
	JS_FreeValue(g_ctx, e);
	if (!text) close_js();
	return bytes;
}

// The function (args, values) => source, or an exception.
static JSValue compile(JNIEnv *env, jbyteArray source, int flags) {
	static const char before[] = "((args, values) => (", after[] = "\n))";
	size_t n = (size_t)(*env)->GetArrayLength(env, source), at = sizeof before - 1;
	char *text = malloc(at + n + sizeof after);
	if (!text) return JS_ThrowOutOfMemory(g_ctx);
	memcpy(text, before, at);
	(*env)->GetByteArrayRegion(env, source, 0, (jsize)n, (jbyte *)text + at);
	memcpy(text + at + n, after, sizeof after);
	JSValue f = JS_Eval(g_ctx, text, at + n + sizeof after - 1, "condition", JS_EVAL_TYPE_GLOBAL | flags);
	free(text);
	return f;
}

// A Long, Double, String, byte[] or null.
static JSValue to_js(JNIEnv *env, jobject v, jclass long_class, jclass double_class, jclass string_class) {
	if (!v) return JS_NULL;
	if ((*env)->IsInstanceOf(env, v, long_class)) {
		int64_t n = (*env)->CallLongMethod(env, v, (*env)->GetMethodID(env, long_class, "longValue", "()J"));
		return n > MAX_SAFE_INTEGER || n < -MAX_SAFE_INTEGER ? JS_NewBigInt64(g_ctx, n) : JS_NewInt64(g_ctx, n);
	}
	if ((*env)->IsInstanceOf(env, v, double_class))
		return JS_NewFloat64(g_ctx, (*env)->CallDoubleMethod(env, v, (*env)->GetMethodID(env, double_class, "doubleValue", "()D")));
	if ((*env)->IsInstanceOf(env, v, string_class)) {
		const jchar *chars = (*env)->GetStringChars(env, v, NULL);
		if (!chars) return JS_EXCEPTION;
		JSValue s = JS_NewStringUTF16(g_ctx, chars, (size_t)(*env)->GetStringLength(env, v));
		(*env)->ReleaseStringChars(env, v, chars);
		return s;
	}
	jbyte *bytes = (*env)->GetByteArrayElements(env, v, NULL);
	if (!bytes) return JS_EXCEPTION;
	JSValue b = JS_NewUint8ArrayCopy(g_ctx, (const uint8_t *)bytes, (size_t)(*env)->GetArrayLength(env, v));
	(*env)->ReleaseByteArrayElements(env, v, bytes, JNI_ABORT);
	return b;
}

static JSValue array_to_js(JNIEnv *env, jobjectArray from) {
	jclass l = (*env)->FindClass(env, "java/lang/Long"), d = (*env)->FindClass(env, "java/lang/Double");
	jclass s = (*env)->FindClass(env, "java/lang/String");
	JSValue to = JS_NewArray(g_ctx);
	jsize n = (*env)->GetArrayLength(env, from);
	for (jsize i = 0; i < n && !JS_IsException(to); i++) {
		jobject v = (*env)->GetObjectArrayElement(env, from, i);
		JSValue element = to_js(env, v, l, d, s);
		(*env)->DeleteLocalRef(env, v);
		if (JS_IsException(element) || JS_DefinePropertyValueUint32(g_ctx, to, (uint32_t)i, element, JS_PROP_C_W_E) < 0) {
			JS_FreeValue(g_ctx, to);
			to = JS_EXCEPTION;
		}
	}
	(*env)->DeleteLocalRef(env, l);
	(*env)->DeleteLocalRef(env, d);
	(*env)->DeleteLocalRef(env, s);
	return to;
}

static jbyteArray bridge_check(JNIEnv *env, jclass cls, jbyteArray source) {
	(void)cls;
	jbyteArray result;
	pthread_mutex_lock(&g_lock);
	g_late = false;
	g_deadline_ms = now_ms() + 5000;
	g_run_id = -1;
	const char *why = open_js();
	if (why) {
		result = answer(env, 'E', why, strlen(why));
	} else {
		JSValue f = compile(env, source, JS_EVAL_FLAG_COMPILE_ONLY);
		result = JS_IsException(f) ? failure(env) : answer(env, '1', NULL, 0);
		if (g_ctx) JS_FreeValue(g_ctx, f);
	}
	pthread_mutex_unlock(&g_lock);
	return result;
}

static jbyteArray bridge_evaluate(JNIEnv *env, jclass cls, jbyteArray source, jobjectArray args, jobjectArray names,
                                   jobjectArray stored, jint limit_ms, jlong run) {
	(void)cls;
	jbyteArray result;
	pthread_mutex_lock(&g_lock);
	g_late = false;
	g_deadline_ms = limit_ms ? now_ms() + limit_ms : INT64_MAX;
	g_run_id = run;
	const char *why = open_js();
	if (why) {
		// It can be stopped while QuickJS starts.
		result = g_late ? answer(env, 'T', NULL, 0) : answer(env, 'E', why, strlen(why));
		pthread_mutex_unlock(&g_lock);
		return result;
	}
	JSValue met = JS_EXCEPTION, in[4] = {JS_UNDEFINED, JS_UNDEFINED, JS_UNDEFINED, JS_UNDEFINED};
	in[0] = compile(env, source, 0);
	if (!JS_IsException(in[0])) in[1] = array_to_js(env, args);
	if (!JS_IsException(in[0]) && !JS_IsException(in[1])) in[2] = array_to_js(env, names);
	if (!JS_IsException(in[0]) && !JS_IsException(in[1]) && !JS_IsException(in[2])) in[3] = array_to_js(env, stored);
	bool ready = true;
	for (int i = 0; i < 4; i++) ready = ready && !JS_IsException(in[i]);
	if (ready) met = JS_Call(g_ctx, g_run, JS_UNDEFINED, 4, in);
	// Before failure(), which can close g_ctx.
	for (int i = 0; i < 4; i++) JS_FreeValue(g_ctx, in[i]);
	if ((*env)->ExceptionCheck(env)) {
		close_js();
		result = NULL;
	} else {
		result = JS_IsException(met) ? failure(env) : answer(env, JS_ToBool(g_ctx, met) ? '1' : '0', NULL, 0);
	}
	pthread_mutex_unlock(&g_lock);
	return result;
}

static void bridge_stop(JNIEnv *env, jclass cls, jlong run) {
	(void)env;
	(void)cls;
	atomic_store(&g_stop_id, run);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
	(void)reserved;
	static const JNINativeMethod methods[] = {
	    {"check", "([B)[B", (void *)bridge_check},
	    {"evaluate", "([B[Ljava/lang/Object;[Ljava/lang/Object;[Ljava/lang/Object;IJ)[B", (void *)bridge_evaluate},
	    {"stop", "(J)V", (void *)bridge_stop},
	};
	JNIEnv *env;
	if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
	jclass bridge = (*env)->FindClass(env, BRIDGE_CLASS);
	if (!bridge || (*env)->RegisterNatives(env, bridge, methods, sizeof methods / sizeof methods[0]) != JNI_OK) return JNI_ERR;
	return JNI_VERSION_1_6;
}
