package org.appdevforall.codeonthego.repositories

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.plugins.manager.core.PluginBuildFiles
import org.appdevforall.codeonthego.plugins.manager.core.PluginManager
import org.appdevforall.codeonthego.plugins.manager.core.PluginValidation
import org.appdevforall.codeonthego.plugins.manager.loaders.PluginManifest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException

/**
 * Each plugin build is installed under a name of its own. Android caches a plugin's resources and
 * assets by path, so a build installed at the previous build's path read the previous build's
 * assets until the app restarted (ADFA-7160).
 */
@RunWith(RobolectricTestRunner::class)
class PluginRepositoryImplInstallTest {
	@get:Rule
	val temp = TemporaryFolder()

	@Test
	fun aBuildIsInstalledUnderItsContentHash() =
		runTest {
			val pluginsDir = temp.newFolder("plugins")
			val build = temp.newFile("incoming.cgp").apply { writeText("build A") }
			val expected = "${PluginBuildFiles.fileStem(ID, build)}.cgp"
			var loaded = false
			var recorded = 0
			val manager =
				mockk<PluginManager>(relaxed = true) {
					every { getPluginValidation(any()) } returns
						Result.success(
							PluginValidation(
								manifest = PluginManifest(ID, "Example", "1.0", "", "", "Main", "1.0"),
								isDebug = false,
								iconDayEntryExists = false,
								iconNightEntryExists = false,
							),
						)
					// The install swaps the file inside the load lock, and refuses while the old build is loaded.
					coEvery { whileNotLoading<Any?>(any()) } coAnswers { firstArg<suspend () -> Any?>()() }
					// Both overloads load, so only the recorded count tells which one ran.
					coEvery { loadPlugins() } answers { loaded = true }
					coEvery { loadPlugins(any()) } coAnswers {
						loaded = true
						firstArg<suspend () -> Unit>()()
					}
					every { getPlugin(ID) } answers { if (loaded) mockk() else null }
				}

			PluginRepositoryImpl({ manager }, pluginsDir, recordLoadFailures = { recorded++ })
				.installPluginFromFile(build)
				.getOrThrow()

			assertThat(pluginsDir.list()!!.toList()).containsExactly(expected)
			// ADFA-7383: the error bar stops naming a plugin once a fixed build loads.
			assertThat(recorded).isEqualTo(1)
		}

	@Test
	fun aBuildThatFailsToLoadLeavesNoFailureBehindOnceNoFileIsLeft() =
		runTest {
			// The old build was uninstalled and the new one deleted, so the bar must not name the plugin.
			assertThat(forgottenWhenTheBuildFailsToLoad(fileLeft = false)).containsExactly(ID)
			// An old build that could not be deleted loads again, so its failure stays.
			assertThat(forgottenWhenTheBuildFailsToLoad(fileLeft = true)).isEmpty()
		}

	private suspend fun forgottenWhenTheBuildFailsToLoad(fileLeft: Boolean): List<String> {
		val build = temp.newFolder().resolve("incoming.cgp").apply { writeText("broken build") }
		val forgotten = mutableListOf<String>()
		val events = mutableListOf<String>()
		var failure: String? = LOAD_ERROR
		val manager =
			mockk<PluginManager>(relaxed = true) {
				every { getPluginValidation(any()) } returns validation()
				coEvery { whileNotLoading<Any?>(any()) } coAnswers { firstArg<suspend () -> Any?>()() }
				coEvery { loadPlugins(any()) } coAnswers {
					events += "lock"
					firstArg<suspend () -> Unit>()()
					events += "unlock"
				}
				every { getPlugin(ID) } returns null
				// Like the real manager: the error is gone once the failure is forgotten.
				every { getLoadError(ID) } answers { failure }
				every { forgetLoadFailureWithoutFile(ID) } answers {
					events += "forget"
					if (!fileLeft) failure = null
					!fileLeft
				}
			}

		val result =
			PluginRepositoryImpl(
				{ manager },
				temp.newFolder(),
				recordLoadFailures = { events += "record" },
				forgetLoadFailure = { forgotten += it },
			).installPluginFromFile(build)

		// Under the lock and before the record: a load in between, or the record itself, would keep
		// the deleted build's failure.
		assertWithMessage("the clean-up of a build that failed to load did not run under the load lock before the record")
			.that(events)
			.containsExactly("lock", "forget", "record", "unlock")
			.inOrder()
		assertWithMessage("the install error does not say why the build failed to load")
			.that(result.exceptionOrNull()?.message)
			.isEqualTo(LOAD_ERROR)
		return forgotten
	}

	@Test
	fun aCopyThatFailsLeavesNoFailureBehindOnceNoFileIsLeft() =
		runTest {
			assertThat(forgottenWhenTheCopyFails(fileLeft = false)).containsExactly(ID)
			// An old build that could not be deleted loads again, so whatever the bar says about it holds.
			assertThat(forgottenWhenTheCopyFails(fileLeft = true)).isEmpty()
		}

	private suspend fun forgottenWhenTheCopyFails(fileLeft: Boolean): List<String> {
		val pluginsDir = temp.newFolder()
		val build = temp.newFolder().resolve("incoming.cgp").apply { writeText("build B") }
		// A non-empty directory where the build goes, so the copy cannot replace it.
		File(pluginsDir, "${PluginBuildFiles.fileStem(ID, build)}.cgp").apply { mkdirs() }.resolve("blocker").writeText("")
		val forgotten = mutableListOf<String>()
		val manager =
			mockk<PluginManager>(relaxed = true) {
				every { getPluginValidation(any()) } returns validation()
				coEvery { whileNotLoading<Any?>(any()) } coAnswers { firstArg<suspend () -> Any?>()() }
				every { getPlugin(ID) } returns null
				every { forgetLoadFailureWithoutFile(ID) } returns !fileLeft
			}

		val result =
			PluginRepositoryImpl({ manager }, pluginsDir, forgetLoadFailure = { forgotten += it })
				.installPluginFromFile(build)

		assertThat(result.isFailure).isTrue()
		return forgotten
	}

	@Test
	fun aCopyCutShortLeavesNoPartialFileBehind() =
		runTest {
			val pluginsDir = temp.newFolder()
			val build = temp.newFolder().resolve("incoming.cgp").apply { writeText("build C") }
			var filesAtCheck: List<String>? = null
			val manager =
				mockk<PluginManager>(relaxed = true) {
					every { getPluginValidation(any()) } returns validation()
					coEvery { whileNotLoading<Any?>(any()) } coAnswers { firstArg<suspend () -> Any?>()() }
					every { getPlugin(ID) } returns null
					// The real check reads plugin IDs, so it can't see a copy cut short. Only what is left counts.
					every { forgetLoadFailureWithoutFile(ID) } answers {
						filesAtCheck = pluginsDir.list()!!.toList()
						true
					}
				}

			mockkStatic("kotlin.io.FilesKt__UtilsKt")
			val result =
				try {
					every { build.copyTo(any(), any(), any()) } answers {
						secondArg<File>().writeText("build")
						throw IOException("No space left on device")
					}
					PluginRepositoryImpl({ manager }, pluginsDir).installPluginFromFile(build)
				} finally {
					unmockkStatic("kotlin.io.FilesKt__UtilsKt")
				}

			assertThat(result.isFailure).isTrue()
			assertWithMessage("a copy cut short was left when the failure was forgotten")
				.that(filesAtCheck)
				.isEmpty()
			assertThat(pluginsDir.list()!!.toList()).isEmpty()
		}

	private fun validation() =
		Result.success(
			PluginValidation(
				manifest = PluginManifest(ID, "Example", "1.0", "", "", "Main", "1.0"),
				isDebug = false,
				iconDayEntryExists = false,
				iconNightEntryExists = false,
			),
		)

	@Test
	fun aReloadRecordsTheLoadFailures() =
		runTest {
			var recorded = 0
			val manager =
				mockk<PluginManager>(relaxed = true) {
					coEvery { loadPlugins(any()) } coAnswers { firstArg<suspend () -> Unit>()() }
				}

			PluginRepositoryImpl({ manager }, temp.newFolder("plugins"), recordLoadFailures = { recorded++ })
				.reloadPlugins()
				.getOrThrow()

			assertThat(recorded).isEqualTo(1)
		}

	@Test
	fun anUninstallForgetsTheLoadFailureOfAPluginItRemoved() =
		runTest {
			val forgotten = mutableListOf<String>()
			val manager =
				mockk<PluginManager>(relaxed = true) {
					coEvery { whileNotLoading<Any?>(any()) } coAnswers { firstArg<suspend () -> Any?>()() }
					every { uninstallPlugin(ID) } returns true
					every { uninstallPlugin(OTHER) } returns false
				}
			val repository = PluginRepositoryImpl({ manager }, temp.newFolder("plugins"), forgetLoadFailure = { forgotten += it })

			repository.uninstallPlugin(ID).getOrThrow()
			repository.uninstallPlugin(OTHER).getOrThrow()

			assertThat(forgotten).containsExactly(ID)
		}

	@Test
	fun turningAPluginOnRecordsTheLoadFailuresAfterItUnderTheLock() =
		runTest {
			val calls = mutableListOf<String>()
			val manager =
				mockk<PluginManager>(relaxed = true) {
					coEvery { whileNotLoading<Any?>(any()) } coAnswers {
						calls += "lock"
						firstArg<suspend () -> Any?>()().also { calls += "unlock" }
					}
					every { enablePlugin(ID) } answers {
						calls += "enable"
						true
					}
				}

			val enabled =
				PluginRepositoryImpl({ manager }, temp.newFolder("plugins"), recordLoadFailures = { calls += "record" })
					.enablePlugin(ID)
					.getOrThrow()

			assertThat(enabled).isTrue()
			// Enabling activates the plugin, which clears or replaces the failure the bar shows for it.
			assertThat(calls).containsExactly("enable", "lock", "record", "unlock").inOrder()
		}

	@Test
	fun turningAPluginOnRethrowsACancelledWaitForTheLock() =
		runTest {
			val manager =
				mockk<PluginManager>(relaxed = true) {
					every { enablePlugin(ID) } returns true
					coEvery { whileNotLoading<Any?>(any()) } throws CancellationException("screen closed")
				}
			val repository = PluginRepositoryImpl({ manager }, temp.newFolder("plugins"), recordLoadFailures = {})

			// The plugin is on, so a Result.failure would report a failed enable.
			val thrown = runCatching { repository.enablePlugin(ID) }.exceptionOrNull()

			assertThat(thrown).isInstanceOf(CancellationException::class.java)
		}

	private companion object {
		const val ID = "org.example.plugin"
		const val OTHER = "org.example.other"
		const val LOAD_ERROR = "activate() failed"
	}
}
