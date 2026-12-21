package org.appdevforall.codeonthego.targetruntime;

import android.content.pm.ApplicationInfo;

/**
 * Operations that attach a debugger to the process or end it are for debuggable apps only. The plugin adds the runtime to debuggable variants alone; this check still holds if a build override ships it in an app that is not debuggable.
 */
final class DebugGate {

	static boolean isDebuggable(int applicationFlags) {
		return (applicationFlags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
	}

	/**
	 * @throws SecurityException
	 *             when the app is not debuggable
	 */
	static void require(int applicationFlags, String op) {
		if (!isDebuggable(applicationFlags)) {
			throw new SecurityException(op + " is only available in a debuggable app");
		}
	}

	private DebugGate() {}
}
