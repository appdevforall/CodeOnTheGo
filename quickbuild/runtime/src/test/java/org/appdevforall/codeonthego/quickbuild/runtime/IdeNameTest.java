package org.appdevforall.codeonthego.quickbuild.runtime;

import static com.google.common.truth.Truth.assertThat;

import org.junit.jupiter.api.Test;

/** Log lines are written before a context exists too, so the lookup must not throw. */
class IdeNameTest {

	@Test
	void withoutAContextTheNameIsTheIde() {
		assertThat(IdeName.of(null)).isEqualTo("the IDE");
	}
}
