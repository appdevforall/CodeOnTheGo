package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JdwpMarkerTest {

	@TempDir
	File dataDir;

	@Test
	void aProcessNameShReadsAsMoreThanOneWordWritesNothing() {
		assertThat(JdwpMarker.write(dataDir, 41234, 100L, "com.example app")).isFalse();
		assertThat(JdwpMarker.write(dataDir, 41234, 100L, "com.example\napp")).isFalse();
		assertThat(JdwpMarker.write(dataDir, 41234, 100L, "")).isFalse();
		assertThat(JdwpMarker.write(dataDir, 41234, 100L, null)).isFalse();
		assertThat(dataDir.list()).isEmpty();
	}

	@Test
	void missingDataDirFailsWithoutThrowing() {
		assertThat(JdwpMarker.write(new File(dataDir, "absent"), 41234, 100L, "com.example.app")).isFalse();
	}

	@Test
	void outOfRangePortWritesNothing() {
		assertThat(JdwpMarker.write(dataDir, 0, 100L, "com.example.app")).isFalse();
		assertThat(JdwpMarker.write(dataDir, 65536, 100L, "com.example.app")).isFalse();
		assertThat(JdwpMarker.write(dataDir, -1, 100L, "com.example.app")).isFalse();
		assertThat(dataDir.list()).isEmpty();
	}

	@Test
	void rearmingLeavesExactlyOneMarkerWithTheNewValues() throws IOException {
		JdwpMarker.write(dataDir, 41234, 100L, "com.example.app");
		JdwpMarker.write(dataDir, 50000, 200L, "com.example.app");

		assertThat(dataDir.list()).asList().containsExactly("cotg-jdwp");
		assertThat(new String(Files.readAllBytes(new File(dataDir, "cotg-jdwp").toPath()), StandardCharsets.US_ASCII)).isEqualTo("50000 200 com.example.app\n");
	}

	@Test
	void writesPortAndArmTimeOnOneLine() throws IOException {
		assertThat(JdwpMarker.write(dataDir, 41234, 1797600000L, "com.example.app")).isTrue();

		File marker = new File(dataDir, "cotg-jdwp");
		assertThat(new String(Files.readAllBytes(marker.toPath()), StandardCharsets.US_ASCII)).isEqualTo("41234 1797600000 com.example.app\n");
	}
}
