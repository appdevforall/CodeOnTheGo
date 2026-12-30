package org.appdevforall.codeonthego.assets

import androidx.annotation.StringRes
import org.adfa.constants.ANDROID_SDK_ZIP
import org.adfa.constants.DOCUMENTATION_DB
import org.adfa.constants.GRADLE_API_NAME_JAR_ZIP
import org.adfa.constants.GRADLE_DISTRIBUTION_ARCHIVE_NAME
import org.adfa.constants.LOCAL_MAVEN_REPO_ARCHIVE_ZIP_NAME
import org.adfa.constants.TEMPLATE_CORE_ARCHIVE
import org.appdevforall.codeonthego.indexing.jvm.PrebuiltLibraries
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.TerminalInstaller.ProgressType
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/** The steps the setup screen lists, in the order it lists them. */
enum class SetupStep(
	@param:StringRes val title: Int,
	internal val entries: Set<String> = emptySet(),
) {
	GRADLE(R.string.setup_step_gradle, setOf(GRADLE_DISTRIBUTION_ARCHIVE_NAME, GRADLE_API_NAME_JAR_ZIP)),
	ANDROID_SDK(R.string.setup_step_android_sdk, setOf(ANDROID_SDK_ZIP)),
	LIBRARIES(R.string.setup_step_libraries, setOf(LOCAL_MAVEN_REPO_ARCHIVE_ZIP_NAME, PrebuiltLibraries.ASSET_DIR)),
	DOCUMENTATION(R.string.setup_step_documentation, setOf(DOCUMENTATION_DB)),
	TEMPLATES_AND_PLUGINS(
		R.string.setup_step_templates_plugins,
		setOf(TEMPLATE_CORE_ARCHIVE, AssetsInstallationHelper.PLUGIN_ARTIFACTS_ZIP),
	),
	TERMINAL_EXTRACT(R.string.setup_step_terminal_extract),
	TERMINAL_CONFIGURE(R.string.setup_step_terminal_configure),
}

enum class SetupStepStatus { WAITING, RUNNING, DONE }

data class SetupStepProgress(
	val step: SetupStep,
	val status: SetupStepStatus,
	val filesDone: Int = 0,
	val fileCount: Int = 0,
)

data class SetupProgress(
	val percent: Int,
	val steps: List<SetupStepProgress>,
)

/**
 * Turns what the installers report into the setup screen's [SetupProgress]. Installers report from
 * several threads at once; [snapshot] is called from one.
 *
 * @param entrySizes the expected size of each asset entry, used to weigh the entries against each
 *   other. The bootstrap has a fixed share instead: see [TERMINAL_SHARE].
 */
class InstallProgressTracker(
	private val entrySizes: Map<String, Long>,
) {
	/** The entries no step names: the add-ons this build bundles, all of them templates or plugins. */
	private val addons = entrySizes.keys - SetupStep.entries.flatMap { it.entries }.toSet() - BOOTSTRAP

	private val fractions = ConcurrentHashMap<String, Double>()
	private val finished = ConcurrentHashMap.newKeySet<String>()

	@Volatile
	private var terminal: ProgressType = ProgressType.Preparing
	private var lastPercent = 0

	/** Counts what is read from [stream], which holds [size] bytes, as progress of [entryName]. */
	fun track(
		entryName: String,
		stream: InputStream,
		size: Long,
	): InputStream =
		object : FilterInputStream(stream) {
			private var count = 0L

			override fun read(): Int = super.read().also { if (it >= 0) add(1) }

			override fun read(
				b: ByteArray,
				off: Int,
				len: Int,
			): Int = super.read(b, off, len).also { add(it.toLong()) }

			private fun add(read: Long) {
				if (read <= 0 || size <= 0) return
				count += read
				fractions[entryName] = (count.toDouble() / size).coerceAtMost(1.0)
			}
		}

	fun onTerminalProgress(progress: ProgressType) {
		terminal = progress
	}

	fun finish(entryName: String) {
		finished += entryName
	}

	fun snapshot(): SetupProgress {
		val terminalNow = terminal
		// An installer that has to start an entry again would otherwise move the figure backwards.
		lastPercent = maxOf(lastPercent, percent(terminalNow))
		return SetupProgress(lastPercent, SetupStep.entries.map { stepProgress(it, terminalNow) })
	}

	private fun percent(terminalNow: ProgressType): Int {
		val files = entrySizes.filterKeys { it != BOOTSTRAP }
		val totalSize = files.values.sum()
		val filesFraction =
			if (totalSize > 0) {
				files.entries.sumOf { (entry, size) -> size * fraction(entry) } / totalSize
			} else {
				0.0
			}
		val fraction = (1 - TERMINAL_SHARE) * filesFraction + TERMINAL_SHARE * terminalFraction(terminalNow)
		return (fraction * 100).toInt().coerceAtMost(MAX_PERCENT)
	}

	private fun fraction(entryName: String): Double = if (entryName in finished) 1.0 else fractions[entryName] ?: 0.0

	private fun terminalFraction(terminalNow: ProgressType): Double =
		if (BOOTSTRAP in finished) {
			1.0
		} else {
			when (terminalNow) {
				is ProgressType.Preparing -> {
					COPY_SHARE * fraction(BOOTSTRAP)
				}

				is ProgressType.Unzipping -> {
					COPY_SHARE + EXTRACT_SHARE * terminalNow.bytesDone / terminalNow.byteCount.coerceAtLeast(1)
				}

				is ProgressType.Linking, is ProgressType.Configuring -> {
					COPY_SHARE + EXTRACT_SHARE
				}
			}
		}

	private fun stepProgress(
		step: SetupStep,
		terminalNow: ProgressType,
	): SetupStepProgress {
		if (step.entries.isNotEmpty()) {
			val done = finished.containsAll(step.entries) && (step != SetupStep.TEMPLATES_AND_PLUGINS || finished.containsAll(addons))
			return SetupStepProgress(step, if (done) SetupStepStatus.DONE else SetupStepStatus.RUNNING)
		}

		val current =
			when (terminalNow) {
				// Linking is too short to be a step of its own.
				is ProgressType.Preparing, is ProgressType.Unzipping, is ProgressType.Linking -> SetupStep.TERMINAL_EXTRACT

				is ProgressType.Configuring -> SetupStep.TERMINAL_CONFIGURE
			}
		val status =
			when {
				BOOTSTRAP in finished || step < current -> SetupStepStatus.DONE
				step == current -> SetupStepStatus.RUNNING
				else -> SetupStepStatus.WAITING
			}
		return if (status == SetupStepStatus.RUNNING && terminalNow is ProgressType.Unzipping) {
			SetupStepProgress(step, status, terminalNow.filesDone, terminalNow.fileCount)
		} else {
			SetupStepProgress(step, status)
		}
	}

	private companion object {
		const val BOOTSTRAP = AssetsInstallationHelper.BOOTSTRAP_ENTRY_NAME

		// Shares of time, not size, from the setup measured in ADFA-7559: the bootstrap runs from
		// start to end beside the other entries, and its second stage takes about 40% of it.
		const val TERMINAL_SHARE = 0.5
		const val COPY_SHARE = 0.1
		const val EXTRACT_SHARE = 0.5

		// The JDK list is still loaded and the bundled plugins started after the last entry, so
		// 100% would come too early.
		const val MAX_PERCENT = 99
	}
}
