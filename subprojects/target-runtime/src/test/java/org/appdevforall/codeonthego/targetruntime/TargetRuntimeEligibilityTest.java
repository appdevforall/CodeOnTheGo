package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;

import org.junit.jupiter.api.Test;

// Not yet shown to fail without the fix (no Android SDK where this was written).
class TargetRuntimeEligibilityTest {

	@Test
	void neverStartsInsideCoGo() {
		assertThat(TargetRuntime.isEligible("org.appdevforall.codeonthego", true, true)).isFalse();
	}

	@Test
	void releaseBuildThatIsNotProfileableDoesNothing() {
		assertThat(TargetRuntime.isEligible("com.example.app", false, false)).isFalse();
	}

	@Test
	void debuggableOrProfileableStarts() {
		assertThat(TargetRuntime.isEligible("com.example.app", true, false)).isTrue();
		assertThat(TargetRuntime.isEligible("com.example.app", false, true)).isTrue();
	}
}
