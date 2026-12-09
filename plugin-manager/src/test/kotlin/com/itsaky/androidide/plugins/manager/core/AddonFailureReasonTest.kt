package com.itsaky.androidide.plugins.manager.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * A plugin that failed to load showed the class loader's message on the start-up bar: a class name
 * followed by every private folder the loader searched (ADFA-7383, device check).
 */
class AddonFailureReasonTest {
	private val dexMessage =
		"Didn't find class \"org.appdevforall.randomxkcd.RandomXkcdPlugin\" on path: DexPathList[[zip file " +
			"\"/data/user/0/com.itsaky.androidide/files/home/.cg/plugins/random-xkcd.cgp\"]," +
			"nativeLibraryDirectories=[/data/user/0/com.itsaky.androidide/code_cache/plugin_libs, /system/lib64]]"

	@Test
	fun `a class the plugin file lacks is named, without the folders the loader searched`() {
		val reason = addonFailureReason(ClassNotFoundException(dexMessage))

		assertThat(reason)
			.isEqualTo("Its code could not be loaded: class org.appdevforall.randomxkcd.RandomXkcdPlugin is missing.")
	}

	@Test
	fun `a missing class is found through the errors that wrap it`() {
		val reason = addonFailureReason(RuntimeException("Failed to load", ClassNotFoundException(dexMessage)))

		assertThat(reason).contains("class org.appdevforall.randomxkcd.RandomXkcdPlugin is missing")
	}

	@Test
	fun `a missing plugin API class says the plugin may need a newer Code on the Go`() {
		val reason =
			addonFailureReason(NoClassDefFoundError("Failed resolution of: Lcom/itsaky/androidide/plugins/extensions/NewThing;"))

		assertThat(reason)
			.isEqualTo("It may need a newer Code on the Go: class com.itsaky.androidide.plugins.extensions.NewThing is missing.")
	}

	@Test
	fun `a first-party plugin's own class under the plugin package is not a plugin API class`() {
		val reason =
			addonFailureReason(
				ClassNotFoundException("Didn't find class \"com.itsaky.androidide.plugins.aiagentclaude.plugin.Main\" on path: x"),
			)

		assertThat(reason)
			.isEqualTo(
				"Its code could not be loaded: class com.itsaky.androidide.plugins.aiagentclaude.plugin.Main is missing.",
			)
	}

	@Test
	fun `a missing app class outside the plugin API also says the plugin may need a newer Code on the Go`() {
		val reason =
			addonFailureReason(NoClassDefFoundError("Failed resolution of: Lcom/itsaky/androidide/eventbus/events/NewEvent;"))

		assertThat(reason).startsWith("It may need a newer Code on the Go: class com.itsaky.androidide.eventbus.events.NewEvent")
	}

	@Test
	fun `a URL keeps its host`() {
		val reason = addonFailureReason(java.io.IOException("Unable to fetch https://addons.appdevforall.org/a/b.json"))

		assertThat(reason).isEqualTo("Unable to fetch https://addons.appdevforall.org/a/b.json")
	}

	@Test
	fun `any other message keeps its first line, with each path cut to its file name`() {
		val reason =
			addonFailureReason(
				java.io.IOException("/data/user/0/com.itsaky.androidide/files/plugins/x.cgp: open failed: ENOSPC\n\tat somewhere"),
			)

		assertThat(reason).isEqualTo("x.cgp: open failed: ENOSPC")
	}

	@Test
	fun `a message with no path is kept as it is`() {
		val message = "Plugin 'X' bundles native libraries but does not declare 'native.code' permission."

		assertThat(addonFailureReason(SecurityException(message))).isEqualTo(message)
	}

	@Test
	fun `an error without a message is named by its type`() {
		assertThat(addonFailureReason(IllegalStateException())).isEqualTo("IllegalStateException")
	}
}
