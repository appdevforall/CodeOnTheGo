package org.appdevforall.codeonthego.debug

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class DebugAppCheckTest {
	private val pkg = "com.example.app.debug"

	@Test
	fun `developer options off wins over everything`() {
		assertThat(DebugAppState.of(0, pkg, 0, pkg)).isEqualTo(DebugAppState.DEVELOPER_OPTIONS_OFF)
		assertThat(DebugAppState.of(0, null, 1, pkg)).isEqualTo(DebugAppState.DEVELOPER_OPTIONS_OFF)
	}

	@Test
	fun `no debug app or another app is not selected`() {
		assertThat(DebugAppState.of(1, null, 0, pkg)).isEqualTo(DebugAppState.NOT_SELECTED)
		assertThat(DebugAppState.of(1, "com.other", 0, pkg)).isEqualTo(DebugAppState.NOT_SELECTED)
	}

	@Test
	fun `the namespace without the variant suffix is not selected`() {
		assertThat(DebugAppState.of(1, "com.example.app", 0, pkg)).isEqualTo(DebugAppState.NOT_SELECTED)
	}

	@Test
	fun `wait for debugger on blocks a selected app`() {
		assertThat(DebugAppState.of(1, pkg, 1, pkg)).isEqualTo(DebugAppState.WAIT_FOR_DEBUGGER_ON)
	}

	@Test
	fun `all three hold`() {
		assertThat(DebugAppState.of(1, pkg, 0, pkg)).isEqualTo(DebugAppState.SELECTED)
	}

	@Test
	fun `colorOS makers in any case`() {
		listOf("OPPO", "oppo", "OnePlus", "ONEPLUS", "realme", "Realme").forEach {
			assertThat(isColorOs(it)).isTrue()
		}
		listOf("samsung", "Google", "itel", "").forEach { assertThat(isColorOs(it)).isFalse() }
	}
}
