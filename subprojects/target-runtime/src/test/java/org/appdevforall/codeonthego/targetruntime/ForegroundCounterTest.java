package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;

import org.junit.jupiter.api.Test;

// Not yet shown to fail without the fix (no Android SDK where this was written).
class ForegroundCounterTest {

	@Test
	void reportsOnlyTheEdges() {
		ForegroundCounter counter = new ForegroundCounter();
		assertThat(counter.onStarted()).isTrue();
		// A second activity starting before the first stops: still foreground, no report.
		assertThat(counter.onStarted()).isFalse();
		assertThat(counter.onStopped()).isFalse();
		assertThat(counter.onStopped()).isTrue();
		assertThat(counter.isForeground()).isFalse();
	}

	@Test
	void unmatchedStopIsIgnored() {
		ForegroundCounter counter = new ForegroundCounter();
		assertThat(counter.onStopped()).isFalse();
		assertThat(counter.onStarted()).isTrue();
	}
}
