package org.appdevforall.sqlitedebugger.engine;

/**
 * Ends a function of the app's that a breakpoint's condition called and that does not return (ADFA-7872). Code on the Go's Gradle plugin (LoopCheckWriter) makes the app's loops and methods call {@link #check}, by name, so a function ends only where the app's own code could throw. Java, because the plugin's tests compile it.
 */
public final class LoopChecks {
	private static final String DEBUGGER = "org.appdevforall.sqlitedebugger.";

	/**
	 * The first round is one error, and a pause lets the function's finally blocks use loops. In each later round every check throws, or a loop that catches the error of a loop inside it would go on forever.
	 */
	private static final long PAUSE_NS = 100_000_000;
	private static final long ROUND_NS = 20_000_000;

	/** Null almost always: it is read at every turn of every loop. */
	private static volatile Stop[] stops;

	/** Called by the app's code. */
	public static void check() {
		if (stops != null)
			throwIfStopped();
	}

	static synchronized void clear(Thread thread) {
		Stop[] old = stops;
		if (find(old, thread) == null)
			return;
		if (old.length == 1) {
			stops = null;
			return;
		}
		Stop[] left = new Stop[old.length - 1];
		int n = 0;
		for (Stop s : old) {
			if (s.thread != thread)
				left[n++] = s;
		}
		stops = left;
	}

	/** The thread's next check throws, and later ones too, until {@link #clear}. */
	static synchronized void stop(Thread thread) {
		Stop[] old = stops;
		if (find(old, thread) != null)
			return;
		int n = old == null ? 0 : old.length;
		Stop[] all = new Stop[n + 1];
		if (n > 0)
			System.arraycopy(old, 0, all, 0, n);
		all[n] = new Stop(thread);
		stops = all;
	}

	private static Stop find(Stop[] all, Thread thread) {
		if (all == null)
			return null;
		for (Stop s : all) {
			if (s.thread == thread)
				return s;
		}
		return null;
	}

	/** An error that leaves a static initializer makes its class unusable until the app restarts. */
	private static boolean inInitializer(StackTraceElement[] trace) {
		for (StackTraceElement frame : trace) {
			if (frame.getMethodName().equals("<clinit>"))
				return true;
			String name = frame.getClassName();
			// What is below called the condition.
			if (name.startsWith(DEBUGGER) && !name.equals(LoopChecks.class.getName()))
				return false;
		}
		return false;
	}

	private static void throwIfStopped() {
		Stop stop = find(stops, Thread.currentThread());
		if (stop == null)
			return;
		long now = System.nanoTime();
		long since = now - stop.began;
		if (stop.rounds == 0 || since >= ROUND_NS + PAUSE_NS) {
			stop.rounds++;
			stop.began = now;
		} else if (stop.rounds == 1 || since >= ROUND_NS) {
			return;
		}
		StoppedError error = new StoppedError();
		if (!inInitializer(error.getStackTrace()))
			throw error;
	}

	private LoopChecks() {}

	/** What it throws. An Error, as fewer functions catch one. */
	public static final class StoppedError extends Error {
		private StoppedError() {
			super("The database debugger stopped this function: the condition of an SQL breakpoint had called it, and took too long or was turned off.");
		}
	}

	private static final class Stop {
		/** When the last round of errors began, in System.nanoTime(). Used on that thread only. */
		long began;
		int rounds;
		final Thread thread;

		Stop(Thread thread) {
			this.thread = thread;
		}
	}
}
