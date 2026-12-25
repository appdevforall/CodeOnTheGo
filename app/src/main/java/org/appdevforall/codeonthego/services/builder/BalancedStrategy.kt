package org.appdevforall.codeonthego.services.builder

import kotlin.math.min

/**
 * A balanced strategy for tuning Gradle builds.
 *
 * @author Akash Yadav
 */
object BalancedStrategy : GradleTuningStrategy {
	const val GRADLE_MEM_TO_XMX_FACTOR = 0.35

	// AGP + Kotlin class metadata alone needs more than a few hundred MB, so a tighter
	// cap dies in OutOfMemoryError: Metaspace part-way through :app:assembleDebug even
	// on 3-4GB devices. A thermally constrained device of any size with no previous config
	// falls back to this tier, and a clean build of CoGo itself peaked at 548m of Gradle
	// daemon Metaspace on a 12GB device, so this matches HighPerformance. Metaspace is
	// committed only as classes load, so builds that need less pay nothing for the higher cap.
	const val GRADLE_METASPACE_MB = 1024
	const val GRADLE_CODE_CACHE_MB = 128

	// 3-6GB devices: 30 min keeps the daemon warm through a normal editing
	// session, then frees its heap for the quick-build daemon and the IDE.
	const val GRADLE_DAEMON_IDLE_TIMEOUT_MS = 30 * 60 * 1000

	const val GRADLE_MEM_PER_WORKER = 512
	const val GRADLE_WORKERS_MAX = 3

	const val GRADLE_VFS_WATCH_MEMORY_REQUIRED_MB = 5 * 1024 // 5GB

	// The shared Kotlin daemon loads the compiler and its plugins too, and 128m died in
	// OutOfMemoryError: Metaspace building a multi-module project on a 12GB device.
	const val KOTLIN_METASPACE_MB = GRADLE_METASPACE_MB
	const val KOTLIN_CODE_CACHE_MB = 128

	const val AAPT2_MIN_THREADS = 2
	const val AAPT2_MAX_THREADS = 3

	override val name = "balanced"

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
		val maxWorkers = min(GRADLE_WORKERS_MAX, workersHardCap)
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
				parallel = maxWorkers >= GRADLE_WORKERS_MAX,
				configureOnDemand = true,
				caching = true,
				vfsWatch = device.mem.totalMemMb >= GRADLE_VFS_WATCH_MEMORY_REQUIRED_MB,
				configurationCache = false,
			)

		val kotlinXmx = (gradleXmx * 0.5).toInt()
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
