package org.appdevforall.codeonthego.targetruntime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Keeps a crash in the hidden start from reaching the user (ADFA-7162). CoGo's arm call starts an app that is not running, in the background, so its {@code Application.onCreate} runs there. An app that starts a foreground service in it can crash there, though not when the user opens it: Android 12 and later can refuse such a start from the background. The crashed thread waits here instead, while CoGo arms the app on a binder thread and ends the process. The start after that is a normal one, and shows a crash that is the app's own.
 *
 * A crash in another provider of the app is not held: Android lets CoGo's call in only once all of them were created.
 *
 * Only CoGo's call tells the two starts apart: Android's own record of why it started a process (ApplicationStartInfo) does not have the current one yet.
 */
final class HiddenStartCrash implements Thread.UncaughtExceptionHandler {

	/** How long after the start a crash is held at most, for CoGo to end the process. */
	static final long HOLD_MS = 5000;

	/** How long a crash waits for CoGo's call. Every crash in the first {@link #HOLD_MS} of a normal start is reported this much later. */
	static final long CALL_WAIT_MS = 500;

	static void install(CountDownLatch called) {
		Thread.setDefaultUncaughtExceptionHandler(new HiddenStartCrash(Thread.getDefaultUncaughtExceptionHandler(), called, HOLD_MS, CALL_WAIT_MS));
	}

	private final Thread.UncaughtExceptionHandler next;
	private final CountDownLatch called;
	private final long holdMillis;
	private final long callWaitMillis;
	private final long installedAt = System.nanoTime();

	/**
	 * @param called
	 *            opens at the first call that CoGo itself made
	 */
	HiddenStartCrash(Thread.UncaughtExceptionHandler next, CountDownLatch called, long holdMillis, long callWaitMillis) {
		this.next = next;
		this.called = called;
		this.holdMillis = holdMillis;
		this.callWaitMillis = callWaitMillis;
	}

	@Override
	public void uncaughtException(Thread thread, Throwable error) {
		try {
			if (millisLeft() > 0 && called.await(callWaitMillis, TimeUnit.MILLISECONDS)) {
				RuntimeLog.w("The app crashed in a start made by CoGo; waiting for CoGo to end it", error);
				Thread.sleep(Math.max(0, millisLeft()));
			}
		} catch (Throwable e) {
			// The crash below must be reported whatever this throws.
			RuntimeLog.w("Could not hold the crash", e);
		}
		if (next != null) {
			next.uncaughtException(thread, error);
		}
	}

	private long millisLeft() {
		return holdMillis - (System.nanoTime() - installedAt) / 1_000_000;
	}
}
