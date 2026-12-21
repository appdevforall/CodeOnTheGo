package org.appdevforall.codeonthego.targetruntime;

import android.os.Bundle;
import android.os.Process;
import java.io.File;

/**
 * The methods {@link TargetRuntimeInstaller#call} serves to CoGo. Kept apart from the provider so tests can give it a fake caller identity.
 *
 * Every refusal throws SecurityException, never returns null: a null reply also means a process that died mid-call (ADFA-7719 P0-b), and CoGo must be able to tell the two apart.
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
	private final File dataDir;

	private final String mainProcess;
	private final boolean eligible;
	private final Runnable exit;

	/**
	 * @param eligible
	 *            whether this build may be controlled at all (debuggable, not CoGo)
	 * @param exit
	 *            ends the process; injected so tests survive exitProcess
	 */
	ProviderCalls(CallerCheck callers, boolean eligible, File dataDir, String mainProcess, Runnable exit) {
		this.callers = callers;
		this.eligible = eligible;
		this.dataDir = dataDir;
		this.mainProcess = mainProcess;
		this.exit = exit;
	}

	Bundle call(int callingUid, String method, String arg) {
		if (!eligible) {
			throw new SecurityException("This build does not accept control calls");
		}
		callers.enforce(callingUid, String.valueOf(method));
		if (TargetRuntimeInstaller.METHOD_ARM_JDWP.equals(method)) {
			Bundle reply = new Bundle();
			reply.putBoolean(TargetRuntimeInstaller.KEY_ARMED, JdwpMarker.arm(dataDir, parsePort(arg), mainProcess));
			return reply;
		}
		if (TargetRuntimeInstaller.METHOD_EXIT_PROCESS.equals(method)) {
			RuntimeLog.i("CoGo asked this process to exit");
			exit.run();
			// Reached only when exit did not end the process (tests).
			return new Bundle();
		}
		if (TargetRuntimeInstaller.METHOD_PING.equals(method)) {
			Bundle reply = new Bundle();
			reply.putInt(TargetRuntimeInstaller.KEY_PID, Process.myPid());
			return reply;
		}
		throw new SecurityException("Unknown method " + method);
	}
}
