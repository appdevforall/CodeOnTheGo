package org.appdevforall.codeonthego.services.builder

import android.content.Context
import org.appdevforall.codeonthego.preferences.internal.BuildPreferences
import org.appdevforall.codeonthego.resources.R
import kotlin.math.min

/** The user's limit on how many CPU cores a Gradle build may use. */
object BuildCpuCores {
	/** The stored value that sets no limit. */
	const val ALL = 0

	/** The smallest limit that is offered without a warning. */
	const val MIN_UNWARNED = 3

	/** How many cores this device has, counted the way Gradle and the build tuner count them. */
	val available: Int
		get() = Runtime.getRuntime().availableProcessors()

	/** The limit for the next build, or `null` when it may use every core. */
	fun limit(
		stored: Int = BuildPreferences.buildCpuCores,
		available: Int = this.available,
	): Int? = stored.takeIf { it in 1 until available }

	/** The values to offer, every core first and then each smaller count down to one. */
	fun choices(available: Int = this.available): List<Int> = listOf(ALL) + (available - 1 downTo 1)

	/** What [choice] reads as in a list of [choices]. */
	fun label(
		context: Context,
		choice: Int,
		available: Int = this.available,
	): String =
		if (choice == ALL) {
			context.getString(R.string.build_cpu_cores_all, available)
		} else {
			context.resources.getQuantityString(R.plurals.build_cpu_cores_count, choice, choice)
		}

	/** Whether [choice] slows builds enough to warn about, on a device that could use more cores. */
	fun isLow(
		choice: Int,
		available: Int = this.available,
	): Boolean = choice in 1 until MIN_UNWARNED && available > MIN_UNWARNED

	/** What to warn the user of when they pick [choice], or `null` when it needs no warning. */
	fun warning(
		context: Context,
		choice: Int,
		available: Int = this.available,
	): String? =
		if (isLow(choice, available)) {
			context.resources.getQuantityString(R.plurals.build_cpu_cores_low_warning, choice, choice, MIN_UNWARNED)
		} else {
			null
		}

	/** The arguments that hold a build the tuner did not configure to [cores]. */
	fun untunedArgs(cores: Int?): List<String> = listOfNotNull(cores?.let { "--max-workers=$it" })

	/** [config] with its Gradle workers and aapt2 threads held to at most [cores]. */
	fun capTuning(
		config: GradleTuningConfig,
		cores: Int?,
	): GradleTuningConfig =
		if (cores == null) {
			config
		} else {
			config.copy(
				gradle = config.gradle.copy(maxWorkers = min(config.gradle.maxWorkers, cores)),
				aapt2 = config.aapt2.copy(threadPoolSize = min(config.aapt2.threadPoolSize, cores)),
			)
		}
}
