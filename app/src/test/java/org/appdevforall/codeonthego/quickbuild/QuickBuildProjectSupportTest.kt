package org.appdevforall.codeonthego.quickbuild

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.resources.R
import org.junit.Test

/**
 * a plugin project's artifact is a `.cgp`, not a runnable
 * app, so Quick Build should refuse with a friendly message instead of running the
 * proxy app build into a raw Gradle failure.
 *
 * The refusals are string RESOURCES, not literals, so they localize with the rest of the IDE -
 * asserted by id here, which keeps these checks JVM-only (no Context, no Robolectric).
 */
class QuickBuildProjectSupportTest {
	@Test
	fun `plugin projects get a friendly unsupported-project message`() {
		val message = QuickBuildProjectSupport.unsupportedProjectTypeMessage(isPluginProject = true)

		assertThat(message).isEqualTo(R.string.quick_build_unsupported_plugin_project)
	}

	@Test
	fun `non-plugin projects are not blocked`() {
		val message = QuickBuildProjectSupport.unsupportedProjectTypeMessage(isPluginProject = false)

		assertThat(message).isNull()
	}

	@Test
	fun `a null entryActivity gets a friendly no-launchable-activity message, not a generic failure`() {
		// setup.json without entryActivity + a successful proxy app
		// build must surface this specific, actionable message - not the generic
		// "Quick Build proxy app build failed" a misclassification would produce.
		val message = QuickBuildProjectSupport.noLaunchableActivityMessage(entryActivity = null)

		assertThat(message).isEqualTo(R.string.quick_build_no_launchable_activity)
	}

	@Test
	fun `a project with an entry activity is not blocked`() {
		val message =
			QuickBuildProjectSupport.noLaunchableActivityMessage(
				entryActivity = "com.example.app.MainActivity",
			)

		assertThat(message).isNull()
	}

	@Test
	fun `a release variant is refused with the pick-a-debug-variant guidance`() {
		// The Gradle plugin only configures Quick Build for debuggable variants, so a release
		// selection would otherwise run a whole release build and end in "setup.json not
		// found" - which names nothing the user can act on.
		assertThat(QuickBuildProjectSupport.nonDebuggableVariantMessage("release"))
			.isEqualTo(R.string.quick_build_non_debuggable_variant)
	}

	@Test
	fun `a flavored release variant is refused too`() {
		assertThat(QuickBuildProjectSupport.nonDebuggableVariantMessage("demoRelease"))
			.isEqualTo(R.string.quick_build_non_debuggable_variant)
	}

	@Test
	fun `debug variants are not blocked`() {
		assertThat(QuickBuildProjectSupport.nonDebuggableVariantMessage("debug")).isNull()
		assertThat(QuickBuildProjectSupport.nonDebuggableVariantMessage("demoDebug")).isNull()
	}

	@Test
	fun `a custom build type is not blocked up front`() {
		// A custom build type may well be debuggable and the project model carries no flag to
		// tell, so these run the build rather than being refused on their name. Blocking them
		// would make a valid configuration unusable.
		assertThat(QuickBuildProjectSupport.nonDebuggableVariantMessage("staging")).isNull()
		assertThat(QuickBuildProjectSupport.nonDebuggableVariantMessage("demoStaging")).isNull()
	}

	@Test
	fun `gradle properties decide the opt-in as the Gradle plugin does`() =
		withDirs { root, home, _ ->
			fun enabledBy(text: String): Boolean {
				root.props(text)
				return QuickBuildProjectSupport.isSqliteDebuggerEnabled(home, listOf(root), readText = { it.readText() })
			}
			assertThat(enabledBy("org.gradle.jvmargs=-Xmx2g\ncogo.sqliteDebugger=true\n")).isTrue()
			assertThat(enabledBy("cogo.sqliteDebugger = true")).isTrue()
			assertThat(enabledBy("#cogo.sqliteDebugger=true")).isFalse()
			assertThat(enabledBy("cogo.sqliteDebugger=false")).isFalse()
			assertThat(enabledBy("cogo.sqliteDebugger=TRUE")).isFalse()
			assertThat(enabledBy("cogo.sqliteDebuggerX=true")).isFalse()
			assertThat(enabledBy("")).isFalse()
		}

	private fun withDirs(block: (root: java.io.File, home: java.io.File, module: java.io.File) -> Unit) {
		val base =
			java.nio.file.Files
				.createTempDirectory("qb-sqlite")
				.toFile()
		try {
			block(
				java.io.File(base, "root").apply { mkdirs() },
				java.io.File(base, "home").apply { mkdirs() },
				java.io.File(base, "root/app").apply { mkdirs() },
			)
		} finally {
			base.deleteRecursively()
		}
	}

	private fun java.io.File.props(text: String) = java.io.File(this, "gradle.properties").writeText(text)

	@Test
	fun `the root gradle properties file is read, a missing one is not an opt-in`() =
		withDirs { root, home, _ ->
			assertThat(QuickBuildProjectSupport.isSqliteDebuggerEnabled(home, listOf(root))).isFalse()
			root.props("cogo.sqliteDebugger=true\n")
			assertThat(QuickBuildProjectSupport.isSqliteDebuggerEnabled(home, listOf(root))).isTrue()
		}

	@Test
	fun `the Gradle user home gradle properties opts in`() =
		withDirs { root, home, module ->
			home.props("cogo.sqliteDebugger=true\n")
			assertThat(QuickBuildProjectSupport.isSqliteDebuggerEnabled(home, listOf(module, root))).isTrue()
		}

	@Test
	fun `the app module gradle properties opts in`() =
		withDirs { root, home, module ->
			module.props("cogo.sqliteDebugger=true\n")
			assertThat(QuickBuildProjectSupport.isSqliteDebuggerEnabled(home, listOf(module, root))).isTrue()
		}

	@Test
	fun `false in a higher-priority file overrides true in the root`() =
		withDirs { root, home, module ->
			root.props("cogo.sqliteDebugger=true\n")
			home.props("cogo.sqliteDebugger=false\n")
			assertThat(QuickBuildProjectSupport.isSqliteDebuggerEnabled(home, listOf(module, root))).isFalse()
		}

	@Test
	fun `the first directory that defines the property decides, nearest first`() =
		withDirs { root, home, module ->
			root.props("cogo.sqliteDebugger=true\n")
			module.props("cogo.sqliteDebugger=false\n")
			assertThat(QuickBuildProjectSupport.isSqliteDebuggerEnabled(home, listOf(module, root))).isFalse()
			assertThat(QuickBuildProjectSupport.isSqliteDebuggerEnabled(home, listOf(root, module))).isTrue()
		}

	@Test
	fun `an unreadable file is logged and treated as not set`() =
		withDirs { root, home, _ ->
			home.props("cogo.sqliteDebugger=true\n")
			val failures = mutableListOf<java.io.File>()
			val enabled =
				QuickBuildProjectSupport.isSqliteDebuggerEnabled(
					home,
					listOf(root),
					onReadFailure = { file, _ -> failures += file },
					readText = { throw java.io.IOException("denied") },
				)
			assertThat(enabled).isFalse()
			assertThat(failures).containsExactly(java.io.File(home, "gradle.properties"))
		}

	@Test
	fun `a malformed escape is logged by path and the next file decides`() =
		withDirs { root, home, _ ->
			home.props("cogo.sqliteDebugger=\\u12\n")
			root.props("cogo.sqliteDebugger=true\n")
			val failures = mutableListOf<Pair<java.io.File, Throwable>>()
			val enabled =
				QuickBuildProjectSupport.isSqliteDebuggerEnabled(
					home,
					listOf(root),
					onReadFailure = { file, error -> failures += file to error },
				)
			assertThat(enabled).isTrue()
			assertThat(failures.map { it.first }).containsExactly(java.io.File(home, "gradle.properties"))
			assertThat(failures.single().second).isInstanceOf(IllegalArgumentException::class.java)
		}

	@Test
	fun `property dirs run module, root, then parent projects nearest first`() {
		val root = java.io.File("/p")
		val dirs = QuickBuildProjectSupport.propertyDirs(root, ":group:sub:app", java.io.File("/p/group/sub/app"))

		assertThat(dirs)
			.containsExactly(
				java.io.File("/p/group/sub/app"),
				root,
				java.io.File("/p/group/sub"),
				java.io.File("/p/group"),
			).inOrder()
	}

	@Test
	fun `the root's value outranks a parent project's, as Gradle resolves it`() {
		val base =
			java.nio.file.Files
				.createTempDirectory("qb-order")
				.toFile()
		try {
			val root = base.resolve("root").apply { mkdirs() }
			val group = root.resolve("group").apply { mkdirs() }
			val module = group.resolve("app").apply { mkdirs() }
			val home = base.resolve("home").apply { mkdirs() }
			val dirs = QuickBuildProjectSupport.propertyDirs(root, ":group:app", module)

			root.props("cogo.sqliteDebugger=false\n")
			group.props("cogo.sqliteDebugger=true\n")
			assertThat(QuickBuildProjectSupport.isSqliteDebuggerEnabled(home, dirs)).isFalse()

			root.props("cogo.sqliteDebugger=true\n")
			group.props("cogo.sqliteDebugger=false\n")
			assertThat(QuickBuildProjectSupport.isSqliteDebuggerEnabled(home, dirs)).isTrue()

			module.props("cogo.sqliteDebugger=false\n")
			assertThat(QuickBuildProjectSupport.isSqliteDebuggerEnabled(home, dirs)).isFalse()

			module.resolve("gradle.properties").delete()
			root.resolve("gradle.properties").delete()
			assertThat(QuickBuildProjectSupport.isSqliteDebuggerEnabled(home, dirs)).isFalse()
			group.props("cogo.sqliteDebugger=true\n")
			assertThat(QuickBuildProjectSupport.isSqliteDebuggerEnabled(home, dirs)).isTrue()
		} finally {
			base.deleteRecursively()
		}
	}

	@Test
	fun `a parent directory from the project model wins over the default layout`() {
		val root = java.io.File("/p")
		val dirs =
			QuickBuildProjectSupport.propertyDirs(
				root,
				":group:app",
				java.io.File("/elsewhere/app"),
				mapOf(":group" to java.io.File("/elsewhere/g")),
			)

		assertThat(dirs).containsExactly(java.io.File("/elsewhere/app"), root, java.io.File("/elsewhere/g")).inOrder()
	}

	@Test
	fun `a top-level module has only itself and the root`() {
		val root = java.io.File("/p")

		assertThat(QuickBuildProjectSupport.propertyDirs(root, ":app", java.io.File("/p/app")))
			.containsExactly(java.io.File("/p/app"), root)
			.inOrder()
		assertThat(QuickBuildProjectSupport.propertyDirs(root, ":", root)).containsExactly(root)
	}
}
