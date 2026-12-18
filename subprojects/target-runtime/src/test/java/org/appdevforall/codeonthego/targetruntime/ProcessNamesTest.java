package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

// Not yet shown to fail without the fix (no Android SDK where this was written).
class ProcessNamesTest {

	@Test
	void nameEndsAtTheFirstNul() {
		byte[] cmdline = "com.example.app\0--flag\0".getBytes(StandardCharsets.UTF_8);
		assertThat(ProcessNames.fromCmdline(cmdline, cmdline.length)).isEqualTo("com.example.app");
	}

	@Test
	void secondaryProcessIsNotMain() {
		assertThat(ProcessNames.isMainProcess("com.example.app:remote", "com.example.app")).isFalse();
		assertThat(ProcessNames.isMainProcess("com.example.app", "com.example.app")).isTrue();
		assertThat(ProcessNames.isMainProcess(null, "com.example.app")).isFalse();
	}
}
