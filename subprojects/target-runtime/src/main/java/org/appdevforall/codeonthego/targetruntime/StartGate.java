package org.appdevforall.codeonthego.targetruntime;

/**
 * Holds the main thread after the attach, so CoGo can set its breakpoints before {@code Application.onCreate} and the first activity run. CoGo releases it by setting {@link #released} over JDI ({@code ClassType.setValue}), which needs no suspended thread. The attach cannot wait by itself: libjdwp refuses {@code suspend=y} on a live process (ADFA-7162).
 */
public final class StartGate {

	/** The longest the app waits for a release: Android's start-up timers run meanwhile. */
	static final long CAP_MS = 5000;

	private static final long POLL_MS = 50;

	/** Contract with CoGo, which finds this class and field by name and sets it. */
	public static volatile boolean released;

	/** Contract with CoGo, which reads it after the attach: the code that came with the port. CoGo lets go of a process that has another one, because any app can connect to the port (ADFA-7720). */
	public static volatile long code;

	/** Closes the gate. Called before the attach, which also loads the class CoGo looks for. */
	static void close(long startCode) {
		code = startCode;
		released = false;
	}

	/** Waits until {@link #released} or {@link #CAP_MS}. */
	static void hold() {
		long start = System.nanoTime();
		while (!released && System.nanoTime() - start < CAP_MS * 1_000_000) {
			try {
				Thread.sleep(POLL_MS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
		}
		RuntimeLog.i(released ? "The debugger released the app" : "No release from the debugger; starting anyway");
	}

	private StartGate() {}
}
