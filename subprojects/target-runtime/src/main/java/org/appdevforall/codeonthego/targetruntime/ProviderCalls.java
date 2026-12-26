package org.appdevforall.codeonthego.targetruntime;

import android.os.Bundle;
import java.io.File;

/**
 * The methods {@link TargetRuntimeInstaller#call} serves to CoGo. Kept apart from the provider so tests can give it a fake caller identity.
 *
 * Every refusal throws SecurityException, never returns null: a null reply also means a process that died mid-call, and CoGo must be able to tell the two apart.
 */
final class ProviderCalls {

	/** The port in {@code arg}, or -1, which {@link JdwpMarker} refuses, when it is not a number. */
	static int parsePort(String arg) {
		if (arg == null) {
			return -1;
		}
		try {
			return Integer.parseInt(arg.trim());
		} catch (NumberFormatException e) {
			return -1;
		}
	}

	private final CallerCheck callers;
	private final int applicationFlags;
	private final File dataDir;
	private final Runnable exit;

	/**
	 * @param exit
	 *            ends the process; injected so tests survive exitProcess
	 */
	ProviderCalls(CallerCheck callers, int applicationFlags, File dataDir, Runnable exit) {
		this.callers = callers;
		this.applicationFlags = applicationFlags;
		this.dataDir = dataDir;
		this.exit = exit;
	}

	Bundle call(int callingUid, String method, String arg) {
		callers.enforce(callingUid, String.valueOf(method));
		DebugGate.require(applicationFlags, String.valueOf(method));
		if (TargetRuntimeInstaller.METHOD_ARM_JDWP.equals(method)) {
			Bundle reply = new Bundle();
			reply.putBoolean(TargetRuntimeInstaller.KEY_ARMED, JdwpMarker.write(dataDir, parsePort(arg), System.currentTimeMillis()));
			return reply;
		}
		if (TargetRuntimeInstaller.METHOD_EXIT_PROCESS.equals(method)) {
			RuntimeLog.i("CoGo asked this process to exit");
			exit.run();
			// Reached only when exit did not end the process (tests).
			return new Bundle();
		}
		throw new SecurityException("Unknown method " + method);
	}
}
