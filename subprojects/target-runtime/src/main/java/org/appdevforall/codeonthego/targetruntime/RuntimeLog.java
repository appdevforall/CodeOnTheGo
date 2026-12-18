package org.appdevforall.codeonthego.targetruntime;

import android.util.Log;

/**
 * The runtime's only logging entry point, under one tag.
 *
 * Calls android.util.Log directly: this AAR ships into user apps and must not carry a logging dependency. Every call is guarded because android.util.Log is an unmocked stub in JVM unit tests and throws there.
 */
final class RuntimeLog {

	static final String TAG = "CoGo-TargetRuntime";

	static void i(String message) {
		try {
			Log.i(TAG, message);
		} catch (Throwable ignored) {
			// Logging must never alter behavior.
		}
	}

	static void w(String message, Throwable error) {
		try {
			Log.w(TAG, message, error);
		} catch (Throwable ignored) {
			// Logging must never alter behavior.
		}
	}

	private RuntimeLog() {
	}
}
