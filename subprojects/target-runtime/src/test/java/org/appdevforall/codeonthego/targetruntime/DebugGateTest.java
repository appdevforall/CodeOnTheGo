package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;

import android.content.pm.ApplicationInfo;
import org.junit.jupiter.api.Test;

class DebugGateTest {

	@Test
	void debuggableAppPasses() {
		assertThat(DebugGate.isDebuggable(ApplicationInfo.FLAG_DEBUGGABLE | ApplicationInfo.FLAG_HAS_CODE)).isTrue();
	}

	@Test
	void flagsWithoutDebuggableAreRefused() {
		assertThat(DebugGate.isDebuggable(ApplicationInfo.FLAG_HAS_CODE)).isFalse();
	}
}
