package org.appdevforall.codeonthego.debug

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class DebugAppCheckTest {
	private val pkg = "com.example.app.debug"

	@Test
	fun `developer options off wins over everything`() {
		assertThat(DebugAppState.of(false, pkg, 0, pkg)).isEqualTo(DebugAppState.DEVELOPER_OPTIONS_OFF)
		assertThat(DebugAppState.of(false, null, 1, pkg)).isEqualTo(DebugAppState.DEVELOPER_OPTIONS_OFF)
	}

	@Test
	fun `no debug app or another app is not selected`() {
		assertThat(DebugAppState.of(true, null, 0, pkg)).isEqualTo(DebugAppState.NOT_SELECTED)
		assertThat(DebugAppState.of(true, "com.other", 0, pkg)).isEqualTo(DebugAppState.NOT_SELECTED)
	}

	@Test
	fun `the namespace without the variant suffix is not selected`() {
		assertThat(DebugAppState.of(true, "com.example.app", 0, pkg)).isEqualTo(DebugAppState.NOT_SELECTED)
	}

	@Test
	fun `wait for debugger on blocks a selected app`() {
		assertThat(DebugAppState.of(true, pkg, 1, pkg)).isEqualTo(DebugAppState.WAIT_FOR_DEBUGGER_ON)
	}

	@Test
	fun `all three hold`() {
		assertThat(DebugAppState.of(true, pkg, 0, pkg)).isEqualTo(DebugAppState.SELECTED)
	}

	@Test
	fun `Android 17 hides whether developer options are on, so off is only believed before it`() {
		assertThat(DebugAppState.developerOptions(enabled = 1, sdk = 36)).isTrue()
		assertThat(DebugAppState.developerOptions(enabled = 0, sdk = 36)).isFalse()
		assertThat(DebugAppState.developerOptions(enabled = 0, sdk = 37)).isNull()
		assertThat(DebugAppState.developerOptions(enabled = 1, sdk = 37)).isTrue()
	}

	@Test
	fun `with the developer options unknown the debug app still counts`() {
		assertThat(DebugAppState.of(null, null, 0, pkg)).isEqualTo(DebugAppState.NOT_SELECTED_OPTIONS_UNKNOWN)
		assertThat(DebugAppState.of(null, "com.other", 1, pkg)).isEqualTo(DebugAppState.NOT_SELECTED_OPTIONS_UNKNOWN)
		assertThat(DebugAppState.of(null, pkg, 1, pkg)).isEqualTo(DebugAppState.WAIT_FOR_DEBUGGER_ON)
		assertThat(DebugAppState.of(null, pkg, 0, pkg)).isEqualTo(DebugAppState.SELECTED)
	}

	@Test
	fun `colorOS makers in any case`() {
		listOf("OPPO", "oppo", "OnePlus", "ONEPLUS", "realme", "Realme").forEach {
			assertThat(isColorOs(it)).isTrue()
		}
		listOf("samsung", "Google", "itel", "").forEach { assertThat(isColorOs(it)).isFalse() }
	}
}
