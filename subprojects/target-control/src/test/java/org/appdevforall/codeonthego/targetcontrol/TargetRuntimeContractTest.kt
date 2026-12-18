package org.appdevforall.codeonthego.targetcontrol

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.targetruntime.TargetRuntimeInstaller
import org.junit.jupiter.api.Test

/** CoGo's copy of the provider contract must match the runtime's own. */
class TargetRuntimeContractTest {
	@Test
	fun `authority matches the runtime's suffix`() {
		assertThat(TargetRuntimeContract.authority("com.example.app"))
			.isEqualTo("com.example.app" + TargetRuntimeInstaller.AUTHORITY_SUFFIX)
	}

	@Test
	fun `method names match`() {
		assertThat(TargetRuntimeContract.METHOD_ARM_JDWP).isEqualTo(TargetRuntimeInstaller.METHOD_ARM_JDWP)
		assertThat(TargetRuntimeContract.METHOD_EXIT_PROCESS).isEqualTo(TargetRuntimeInstaller.METHOD_EXIT_PROCESS)
		assertThat(TargetRuntimeContract.METHOD_PING).isEqualTo(TargetRuntimeInstaller.METHOD_PING)
	}

	@Test
	fun `reply keys match`() {
		assertThat(TargetRuntimeContract.KEY_ARMED).isEqualTo(TargetRuntimeInstaller.KEY_ARMED)
		assertThat(TargetRuntimeContract.KEY_PID).isEqualTo(TargetRuntimeInstaller.KEY_PID)
	}
}
