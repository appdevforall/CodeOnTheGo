package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;

import org.junit.jupiter.api.Test;

class TargetRuntimeEligibilityTest {

	@Test
	void debuggableOrProfileableStarts() {
		assertThat(TargetRuntime.isEligible("com.example.app", true, false)).isTrue();
		assertThat(TargetRuntime.isEligible("com.example.app", false, true)).isTrue();
	}

	@Test
	void neverStartsInsideCoGo() {
		assertThat(TargetRuntime.isEligible("org.appdevforall.codeonthego", true, true)).isFalse();
	}

	@Test
	void releaseBuildThatIsNotProfileableDoesNothing() {
		assertThat(TargetRuntime.isEligible("com.example.app", false, false)).isFalse();
	}
}
