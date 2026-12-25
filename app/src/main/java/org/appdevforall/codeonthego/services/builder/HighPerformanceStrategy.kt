package org.appdevforall.codeonthego.services.builder

import kotlin.math.min

/**
 * A high performance strategy for tuning Gradle builds.
 *
 * @author Akash Yadav
 */
object HighPerformanceStrategy : GradleTuningStrategy {
	const val GRADLE_MEM_TO_XMX_FACTOR = 0.4

	// 384m died in OutOfMemoryError: Metaspace building a large multi-module project on a
	// 12GB device. Metaspace is committed only as classes load, so the higher cap costs
	// nothing on builds that do not need it.
	const val GRADLE_METASPACE_MB = 1024
	const val GRADLE_CODE_CACHE_MB = 256

	// 6GB+ devices can afford a generous timeout: a warm daemon skips the
	// cold start, which dominates a short rebuild. 2h instead of Gradle's 3h
	// default so the value is provably ours in the daemon log, while still
	// outliving any realistic editing pause.
	const val GRADLE_DAEMON_IDLE_TIMEOUT_MS = 2 * 60 * 60 * 1000

	const val GRADLE_MEM_PER_WORKER = 512
	const val GRADLE_CONF_CACHE_MEM_REQUIRED_MB = 6 * 1024 // 6GB

	// See BalancedStrategy.KOTLIN_METASPACE_MB: 128m Metaspace-OOMs the Kotlin daemon.
	const val KOTLIN_METASPACE_MB = GRADLE_METASPACE_MB
	const val KOTLIN_CODE_CACHE_MB = 128

	const val AAPT2_MIN_THREADS = 2
	const val AAPT2_MAX_THREADS = 3

	override val name = "high_performance"

	override fun tune(
		device: DeviceProfile,
		build: BuildProfile,
	): GradleTuningConfig {
		val gradleXmx = (device.mem.totalMemMb * GRADLE_MEM_TO_XMX_FACTOR).toInt()
		val workersMemBound = (device.mem.totalMemMb / GRADLE_MEM_PER_WORKER).toInt()
		val workersCpuBound = device.cpu.totalCores
		val workersHardCap =
			min(
				GradleTuningStrategy.GRADLE_WORKERS_MAX_DEFAULT,
				min(workersMemBound, workersCpuBound),
			)
		val maxWorkers = min(workersHardCap, device.cpu.totalCores - 1).coerceAtLeast(1)
		val gradleDaemon =
			GradleDaemonConfig(
				daemonEnabled = true,
				daemonIdleTimeoutMs = GRADLE_DAEMON_IDLE_TIMEOUT_MS,
				jvm =
					JvmConfig(
						xmxMb = gradleXmx,
						xmsMb = gradleXmx / 2,
						maxMetaspaceSizeMb = GRADLE_METASPACE_MB,
						reservedCodeCacheSizeMb = GRADLE_CODE_CACHE_MB,
					),
				maxWorkers = maxWorkers,
				parallel = true,
				configureOnDemand = false,
				caching = true,
				vfsWatch = true,
				configurationCache = device.mem.totalMemMb >= GRADLE_CONF_CACHE_MEM_REQUIRED_MB,
			)

		val kotlinXmx = (gradleXmx * 0.7).toInt()
		val kotlinExec =
			KotlinCompilerExecution.Daemon(
				incremental = true,
				jvm =
					JvmConfig(
						xmxMb = kotlinXmx,
						xmsMb = kotlinXmx / 2,
						maxMetaspaceSizeMb = KOTLIN_METASPACE_MB,
						reservedCodeCacheSizeMb = KOTLIN_CODE_CACHE_MB,
					),
			)

		val aapt2 =
			Aapt2Config(
				enableDaemon = true,
				threadPoolSize =
					(device.cpu.totalCores / 2).coerceIn(
						AAPT2_MIN_THREADS,
						AAPT2_MAX_THREADS,
					),
				enableResourceOptimizations = true,
			)

		return GradleTuningConfig(
			strategyName = name,
			gradle = gradleDaemon,
			kotlin = kotlinExec,
			aapt2 = aapt2,
		)
	}
}
