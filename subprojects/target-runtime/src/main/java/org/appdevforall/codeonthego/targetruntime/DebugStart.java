package org.appdevforall.codeonthego.targetruntime;

/** What a start of the main process does about the debugger: nothing, or attach and wait at the {@link StartGate}. */
final class DebugStart {

	static void run(Ide ide, Attacher attacher) {
		PortAnswer answer = ide.ask();
		// Checked only after an answer, so a normal start pays no PackageManager lookups.
		if (!answer.hasPort() || !ide.isTrusted()) {
			return;
		}
		StartGate.close(answer.code);
		if (attacher.attach(answer.port)) {
			StartGate.hold();
		}
	}

	private DebugStart() {}

	/** A seam so tests need no JVMTI. */
	interface Attacher {
		boolean attach(int port);
	}

	/** CoGo as this start sees it. */
	interface Ide {

		/** See {@link PortQuestion#ask}. */
		PortAnswer ask();

		/** Whether the installed CoGo is the one that built this app: whoever listens on the port can run code here. */
		boolean isTrusted();
	}
}
