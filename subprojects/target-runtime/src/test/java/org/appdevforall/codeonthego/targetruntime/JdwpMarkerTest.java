package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JdwpMarkerTest {

	private static final long NOW = 1_800_000_000_000L;

	@TempDir
	File dataDir;

	@Test
	void aMalformedMarkerIsDeletedAndIgnored() throws IOException {
		for (String text : new String[]{"", "41234", "x " + NOW, "41234 x", "41234 " + NOW + " extra", "0 " + NOW, "65536 " + NOW}) {
			put(text);

			assertThat(JdwpMarker.consume(dataDir, NOW)).isEqualTo(JdwpMarker.NONE);
			assertThat(dataDir.list()).isEmpty();
		}
	}

	@Test
	void aMarkerIsFreshForThirtySecondsOnly() {
		assertThat(consumeAfter(0)).isEqualTo(41234);
		assertThat(consumeAfter(29_999)).isEqualTo(41234);
		assertThat(consumeAfter(30_000)).isEqualTo(JdwpMarker.NONE);
		assertThat(consumeAfter(-29_999)).isEqualTo(41234);
		assertThat(consumeAfter(-30_000)).isEqualTo(JdwpMarker.NONE);
		assertThat(dataDir.list()).isEmpty();
	}

	@Test
	void aMarkerIsTakenOnce() {
		JdwpMarker.write(dataDir, 41234, NOW);

		assertThat(JdwpMarker.consume(dataDir, NOW)).isEqualTo(41234);
		assertThat(JdwpMarker.consume(dataDir, NOW)).isEqualTo(JdwpMarker.NONE);
	}

	@Test
	void anUnreadableMarkerIsDeletedAndIgnored() {
		// A directory in the marker's place: the read throws, and the delete still runs.
		assertThat(new File(dataDir, "cotg-jdwp").mkdir()).isTrue();

		assertThat(JdwpMarker.consume(dataDir, NOW)).isEqualTo(JdwpMarker.NONE);
		assertThat(dataDir.list()).isEmpty();
	}

	@Test
	void missingDataDirFailsWithoutThrowing() {
		assertThat(JdwpMarker.write(new File(dataDir, "absent"), 41234, NOW)).isFalse();
	}

	@Test
	void outOfRangePortWritesNothing() {
		assertThat(JdwpMarker.write(dataDir, 0, NOW)).isFalse();
		assertThat(JdwpMarker.write(dataDir, 65536, NOW)).isFalse();
		assertThat(JdwpMarker.write(dataDir, -1, NOW)).isFalse();
		assertThat(dataDir.list()).isEmpty();
	}

	@Test
	void rearmingLeavesExactlyOneMarkerWithTheNewValues() throws IOException {
		assertThat(JdwpMarker.write(dataDir, 41234, NOW)).isTrue();
		assertThat(JdwpMarker.write(dataDir, 50000, NOW + 1)).isTrue();

		assertThat(dataDir.list()).asList().containsExactly("cotg-jdwp");
		assertThat(new String(Files.readAllBytes(new File(dataDir, "cotg-jdwp").toPath()), StandardCharsets.US_ASCII)).isEqualTo("50000 " + (NOW + 1));
	}

	private int consumeAfter(long age) {
		JdwpMarker.write(dataDir, 41234, NOW);
		return JdwpMarker.consume(dataDir, NOW + age);
	}

	private void put(String text) throws IOException {
		Files.write(new File(dataDir, "cotg-jdwp").toPath(), text.getBytes(StandardCharsets.US_ASCII));
	}
}
