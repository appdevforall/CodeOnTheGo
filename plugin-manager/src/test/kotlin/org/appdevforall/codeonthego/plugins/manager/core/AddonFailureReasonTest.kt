package org.appdevforall.codeonthego.plugins.manager.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * A plugin that failed to load showed the class loader's message on the start-up bar: a class name
 * followed by every private folder the loader searched (ADFA-7383, device check).
 */
class AddonFailureReasonTest {
	// The real sentences are string resources; these show which one was chosen, and for which class.
	private val texts =
		object : AddonFailureTexts {
			override fun missingAppClass(name: String) = "may need a newer app: $name"

			override fun missingOldAppClass(name: String) = "needs an update: $name"

			override fun missingClass(name: String) = "missing: $name"
		}

	// What the user reads: the stored reason, put in words.
	private fun reason(error: Throwable) = addonFailureText(addonFailureReason(error), texts)

	private val dexMessage =
		"Didn't find class \"org.appdevforall.randomxkcd.RandomXkcdPlugin\" on path: DexPathList[[zip file " +
			"\"/data/user/0/org.appdevforall.codeonthego/files/home/.cg/plugins/random-xkcd.cgp\"]," +
			"nativeLibraryDirectories=[/data/user/0/org.appdevforall.codeonthego/code_cache/plugin_libs, /system/lib64]]"

	@Test
	fun `a class the plugin file lacks is named, without the folders the loader searched`() {
		val reason = reason(ClassNotFoundException(dexMessage))

		assertThat(reason)
			.isEqualTo("missing: org.appdevforall.randomxkcd.RandomXkcdPlugin")
	}

	@Test
	fun `a missing class is found through the errors that wrap it`() {
		val reason = reason(RuntimeException("Failed to load", ClassNotFoundException(dexMessage)))

		assertThat(reason).isEqualTo("missing: org.appdevforall.randomxkcd.RandomXkcdPlugin")
	}

	@Test
	fun `a missing plugin API class says the plugin may need a newer Code on the Go`() {
		val reason =
			reason(NoClassDefFoundError("Failed resolution of: Lorg/appdevforall/codeonthego/plugins/extensions/NewThing;"))

		assertThat(reason)
			.isEqualTo("may need a newer app: org.appdevforall.codeonthego.plugins.extensions.NewThing")
	}

	@Test
	fun `a first-party plugin's own class under the plugin package is not a plugin API class`() {
		val reason =
			reason(
				ClassNotFoundException("Didn't find class \"org.appdevforall.codeonthego.plugins.aiagentclaude.plugin.Main\" on path: x"),
			)

		assertThat(reason)
			.isEqualTo(
				"missing: org.appdevforall.codeonthego.plugins.aiagentclaude.plugin.Main",
			)
	}

	@Test
	fun `a missing app class outside the plugin API also says the plugin may need a newer Code on the Go`() {
		val reason =
			reason(NoClassDefFoundError("Failed resolution of: Lorg/appdevforall/codeonthego/eventbus/events/NewEvent;"))

		assertThat(reason).isEqualTo("may need a newer app: org.appdevforall.codeonthego.eventbus.events.NewEvent")
	}

	// As Android's class loader reports a class it found but could not link: not found, with the reason
	// attached as a suppressed error.
	private fun notLinked(
		name: String,
		missing: String,
	) = ClassNotFoundException("Didn't find class \"$name\" on path: DexPathList[[zip file \"/data/x.cgp\"]]").apply {
		addSuppressed(
			NoClassDefFoundError("Failed resolution of: L${missing.replace('.', '/')};").apply {
				initCause(ClassNotFoundException("Didn't find class \"$missing\" on path: DexPathList[[zip file \"/data/x.cgp\"]]"))
			},
		)
	}

	@Test
	fun `a plugin built for the old plugin API needs an update`() {
		val reason = reason(notLinked("com.example.BuildAnimationPlugin", "com.itsaky.androidide.plugins.IPlugin"))

		assertThat(reason).isEqualTo("needs an update: com.itsaky.androidide.plugins.IPlugin")
	}

	@Test
	fun `the class that could not be linked is found through the errors that wrap it`() {
		val error = notLinked("com.example.Main", "com.itsaky.androidide.plugins.extensions.UIExtension")

		assertThat(reason(RuntimeException("Failed to load", error)))
			.isEqualTo("needs an update: com.itsaky.androidide.plugins.extensions.UIExtension")
	}

	@Test
	fun `a plugin built for an old class outside the plugin API needs an update`() {
		assertThat(reason(ClassNotFoundException("com.itsaky.androidide.eventbus.events.Event")))
			.isEqualTo("needs an update: com.itsaky.androidide.eventbus.events.Event")
	}

	@Test
	fun `a class in a package that kept the old name does not mean the plugin is old`() {
		assertThat(reason(ClassNotFoundException("com.itsaky.androidide.treesitter.NewThing")))
			.isEqualTo("missing: com.itsaky.androidide.treesitter.NewThing")
	}

	@Test
	fun `an old first-party plugin's own class is not an old app class`() {
		assertThat(reason(ClassNotFoundException("com.itsaky.androidide.plugins.aicore.Main")))
			.isEqualTo("missing: com.itsaky.androidide.plugins.aicore.Main")
	}

	@Test
	fun `a class that could not be linked for want of a newer API class may need a newer app`() {
		val reason = reason(notLinked("com.example.Main", "org.appdevforall.codeonthego.plugins.extensions.NewThing"))

		assertThat(reason).isEqualTo("may need a newer app: org.appdevforall.codeonthego.plugins.extensions.NewThing")
	}

	@Test
	fun `a suppressed error that names the same class changes nothing`() {
		assertThat(reason(notLinked("com.example.Main", "com.example.Main"))).isEqualTo("missing: com.example.Main")
	}

	@Test
	fun `a suppressed missing class does not replace an unrelated error`() {
		val error = java.io.IOException("open failed: ENOSPC").apply { addSuppressed(ClassNotFoundException("com.example.Main")) }

		assertThat(reason(error)).isEqualTo("open failed: ENOSPC")
	}

	@Test
	fun `errors that are each other's cause do not loop`() {
		val first = ClassNotFoundException("com.example.A")
		val second = RuntimeException("wrapped", first)
		first.addSuppressed(second)

		assertThat(reason(second)).isEqualTo("missing: com.example.A")
	}

	@Test
	fun `a URL keeps its host`() {
		val reason = reason(java.io.IOException("Unable to fetch https://addons.appdevforall.org/a/b.json"))

		assertThat(reason).isEqualTo("Unable to fetch https://addons.appdevforall.org/a/b.json")
	}

	@Test
	fun `a URL keeps its whole path, even after a dash`() {
		val url = "https://addons.appdevforall.org/releases-/v1/plugin.cgp"

		assertThat(reason(java.io.IOException("Unable to fetch $url"))).isEqualTo("Unable to fetch $url")
	}

	@Test
	fun `a path through folders with spaces is cut to its file name`() {
		val reason = reason(java.io.IOException("/storage/emulated/0/My Plugins/cache/x.cgp: open failed: EACCES"))

		assertThat(reason).isEqualTo("x.cgp: open failed: EACCES")
	}

	@Test
	fun `two paths separated by words stay two paths`() {
		val reason = reason(java.io.IOException("cannot move /data/a/x.cgp to /data/b/y.cgp"))

		assertThat(reason).isEqualTo("cannot move x.cgp to y.cgp")
	}

	@Test
	fun `any other message keeps its first line, with each path cut to its file name`() {
		val reason =
			reason(
				java.io.IOException("/data/user/0/org.appdevforall.codeonthego/files/plugins/x.cgp: open failed: ENOSPC\n\tat somewhere"),
			)

		assertThat(reason).isEqualTo("x.cgp: open failed: ENOSPC")
	}

	@Test
	fun `a message with no path is kept as it is`() {
		val message = "Plugin 'X' bundles native libraries but does not declare 'native.code' permission."

		assertThat(reason(SecurityException(message))).isEqualTo(message)
	}

	@Test
	fun `an error without a message is named by its type`() {
		assertThat(reason(IllegalStateException())).isEqualTo("IllegalStateException")
	}

	@Test
	fun `a stored reason holds no sentence, so the screen that shows it picks the language`() {
		val stored = addonFailureReason(ClassNotFoundException(dexMessage))
		val spanish =
			object : AddonFailureTexts {
				override fun missingAppClass(name: String) = "puede necesitar una app nueva: $name"

				override fun missingOldAppClass(name: String) = "necesita una actualización: $name"

				override fun missingClass(name: String) = "falta: $name"
			}

		assertThat(stored).doesNotContain("missing: ")
		assertThat(addonFailureText(stored, spanish)).isEqualTo("falta: org.appdevforall.randomxkcd.RandomXkcdPlugin")
	}

	@Test
	fun `a stored reason without a missing class is shown as it is`() {
		assertThat(addonFailureText("x.cgp: open failed: ENOSPC", texts)).isEqualTo("x.cgp: open failed: ENOSPC")
	}

	@Test
	fun `a file URL is cut to its file name`() {
		val reason = reason(java.io.IOException("Unable to open file:///data/user/0/org.appdevforall.codeonthego/files/plugins/x.cgp"))

		assertThat(reason).isEqualTo("Unable to open x.cgp")
	}

	@Test
	fun `a jar entry keeps the plugin file's name and the entry`() {
		val reason =
			reason(
				java.io.IOException("jar:file:/data/user/0/org.appdevforall.codeonthego/files/plugins/x.cgp!/plugin.json not found"),
			)

		assertThat(reason).isEqualTo("x.cgp!/plugin.json not found")
	}

	@Test
	fun `every path in a colon-separated list is cut to its file name`() {
		val reason = reason(java.io.IOException("classpath /data/app/a/x.apk:/data/user/0/b/y.apk"))

		assertThat(reason).isEqualTo("classpath x.apk:y.apk")
	}

	@Test
	fun `words after a file name are not taken for a folder`() {
		val reason = reason(java.util.zip.ZipException("File /data/user/0/a/x.cgp is not a valid zip/jar file"))

		assertThat(reason).isEqualTo("File x.cgp is not a valid zip/jar file")
	}

	@Test
	fun `a relative path after words is not joined to the path before it`() {
		val reason = reason(java.io.IOException("copy /data/user/0/a/x.cgp to dir/y.cgp"))

		assertThat(reason).isEqualTo("copy x.cgp to dir/y.cgp")
	}

	@Test
	fun `a content URI is kept whole`() {
		val uri = "content://com.android.providers.downloads.documents/document/42"

		assertThat(reason(java.io.IOException("Unable to read $uri"))).isEqualTo("Unable to read $uri")
	}
}
