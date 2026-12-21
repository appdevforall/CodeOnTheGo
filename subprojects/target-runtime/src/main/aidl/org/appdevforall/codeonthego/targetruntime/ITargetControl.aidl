package org.appdevforall.codeonthego.targetruntime;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;

/**
 * The user's app side of the control channel (ADFA-7720). CoGo calls it to debug and profile the
 * app without Shizuku. Every call is checked in the app: the calling uid must own CoGo's package.
 *
 * Versioning: CoGo and an installed app can carry different revisions of this interface, because
 * the runtime AAR is baked into the app at build time. Only ever APPEND methods at the end, and
 * raise INTERFACE_VERSION when the meaning of an existing method changes. CoGo takes the app's
 * version from the connect call and refuses an app whose version it does not know.
 */
interface ITargetControl {

	/** The revision of this interface the runtime was built with. */
	const int INTERFACE_VERSION = 1;

	/** Returns {@link #INTERFACE_VERSION} as compiled into the app. */
	int interfaceVersion();

	/**
	 * The app process: "pid" (int), "uid" (int), "packageName" (String), "processName" (String),
	 * "debuggable" (boolean), "profileableByShell" (boolean).
	 */
	Bundle getProcessInfo();

	/**
	 * Arms the debugger for the next start of this app's main process: writes the one-shot marker
	 * the app's wrap.sh reads (port and arm time). Returns false when the port is out of range or
	 * the marker could not be written.
	 */
	boolean armJdwp(int port);

	/** Ends this process. CoGo waits for the binder to die before starting the app again. */
	oneway void exitProcess();

	/**
	 * Writes an hprof heap dump of this process into {@code dumpFd}, then closes it. Throws when
	 * the dump fails. Blocks until the dump is written.
	 */
	void dumpHeap(in ParcelFileDescriptor dumpFd);

	/** The contents of /proc/self/stat, for CPU usage. */
	String cpuStat();
}
