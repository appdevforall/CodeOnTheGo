package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;

import org.junit.jupiter.api.Test;

// Not yet shown to fail without the fix (no Android SDK where this was written).
class CallerCheckTest {

	@Test
	void foreignUidIsRejected() {
		assertThat(CallerCheck.isIde(new String[] { "com.example.attacker" })).isFalse();
	}

	@Test
	void unknownUidIsRejected() {
		assertThat(CallerCheck.isIde(null)).isFalse();
		assertThat(CallerCheck.isIde(new String[0])).isFalse();
	}

	@Test
	void ideUidIsAccepted() {
		assertThat(CallerCheck.isIde(new String[] { "com.example.shared", "org.appdevforall.codeonthego" })).isTrue();
	}

	@Test
	void lookalikePackageIsRejected() {
		assertThat(CallerCheck.isIde(new String[] { "org.appdevforall.codeonthego.evil" })).isFalse();
	}
}
