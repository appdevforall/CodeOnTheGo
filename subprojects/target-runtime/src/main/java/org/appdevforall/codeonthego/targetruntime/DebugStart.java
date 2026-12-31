package org.appdevforall.codeonthego.targetruntime;

/** What a start of the main process does about the debugger: nothing, or attach and wait at the {@link StartGate}. */
final class DebugStart {

	static void run(Ide ide, Attacher attacher) {
		int port = ide.askPort();
		// Checked only after an answer, so a normal start pays no PackageManager lookups.
		if (!isValidPort(port) || !ide.isTrusted()) {
			return;
		}
		StartGate.close();
		if (attacher.attach(port)) {
			StartGate.hold();
		}
	}

	private static boolean isValidPort(int port) {
		return port > 0 && port <= 65535;
	}

	private DebugStart() {}

	/** A seam so tests need no JVMTI. */
	interface Attacher {
		boolean attach(int port);
	}

	/** CoGo as this start sees it. */
	interface Ide {

		/** The debugger's port, or {@link PortQuestion#NO_PORT} when CoGo is not waiting for this app. */
		int askPort();

		/** Whether the installed CoGo is the one that built this app: whoever listens on the port can run code here. */
		boolean isTrusted();
	}
}
