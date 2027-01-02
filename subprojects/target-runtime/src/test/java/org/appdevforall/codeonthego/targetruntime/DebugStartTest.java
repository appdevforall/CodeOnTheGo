package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class DebugStartTest {

	private static final long CODE = 8_123_456_789_012_345L;

	private final List<Integer> attached = new ArrayList<>();
	private int trustChecks;

	@Test
	void aFailedAttachDoesNotHoldTheApp() {
		// Well under the gate's 5 s cap, which nothing here would release.
		assertTimeoutPreemptively(Duration.ofSeconds(2), () -> start(41234, true, false));

		assertThat(attached).containsExactly(41234);
	}

	@Test
	void anAnsweredPortIsAttachedToAndWaitsForTheRelease() {
		StartGate.released = true;
		long start = System.nanoTime();

		// The stale release above is cleared before the attach, so only the one in here opens the gate.
		DebugStart.run(ide(41234, true), port -> {
			attached.add(port);
			assertThat(StartGate.released).isFalse();
			// CoGo reads it as soon as it is connected
			assertThat(StartGate.code).isEqualTo(CODE);
			new Thread(() -> {
				try {
					Thread.sleep(200);
				} catch (InterruptedException e) {
					return;
				}
				StartGate.released = true;
			}).start();
			return true;
		});

		assertThat(attached).containsExactly(41234);
		assertThat((System.nanoTime() - start) / 1_000_000).isAtLeast(150);
	}

	@Test
	void anAnswerFromAnotherCoGoIsNotUsed() {
		start(41234, false, true);

		assertThat(attached).isEmpty();
	}

	@Test
	void aPortThatIsNoneIsNotUsed() {
		start(-1, true, true);
		start(65536, true, true);

		assertThat(attached).isEmpty();
	}

	@Test
	void withoutAnAnswerNothingElseHappens() {
		start(0, true, true);

		assertThat(attached).isEmpty();
		assertThat(trustChecks).isEqualTo(0);
	}

	private DebugStart.Ide ide(int port, boolean trusted) {
		return new DebugStart.Ide() {
			@Override
			public PortAnswer ask() {
				return new PortAnswer(port, CODE);
			}

			@Override
			public boolean isTrusted() {
				trustChecks++;
				return trusted;
			}
		};
	}

	private void start(int port, boolean trusted, boolean attaches) {
		DebugStart.run(ide(port, trusted), attachPort -> {
			attached.add(attachPort);
			return attaches;
		});
	}
}
