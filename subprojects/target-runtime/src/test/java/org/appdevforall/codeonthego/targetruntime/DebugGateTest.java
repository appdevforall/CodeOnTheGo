package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import android.content.pm.ApplicationInfo;
import org.junit.jupiter.api.Test;

class DebugGateTest {

	@Test
	void debuggableAppPasses() {
		DebugGate.require(ApplicationInfo.FLAG_DEBUGGABLE | ApplicationInfo.FLAG_HAS_CODE, "armJdwp");
	}

	@Test
	void flagsWithoutDebuggableAreRefused() {
		assertThat(DebugGate.isDebuggable(ApplicationInfo.FLAG_HAS_CODE)).isFalse();
	}

	@Test
	void nonDebuggableAppIsRefused() {
		SecurityException error = assertThrows(SecurityException.class, () -> DebugGate.require(0, "exitProcess"));

		assertThat(error).hasMessageThat().contains("exitProcess");
	}
}
