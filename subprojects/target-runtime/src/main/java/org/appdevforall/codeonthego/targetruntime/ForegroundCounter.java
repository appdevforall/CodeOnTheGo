package org.appdevforall.codeonthego.targetruntime;

/**
 * Counts started activities and reports only the transitions between "none started" and "some started". Kept free of Android types so the transition rule is JVM-testable.
 */
final class ForegroundCounter {

	private int started;

	/** @return true when this start brought the app to the foreground */
	synchronized boolean onStarted() {
		started++;
		return started == 1;
	}

	/** @return true when this stop sent the app to the background */
	synchronized boolean onStopped() {
		if (started == 0) {
			return false;
		}
		started--;
		return started == 0;
	}

	synchronized boolean isForeground() {
		return started > 0;
	}
}
