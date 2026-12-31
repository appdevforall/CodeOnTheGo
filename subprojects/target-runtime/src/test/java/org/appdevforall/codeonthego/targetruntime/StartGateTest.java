package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class StartGateTest {

	private static long millisToHold() {
		long start = System.nanoTime();
		StartGate.hold();
		return (System.nanoTime() - start) / 1_000_000;
	}

	@Test
	void anUnreleasedGateOpensAtTheCap() {
		StartGate.close(0);

		long waited = assertTimeoutPreemptively(Duration.ofSeconds(8), StartGateTest::millisToHold);

		assertThat(waited).isAtLeast(5000);
		assertThat(waited).isLessThan(7000);
	}

	@Test
	void aReleaseFromAnotherThreadEndsTheWait() throws InterruptedException {
		StartGate.close(0);
		Thread debugger = new Thread(() -> {
			try {
				Thread.sleep(200);
			} catch (InterruptedException e) {
				return;
			}
			StartGate.released = true;
		});
		debugger.start();

		long waited = assertTimeoutPreemptively(Duration.ofSeconds(8), StartGateTest::millisToHold);
		debugger.join();

		// No lower bound: a test thread paused before hold() may find the gate already released.
		assertThat(StartGate.released).isTrue();
		assertThat(waited).isLessThan(2000);
	}

	@Test
	void closingResetsAnEarlierRelease() {
		StartGate.released = true;

		StartGate.close(0);

		assertThat(StartGate.released).isFalse();
	}
}
