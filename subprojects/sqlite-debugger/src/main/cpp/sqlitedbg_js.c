// The JavaScript condition of a breakpoint (ADFA-7872), run by the QuickJS that ../sqlite-js vendors. What it can use besides
// the values of one statement comes from JavaScriptHost. A library of its own, loaded by the first breakpoint that needs it.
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
#define HOST_CLASS "org/appdevforall/sqlitedebugger/engine/JavaScriptHost"
#define MEMORY_LIMIT (32 * 1024 * 1024)
// Far less than any thread's stack: Android gives a Java thread about 1 MB.
#define STACK_LIMIT (256 * 1024)
// What the rest of a call needs: QuickJS's own C functions, and ART's guard at the end of a Java thread's stack.
#define STACK_MARGIN (64 * 1024)
// The same for a call of JavaScriptHost, which can run SQL and the app's functions.
#define HOST_STACK (192 * 1024)
#define MAX_SAFE_INTEGER 9007199254740991LL

// Takes a function that calls JavaScriptHost, and returns one that tells whether the condition f is met. A value the statement does not have ends it: not met.
static const char PRELUDE[] =
    "host => {\n"
    "const missing = {}, is = Object.is, truth = Boolean, lower = Function.call.bind(''.toLowerCase);\n"
    "const own = Function.call.bind(Object.prototype.hasOwnProperty), index = Function.call.bind(/^[0-9]+$/.test, /^[0-9]+$/);\n"
    "const P = Proxy, get = Reflect.get;\n"
    "const Obj = Object, Arr = Array, Err = Error, Str = String, json = JSON.stringify, U8 = Uint8Array, Pr = Promise;\n"
    "const statement = {};\n"
    "const getter = (k, get) => Obj.defineProperty(statement, k, { get, enumerable: true });\n"
    "for (const k of ['sql', 'database', 'thread', 'mainThread']) getter(k, () => host('statement', k));\n"
    "getter('tables', () => host('statement', 'tables').map(t => ({ verb: t[0], table: t[1], column: t[2] })));\n"
    "getter('transaction', () => { const t = host('statement', 'transaction'); return { open: t[0], writes: t[1] }; });\n"
    "const stack = () => host('stack').map(f => ({ class: f[0], method: f[1], file: f[2], line: f[3] }));\n"
    "const db = { query(sql, ...values) {\n"
    "  const r = host('query', sql, ...values), names = r[0];\n"
    "  return r[1].map(v => { const row = {}; for (let i = 0; i < names.length; i++) row[names[i]] = v[i]; return row; });\n"
    "} };\n"
    "const show = v => { if (typeof v === 'object' && v) try { return json(v); } catch (e) {} return Str(v); };\n"
    "const log = (...v) => { host('log', v.map(show).join(' ')); return true; };\n"
    "const data = v => typeof v === 'string' || v instanceof U8 ? v : show(v);\n"
    "const file = {\n"
    "  read: p => host('file.read', p), readBytes: p => host('file.readBytes', p),\n"
    "  write: (p, v) => host('file.write', p, data(v)), append: (p, v) => host('file.append', p, data(v)),\n"
    "  exists: p => host('file.exists', p), list: p => host('file.list', p),\n"
    "};\n"
    "const send = (method, url, body, o) => {\n"
    "  const type = typeof body === 'string' ? 'text/plain; charset=utf-8' : body instanceof U8 ? 'application/octet-stream' : 'application/json';\n"
    "  const headers = Obj.entries({ ...(body === undefined ? {} : { 'Content-Type': type }), ...(o && o.headers) }).flat();\n"
    "  const r = host('http', method, url, body === undefined ? null : data(body), (o && o.timeoutMs) || 0, ...headers), h = {};\n"
    "  for (let i = 0; i < r[1].length; i += 2) h[r[1][i]] = r[1][i + 1];\n"
    "  return { status: r[0], headers: h, text: r[2] };\n"
    "};\n"
    "const http = { get: (url, o) => send('GET', url, undefined, o), post: (url, body, o) => send('POST', url, body, o) };\n"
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
    "  try {\n"
    "    const met = f(all, values, statement, stack, db, log, file, http);\n"
    "    if (met instanceof Pr) throw new Err('it gives a Promise, which would count as true: use no async function');\n"
    "    return truth(met);\n"
    "  } catch (e) { if (is(e, missing)) return false; throw e; }\n"
    "};\n"
    "}";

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
// Of the evaluation that has g_lock.
static JNIEnv *g_env;
static jobject g_host;
// Set by JNI_OnLoad.
static jclass g_bridge, g_object, g_objects, g_long, g_double, g_string, g_boolean;
static jmethodID g_call, g_long_value, g_double_value, g_boolean_value, g_new_long, g_new_double, g_new_boolean;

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

// How much of this thread's stack is left.
static size_t stack_left(void) {
	// For the main thread the system reads a file to tell.
	static __thread uintptr_t lowest;
	if (!lowest) {
		pthread_attr_t attr;
		void *start;
		size_t size;
		if (pthread_getattr_np(pthread_self(), &attr) != 0) return STACK_LIMIT + STACK_MARGIN;
		if (pthread_attr_getstack(&attr, &start, &size) == 0) lowest = (uintptr_t)start;
		pthread_attr_destroy(&attr);
		if (!lowest) return STACK_LIMIT + STACK_MARGIN;
	}
	uintptr_t here = (uintptr_t)__builtin_frame_address(0);
	return here > lowest ? here - lowest : 0;
}

// How much of it scripts may use; 0 if too little is left.
static size_t stack_for_js(void) {
	size_t left = stack_left();
	if (left < 2 * STACK_MARGIN) return 0;
	left -= STACK_MARGIN;
	return left < STACK_LIMIT ? left : STACK_LIMIT;
}

static JSValue host(JSContext *ctx, JSValueConst this_val, int argc, JSValueConst *argv);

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
	if (g_ctx) {
		JSValue prelude = JS_Eval(g_ctx, PRELUDE, sizeof PRELUDE - 1, "debugger", JS_EVAL_TYPE_GLOBAL);
		JSValue call = JS_NewCFunction(g_ctx, host, "host", 1);
		if (!JS_IsException(prelude) && !JS_IsException(call)) g_run = JS_Call(g_ctx, prelude, JS_UNDEFINED, 1, &call);
		JS_FreeValue(g_ctx, call);
		JS_FreeValue(g_ctx, prelude);
	}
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

// The function (args, values, ...) => source, or an exception.
static JSValue compile(JNIEnv *env, jbyteArray source, int flags) {
	static const char before[] = "((args, values, statement, stack, db, log, file, http) => (", after[] = "\n))";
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

static JSValue array_to_js(JNIEnv *env, jobjectArray from);

// A Long, Double, String, Boolean, byte[], null, or an array of them.
static JSValue to_js(JNIEnv *env, jobject v) {
	if (!v) return JS_NULL;
	if ((*env)->IsInstanceOf(env, v, g_long)) {
		int64_t n = (*env)->CallLongMethod(env, v, g_long_value);
		return n > MAX_SAFE_INTEGER || n < -MAX_SAFE_INTEGER ? JS_NewBigInt64(g_ctx, n) : JS_NewInt64(g_ctx, n);
	}
	if ((*env)->IsInstanceOf(env, v, g_double)) return JS_NewFloat64(g_ctx, (*env)->CallDoubleMethod(env, v, g_double_value));
	if ((*env)->IsInstanceOf(env, v, g_boolean)) return JS_NewBool(g_ctx, (*env)->CallBooleanMethod(env, v, g_boolean_value));
	if ((*env)->IsInstanceOf(env, v, g_objects)) return array_to_js(env, v);
	if ((*env)->IsInstanceOf(env, v, g_string)) {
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
	JSValue to = JS_NewArray(g_ctx);
	jsize n = (*env)->GetArrayLength(env, from);
	for (jsize i = 0; i < n && !JS_IsException(to); i++) {
		jobject v = (*env)->GetObjectArrayElement(env, from, i);
		JSValue element = to_js(env, v);
		(*env)->DeleteLocalRef(env, v);
		if (JS_IsException(element) || JS_DefinePropertyValueUint32(g_ctx, to, (uint32_t)i, element, JS_PROP_C_W_E) < 0) {
			JS_FreeValue(g_ctx, to);
			to = JS_EXCEPTION;
		}
	}
	return to;
}

// The reverse of to_js, where anything else becomes a text. NULL for null, and with a Java or JavaScript exception pending.
static jobject from_js(JNIEnv *env, JSValueConst v) {
	int64_t n;
	double d;
	if (JS_IsNull(v) || JS_IsUndefined(v)) return NULL;
	if (JS_IsBool(v)) return (*env)->NewObject(env, g_boolean, g_new_boolean, (jboolean)JS_ToBool(g_ctx, v));
	if (JS_IsNumber(v) && JS_ToFloat64(g_ctx, &d, v) == 0) {
		bool whole = d >= -(double)MAX_SAFE_INTEGER && d <= (double)MAX_SAFE_INTEGER && d == (double)(int64_t)d;
		return whole ? (*env)->NewObject(env, g_long, g_new_long, (jlong)d) : (*env)->NewObject(env, g_double, g_new_double, d);
	}
	if (JS_IsBigInt(v)) return JS_ToBigInt64(g_ctx, &n, v) == 0 ? (*env)->NewObject(env, g_long, g_new_long, (jlong)n) : NULL;
	if (JS_GetTypedArrayType(v) == JS_TYPED_ARRAY_UINT8) {
		size_t size = 0;
		const uint8_t *from = JS_GetUint8Array(g_ctx, &size, v);
		jbyteArray to = from || !size ? (*env)->NewByteArray(env, (jsize)size) : NULL;
		if (to && size) (*env)->SetByteArrayRegion(env, to, 0, (jsize)size, (const jbyte *)from);
		return to;
	}
	size_t len = 0;
	const uint16_t *chars = JS_ToCStringLenUTF16(g_ctx, &len, v);
	if (!chars) return NULL;
	jobject s = (*env)->NewString(env, chars, (jsize)len);
	JS_FreeCStringUTF16(g_ctx, chars);
	return s;
}

static JSValue throw_text(JSValue message) {
	if (JS_IsException(message)) return message;
	JSValue error = JS_NewError(g_ctx);
	if (JS_IsException(error)) {
		JS_FreeValue(g_ctx, message);
		return error;
	}
	JS_DefinePropertyValueStr(g_ctx, error, "message", message, JS_PROP_C_W_E);
	return JS_Throw(g_ctx, error);
}

// Calls JavaScriptBridge.call(host, name, the other arguments), which answers {an error's message or null, the value}.
static JSValue host(JSContext *ctx, JSValueConst this_val, int argc, JSValueConst *argv) {
	(void)this_val;
	JNIEnv *env = g_env;
	if (!g_host) return JS_ThrowPlainError(ctx, "no statement");
	// A script can find this function through Error.prepareStackTrace.
	if (argc < 1) return JS_ThrowTypeError(ctx, "no function");
	if (stack_left() < HOST_STACK) return JS_ThrowRangeError(ctx, "this thread has too little stack left");
	if ((*env)->PushLocalFrame(env, 16) != 0) {
		(*env)->ExceptionClear(env);
		return JS_ThrowOutOfMemory(ctx);
	}
	JSValue value = JS_UNDEFINED;
	jobjectArray args = (*env)->NewObjectArray(env, argc - 1, g_object, NULL);
	jobject name = args ? from_js(env, argv[0]) : NULL;
	for (int i = 1; name && i < argc; i++) {
		jobject arg = from_js(env, argv[i]);
		if ((*env)->ExceptionCheck(env)) break;
		if (!arg && JS_HasException(ctx)) {
			value = JS_EXCEPTION;
			break;
		}
		(*env)->SetObjectArrayElement(env, args, i - 1, arg);
		(*env)->DeleteLocalRef(env, arg);
	}
	if (!JS_IsException(value) && !(*env)->ExceptionCheck(env)) {
		jobjectArray got = (*env)->CallStaticObjectMethod(env, g_bridge, g_call, g_host, name, args);
		if (got) {
			jobject message = (*env)->GetObjectArrayElement(env, got, 0);
			value = message ? throw_text(to_js(env, message)) : to_js(env, (*env)->GetObjectArrayElement(env, got, 1));
		}
	}
	if ((*env)->ExceptionCheck(env)) {
		// No memory: call() throws nothing.
		(*env)->ExceptionClear(env);
		JS_FreeValue(ctx, value);
		value = JS_ThrowOutOfMemory(ctx);
	}
	(*env)->PopLocalFrame(env, NULL);
	// The call was stopped as the script would be, and the script must not catch that.
	if (on_interrupt(g_rt, NULL)) {
		JS_FreeValue(ctx, value);
		JS_FreeValue(ctx, JS_GetException(ctx));
		JS_ThrowInternalError(ctx, "interrupted");
		JSValue e = JS_GetException(ctx);
		JS_SetUncatchableError(ctx, e);
		return JS_Throw(ctx, e);
	}
	return value;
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
                                   jobjectArray stored, jobject script_host, jint limit_ms, jlong run) {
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
	g_env = env;
	g_host = script_host;
	if (ready) met = JS_Call(g_ctx, g_run, JS_UNDEFINED, 4, in);
	// Before failure(), which can close g_ctx.
	for (int i = 0; i < 4; i++) JS_FreeValue(g_ctx, in[i]);
	if ((*env)->ExceptionCheck(env)) {
		close_js();
		result = NULL;
	} else {
		result = JS_IsException(met) ? failure(env) : answer(env, JS_ToBool(g_ctx, met) ? '1' : '0', NULL, 0);
	}
	g_host = NULL;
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
	    {"evaluate", "([B[Ljava/lang/Object;[Ljava/lang/Object;[Ljava/lang/Object;L" HOST_CLASS ";IJ)[B", (void *)bridge_evaluate},
	    {"stop", "(J)V", (void *)bridge_stop},
	};
	JNIEnv *env;
	if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
	const struct {
		jclass *to;
		const char *name;
	} classes[] = {
	    {&g_bridge, BRIDGE_CLASS},       {&g_object, "java/lang/Object"}, {&g_objects, "[Ljava/lang/Object;"}, {&g_long, "java/lang/Long"},
	    {&g_double, "java/lang/Double"}, {&g_string, "java/lang/String"}, {&g_boolean, "java/lang/Boolean"},
	};
	for (size_t i = 0; i < sizeof classes / sizeof classes[0]; i++) {
		jclass found = (*env)->FindClass(env, classes[i].name);
		if (!found || !(*classes[i].to = (*env)->NewGlobalRef(env, found))) return JNI_ERR;
	}
	g_call = (*env)->GetStaticMethodID(env, g_bridge, "call", "(L" HOST_CLASS ";Ljava/lang/String;[Ljava/lang/Object;)[Ljava/lang/Object;");
	if (!g_call) return JNI_ERR;
	g_long_value = (*env)->GetMethodID(env, g_long, "longValue", "()J");
	g_double_value = (*env)->GetMethodID(env, g_double, "doubleValue", "()D");
	g_boolean_value = (*env)->GetMethodID(env, g_boolean, "booleanValue", "()Z");
	g_new_long = (*env)->GetMethodID(env, g_long, "<init>", "(J)V");
	g_new_double = (*env)->GetMethodID(env, g_double, "<init>", "(D)V");
	g_new_boolean = (*env)->GetMethodID(env, g_boolean, "<init>", "(Z)V");
	if ((*env)->RegisterNatives(env, g_bridge, methods, sizeof methods / sizeof methods[0]) != JNI_OK) return JNI_ERR;
	return JNI_VERSION_1_6;
}
