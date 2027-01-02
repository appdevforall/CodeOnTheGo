package org.appdevforall.codeonthego.services.builder

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class BuildCpuCoresTest {
	private val eightCoreDevice =
		DeviceProfile(
			mem = MemInfo(totalMemMb = 8 * 1024, availRamMb = 6 * 1024, isLowMemDevice = false),
			cpu = CpuTopology(primeCores = 2, bigCores = 2, smallCores = 4, totalCores = 8),
			thermal = ThermalState.NotThrottled,
			storageFreeMb = 10 * 1024,
		)

	private val tuned = HighPerformanceStrategy.tune(eightCoreDevice, BuildProfile(isDebugBuild = true))

	@Test
	fun `keeping every core sets no limit`() {
		assertThat(BuildCpuCores.limit(stored = BuildCpuCores.ALL, available = 8)).isNull()
	}

	@Test
	fun `fewer cores than the device has is the limit`() {
		assertThat(BuildCpuCores.limit(stored = 2, available = 8)).isEqualTo(2)
	}

	@Test
	fun `a limit at or above this device's core count sets no limit`() {
		assertThat(BuildCpuCores.limit(stored = 8, available = 8)).isNull()
		assertThat(BuildCpuCores.limit(stored = 12, available = 8)).isNull()
	}

	@Test
	fun `the choices run from every core down to one`() {
		assertThat(BuildCpuCores.choices(available = 4)).containsExactly(BuildCpuCores.ALL, 3, 2, 1).inOrder()
	}

	@Test
	fun `one and two cores are low, three and every core are not`() {
		assertThat(BuildCpuCores.choices(available = 8).filter { BuildCpuCores.isLow(it, available = 8) })
			.containsExactly(2, 1)
			.inOrder()
	}

	@Test
	fun `no choice is low on a device that cannot offer three cores as the alternative`() {
		assertThat(BuildCpuCores.choices(available = 3).filter { BuildCpuCores.isLow(it, available = 3) }).isEmpty()
		assertThat(BuildCpuCores.isLow(2, available = 4)).isTrue()
	}

	@Test
	fun `a build that is not auto-tuned gets the limit as one max-workers flag`() {
		assertThat(BuildCpuCores.untunedArgs(2)).containsExactly("--max-workers=2")
		assertThat(BuildCpuCores.untunedArgs(null)).isEmpty()
	}

	@Test
	fun `an auto-tuned build runs no more Gradle workers or aapt2 threads than the limit`() {
		assertThat(tuned.gradle.maxWorkers).isGreaterThan(1)
		assertThat(tuned.aapt2.threadPoolSize).isGreaterThan(1)

		val args = GradleBuildTuner.toGradleBuildParams(BuildCpuCores.capTuning(tuned, 1)).gradleArgs

		assertThat(args.filter { it.startsWith("--max-workers") }).containsExactly("--max-workers=1")
		assertThat(args).contains("-Pandroid.aapt2ThreadPoolSize=1")
	}

	@Test
	fun `a limit above what the tuner chose leaves the auto-tuned build alone`() {
		assertThat(BuildCpuCores.capTuning(tuned, 4)).isEqualTo(tuned)
		assertThat(BuildCpuCores.capTuning(tuned, null)).isEqualTo(tuned)
	}
}
