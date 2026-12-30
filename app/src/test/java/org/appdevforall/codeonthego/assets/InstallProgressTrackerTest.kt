package org.appdevforall.codeonthego.assets

import com.google.common.truth.Truth.assertThat
import org.adfa.constants.ANDROID_SDK_ZIP
import org.adfa.constants.DOCUMENTATION_DB
import org.appdevforall.codeonthego.utils.TerminalInstaller.ProgressType
import org.junit.Test

class InstallProgressTrackerTest {
	private val sizes = mapOf(ANDROID_SDK_ZIP to 300L, DOCUMENTATION_DB to 100L, BOOTSTRAP to 999L)
	private val tracker = InstallProgressTracker(sizes)

	@Test
	fun `percent moves while an entry is still being read`() {
		val stream = tracker.track(ANDROID_SDK_ZIP, ByteArray(300).inputStream(), 300)
		assertThat(tracker.snapshot().percent).isEqualTo(0)

		stream.read(ByteArray(150))

		// Half of the SDK's 3/4 of the files' half.
		assertThat(tracker.snapshot().percent).isEqualTo(18)
	}

	@Test
	fun `percent keeps moving through the bootstrap after every other entry is done`() {
		tracker.finish(ANDROID_SDK_ZIP)
		tracker.finish(DOCUMENTATION_DB)

		val percents =
			listOf(ProgressType.Preparing, unzipping(0), unzipping(50), unzipping(100), ProgressType.Configuring).map {
				tracker.onTerminalProgress(it)
				tracker.snapshot().percent
			}

		assertThat(percents).containsExactly(50, 55, 67, 80, 80).inOrder()
	}

	@Test
	fun `each bootstrap phase is named in turn`() {
		tracker.onTerminalProgress(unzipping(50))
		assertThat(status(SetupStep.TERMINAL_EXTRACT)).isEqualTo(SetupStepStatus.RUNNING)
		assertThat(status(SetupStep.TERMINAL_CONFIGURE)).isEqualTo(SetupStepStatus.WAITING)
		assertThat(step(SetupStep.TERMINAL_EXTRACT).filesDone).isEqualTo(5)

		tracker.onTerminalProgress(ProgressType.Linking("a", "b"))
		assertThat(status(SetupStep.TERMINAL_EXTRACT)).isEqualTo(SetupStepStatus.RUNNING)
		assertThat(status(SetupStep.TERMINAL_CONFIGURE)).isEqualTo(SetupStepStatus.WAITING)

		tracker.onTerminalProgress(ProgressType.Configuring)
		assertThat(status(SetupStep.TERMINAL_EXTRACT)).isEqualTo(SetupStepStatus.DONE)
		assertThat(status(SetupStep.TERMINAL_CONFIGURE)).isEqualTo(SetupStepStatus.RUNNING)
	}

	@Test
	fun `percent does not go back when the bootstrap is retried`() {
		tracker.onTerminalProgress(unzipping(100))
		val before = tracker.snapshot().percent

		tracker.onTerminalProgress(ProgressType.Preparing)

		assertThat(tracker.snapshot().percent).isEqualTo(before)
	}

	@Test
	fun `percent stops at 99 when every entry is done`() {
		sizes.keys.forEach(tracker::finish)

		assertThat(tracker.snapshot().percent).isEqualTo(99)
	}

	@Test
	fun `templates and plugins are done only when the bundled add-ons are too`() {
		val addon = "plugins/a.cgp"
		val tracker = InstallProgressTracker(sizes + (addon to 10L))
		val status = {
			tracker
				.snapshot()
				.steps
				.single { it.step == SetupStep.TEMPLATES_AND_PLUGINS }
				.status
		}

		SetupStep.TEMPLATES_AND_PLUGINS.entries.forEach(tracker::finish)
		assertThat(status()).isEqualTo(SetupStepStatus.RUNNING)

		tracker.finish(addon)
		assertThat(status()).isEqualTo(SetupStepStatus.DONE)
	}

	private fun unzipping(bytes: Long) = ProgressType.Unzipping(filesDone = 5, fileCount = 10, bytesDone = bytes, byteCount = 100)

	private fun step(step: SetupStep) = tracker.snapshot().steps.single { it.step == step }

	private fun status(step: SetupStep) = step(step).status

	private companion object {
		const val BOOTSTRAP = AssetsInstallationHelper.BOOTSTRAP_ENTRY_NAME
	}
}
