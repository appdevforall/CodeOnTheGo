package org.appdevforall.codeonthego.targetruntime;

import java.io.File;

/** What a start of the main process does about the debugger: nothing, or attach and wait at the {@link StartGate}. */
final class DebugStart {

	static void run(File dataDir, int applicationFlags, long nowMillis, Attacher attacher) {
		int port = JdwpMarker.consume(dataDir, nowMillis);
		if (port == JdwpMarker.NONE || !DebugGate.isDebuggable(applicationFlags)) {
			return;
		}
		StartGate.close();
		if (attacher.attach(port)) {
			StartGate.hold();
		}
	}

	private DebugStart() {}

	/** A seam so tests need no JVMTI. */
	interface Attacher {
		boolean attach(int port);
	}
}
