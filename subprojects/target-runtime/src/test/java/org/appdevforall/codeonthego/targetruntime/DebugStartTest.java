package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import android.content.pm.ApplicationInfo;
import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DebugStartTest {

	private static final long NOW = 1_800_000_000_000L;

	@TempDir
	File dataDir;

	private final List<Integer> attached = new ArrayList<>();

	@Test
	void aFailedAttachDoesNotHoldTheApp() {
		JdwpMarker.write(dataDir, 41234, NOW);

		// Well under the gate's 5 s cap, which nothing here would release.
		assertTimeoutPreemptively(Duration.ofSeconds(2), () -> start(ApplicationInfo.FLAG_DEBUGGABLE, NOW, false));

		assertThat(attached).containsExactly(41234);
	}

	@Test
	void aFreshMarkerAttachesToItsPortAndWaitsForTheRelease() {
		JdwpMarker.write(dataDir, 41234, NOW);
		StartGate.released = true;
		long start = System.nanoTime();

		// The stale release above is cleared before the attach, so only the one in here opens the gate.
		DebugStart.run(dataDir, ApplicationInfo.FLAG_DEBUGGABLE, NOW, port -> {
			attached.add(port);
			assertThat(StartGate.released).isFalse();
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
	void anAppThatIsNotDebuggableTakesTheMarkerAndDoesNotAttach() {
		JdwpMarker.write(dataDir, 41234, NOW);

		start(0, NOW, true);

		assertThat(attached).isEmpty();
		assertThat(dataDir.list()).isEmpty();
	}

	@Test
	void noMarkerOrAStaleOneDoesNotAttach() {
		start(ApplicationInfo.FLAG_DEBUGGABLE, NOW, true);
		JdwpMarker.write(dataDir, 41234, NOW);
		start(ApplicationInfo.FLAG_DEBUGGABLE, NOW + TargetRuntimeInstaller.MARKER_MAX_AGE_MS, true);

		assertThat(attached).isEmpty();
	}

	private void start(int flags, long now, boolean attaches) {
		DebugStart.run(dataDir, flags, now, port -> {
			attached.add(port);
			return attaches;
		});
	}
}
