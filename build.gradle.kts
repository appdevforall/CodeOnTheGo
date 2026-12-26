/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

@file:Suppress("UnstableApiUsage")

import com.diffplug.spotless.LineEnding
import com.diffplug.spotless.extra.wtp.EclipseWtpFormatterStep
import com.itsaky.androidide.build.config.BuildConfig
import com.itsaky.androidide.build.config.FDroidConfig
import com.itsaky.androidide.build.config.publishingVersion
import com.itsaky.androidide.build.maven.renameFilesToModuleUrls
import com.itsaky.androidide.plugins.AndroidIDEPlugin
import com.itsaky.androidide.plugins.conf.configureAndroidModule
import com.itsaky.androidide.plugins.conf.configureJavaModule
import com.itsaky.androidide.plugins.conf.configureMavenPublish
import org.gradle.api.logging.Logger
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

plugins {
	id("build-logic.root-project")
	alias(libs.plugins.android.application) apply false
	alias(libs.plugins.android.library) apply false
	alias(libs.plugins.kotlin.jvm) apply false
	alias(libs.plugins.android.legacy.kapt) apply false
	alias(libs.plugins.kotlin.kapt) apply false
	alias(libs.plugins.kotlin.parcelize) apply false
	alias(libs.plugins.androidx.navigation.safeargs) apply false
	alias(libs.plugins.maven.publish) apply false
	alias(libs.plugins.gradle.publish) apply false
	alias(libs.plugins.rikka.autoresconfig) apply false
	alias(libs.plugins.rikka.refine) apply false
	alias(libs.plugins.google.protobuf) apply false
	alias(libs.plugins.spotless)
	alias(libs.plugins.sonarqube)
	id("jacoco")
}

jacoco {
	toolVersion = "0.8.11"
}

// `jacocoAggregateReport` dependsOn every subproject's `testV8DebugUnitTest` and `sonarqube`
// dependsOn that, so a hard test failure skips both - even under `--continue` - and the analysis
// run uploads an empty coverage artifact with no Sonar analysis at all. That, not any individual
// module's broken suite, is the only reason `ignoreFailures` exists here: keep test failures
// non-fatal when the analysis chain is what was asked for, and let every ordinary build gate on them.
val analysisRun =
	gradle.startParameter.taskNames.any {
		it.substringAfterLast(':') in setOf("sonar", "sonarqube", "jacocoAggregateReport")
	}

subprojects {
	plugins.apply("jacoco")

	extensions.configure<JacocoPluginExtension> {
		toolVersion = "0.8.11"
	}

	// Always load the F-Droid config
	FDroidConfig.load(project)

	tasks.withType<Test> {
		ignoreFailures = analysisRun

		// Gradle's default test-worker heap is 512m, too small for the Robolectric +
		// Kotlin Analysis API suites (:lsp:kotlin peaks near 240m and keeps growing).
		// Keep it explicit so the suites fail on a real regression, not on the default.
		maxHeapSize = "1g"

		// Backstop: kill any individual Test task that runs longer than 10 minutes.
		// Prevents a single hung test JVM (e.g. the Tooling API child) from burning
		// the entire CI job budget.
		timeout.set(Duration.ofMinutes(10))

		// A test worker's default working dir is the module directory, so an unpathed
		// -XX:+HeapDumpOnOutOfMemoryError drops a heap dump of up to maxHeapSize into the source
		// tree, untracked and not gitignored. Keep dumps under build/ instead, one per task.
		val heapDumpFile =
			layout.buildDirectory
				.file("test-heapdumps/$name.hprof")
				.get()
				.asFile
		doFirst { heapDumpFile.parentFile.mkdirs() }

		// JPMS opens required by the unit-test stack on JDK 17+:
		//   - jdk.unsupported/sun.misc: HiddenApiBypass.<clinit> reflectively
		//     resolves sun.misc.Unsafe; without this the IDEApplication
		//     static initializer fails and poisons every Robolectric test.
		//   - java.base/java.lang(.reflect): Mockito's field injector calls
		//     setAccessible on java.lang.Class fields.
		//   - java.base/java.io, java.util: needed by Robolectric/Gradle worker
		//     reflection in the same test JVM.
		//   - java.base/java.util.concurrent: the embedded IntelliJ scheduler
		//     reflectively reads FutureTask.callable; without this its periodic
		//     thread dies, disabling the cancellation poll that makes the Kotlin
		//     Analysis API interruptible mid-`analyze`.
		jvmArgs(
			"--add-opens=java.base/java.lang=ALL-UNNAMED",
			"--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
			"--add-opens=java.base/java.io=ALL-UNNAMED",
			"--add-opens=java.base/java.util=ALL-UNNAMED",
			"--add-opens=java.base/java.util.concurrent=ALL-UNNAMED",
			"--add-opens=jdk.unsupported/sun.misc=ALL-UNNAMED",
			// An OutOfMemoryError inside a test deadlocks Gradle's TestWorker: the
			// OOM unwinds the runQueue.take() loop, whose finally needs the TestWorker
			// monitor that the in-flight stop() already holds while blocked on
			// runQueue.put() (capacity 1). The worker then never exits and the build
			// hangs. Exiting on the first OOM turns that hang into a task failure.
			"-XX:+ExitOnOutOfMemoryError",
			"-XX:+HeapDumpOnOutOfMemoryError",
			"-XX:HeapDumpPath=${heapDumpFile.absolutePath}",
		)

		// Attach jacoco agent
		extensions.configure<JacocoTaskExtension> {
			isIncludeNoLocationClasses = true
			excludes = listOf("jdk.internal.*")
		}
	}

	afterEvaluate {
		apply {
			plugin(AndroidIDEPlugin::class.java)
		}
	}
}

spotless {
	ratchetFrom = "origin/stage"

	// Common directories to exclude
	// These mainly contain module that are external and huge, but are built from source
	val commonTargetExcludes =
		arrayOf(
			"composite-builds/build-deps/java-compiler/**/*",
			"composite-builds/build-deps/jaxp/**/*",
			"composite-builds/build-deps/jdk-compiler/**/*",
			"composite-builds/build-deps/jdk-jdeps/**/*",
			"composite-builds/build-deps/jdt/**/*",
			"composite-builds/build-login/properties-parser/**/*",
			"eventbus/**/*",
			"LayoutEditor/**/*",
			"subprojects/aaptcompiler/src/*/java/com/android/**/*",
			"subprojects/builder-model-impl/src/*/java/com/android/**/*",
			"subprojects/flashbar/**/*",
			"subprojects/pebble/src/main/java/io/pebbletemplates/**/*",
			// Vendored from requery's release by vendor.sh, which checks it is unchanged (ADFA-7451)
			"subprojects/sqlite-android/upstream/**/*",
			"subprojects/xml-dom/**/*",
			"termux/**/*",
		)

	// Dirs to PRUNE during the walk. Passing a fileTree to target() bypasses
	// Spotless's auto-prune of .git/.gradle/build, so restore them. flox is the
	// ADFA-4816 fix: its /nix/store symlinks (millions of files) made
	// spotlessCheck take 12+ minutes.
	// The pattern must match the directory node itself, because Gradle prunes a subtree only then;
	// `dir/**` matches the contents instead and forces a descend-and-filter. Bare names are
	// root-anchored: "flox" prunes only rootDir/flox, so anything that has to match at depth needs
	// the `**/` prefix the three entries below carry. Dropping it -- reading "**/.gradle" as
	// equivalent to ".gradle" -- would stop pruning every per-project cache dir and bring back the
	// ADFA-4816 12-minute spotlessCheck.
	val traversalExcludes =
		arrayOf(
			"flox",
			"**/.flox",
			"**/.git",
			"**/.gradle",
		)

	// Gradle build-output dirs (root + subprojects), relative to rootDir. Not
	// "**/build": source packages named `build` exist (e.g.
	// app/src/main/java/.../actions/build) and would be dropped.
	val buildOutputExcludes =
		allprojects
			.map {
				it.layout.buildDirectory
					.get()
					.asFile
					.relativeTo(rootDir)
					.invariantSeparatorsPath
			}.filter { it.isNotEmpty() && !it.startsWith("..") }
			.toTypedArray()

	// Target tree with the shared excludes applied; format-specific ones go in
	// extraExcludes.
	fun spotlessTarget(
		vararg includes: String,
		extraExcludes: Array<String> = emptyArray(),
	) = fileTree(rootDir) {
		include(*includes)
		exclude(*commonTargetExcludes)
		exclude(*traversalExcludes)
		exclude(*buildOutputExcludes)
		exclude(*extraExcludes)
	}

	// ALWAYS use line feeds (LF -- '\n')
	lineEndings = LineEnding.UNIX

	java {
		eclipse()
			.configFile("spotless.eclipse-java.xml")
			// Sort member variables in the following order
			//   SF,SI,SM,F,I,C,M,T = Static Fields, Static Initializers, Static Methods, Fields, Initializers, Constructors, Methods, (Nested) Types
			.sortMembersEnabled(true)
			.sortMembersOrder("SF,SI,SM,F,I,C,M,T")
			// Disable field sorting
			// some fields reference other fields of the same class, which can cause compilation
			// errors if re-ordered
			.sortMembersDoNotSortFields(true)
			// Sort members based on their visibility in the following order
			//   B,R,D,V = Public, Protected, Package, Private
			.sortMembersVisibilityOrderEnabled(true)
			.sortMembersVisibilityOrder("B,R,D,V")

		// use tabs
		leadingSpacesToTabs()
		trimTrailingWhitespace()
		endWithNewline()

		// enable import ordering
		importOrder()

		removeUnusedImports()
		forbidWildcardImports()

		// Fix lambda formatting. Built-in replace() steps are equality-stable, so
		// spotlessJava stays cacheable/up-to-date; a custom FormatterFunc is not and
		// forces the Java format to re-run on every build.
		replace("Lambda fix paren", "} )", "})")
		replace("Lambda fix comma", "} ,", "},")

		target(spotlessTarget("**/src/*/java/**/*.java"))
	}

	kotlin {
		// compose-rules ruleset validates @Composable naming/conventions so we can enable
		// PascalCase Composables (see ktlint_function_naming_ignore_when_annotated_with in .editorconfig)
		val composeRulesKtlint =
			libs.compose.rules.ktlint
				.get()
		ktlint().customRuleSets(listOf("${composeRulesKtlint.module}:${composeRulesKtlint.version}"))
		leadingSpacesToTabs()
		trimTrailingWhitespace()
		endWithNewline()

		target(
			spotlessTarget(
				"**/src/*/java/**/*.kt",
				"**/src/*/kotlin/**/*.kt",
			),
		)

		suppressLintsFor {
			// suppress the 'file name <some-file> should conform PascalCase' errors
			step = "ktlint"
			shortCode = "standard:filename"
		}
	}

	kotlinGradle {
		ktlint()
		leadingSpacesToTabs()
		trimTrailingWhitespace()
		endWithNewline()

		target(spotlessTarget("**/*.gradle.kts"))
	}

	format("xml") {
		eclipseWtp(EclipseWtpFormatterStep.XML)
			.configFile("spotless.eclipse-xml.prefs")

		leadingSpacesToTabs()
		trimTrailingWhitespace()
		endWithNewline()

		// Eclipse WTP splits strings.xml entries across lines, so exclude it. LSP test
		// fixtures (testing/resources/test-project/**/*_template.xml) embed an
		// "@@cursor@@" marker inside attribute-like text; the formatter splits it
		// across lines too, breaking the marker lookup, so exclude those as well.
		target(
			spotlessTarget(
				"**/src/*/res/**/*.xml",
				extraExcludes =
					arrayOf(
						"**/src/*/res/values*/strings.xml",
						"testing/resources/test-project/**/*_template.xml",
					),
			),
		)
	}

	format("misc") {
		leadingSpacesToTabs()
		trimTrailingWhitespace()
		endWithNewline()

		// Only .gitignore; `.gradle` is a cache dir, pruned via traversalExcludes.
		target(spotlessTarget("**/.gitignore"))
	}

	shell {
		leadingSpacesToTabs()
		trimTrailingWhitespace()
		endWithNewline()

		target(
			".githooks/**/*",
			"scripts/**/*",
		)
		targetExclude("scripts/debug-keystore/adfa-keystore.jks")
	}
}

allprojects {
	project.group = BuildConfig.PACKAGE_NAME
	project.version = rootProject.version

	plugins.withId("com.android.application") {
		configureAndroidModule(libs.androidx.libDesugaring)
	}

	plugins.withId("com.android.library") {
		configureAndroidModule(libs.androidx.libDesugaring)
	}

	plugins.withId("java-library") {
		configureJavaModule()
	}

	plugins.withId("com.vanniktech.maven.publish.base") {
		configureMavenPublish()
	}

	plugins.withId("com.gradle.plugin-publish") {
		configure<GradlePluginDevelopmentExtension> {
			version = project.publishingVersion
		}
	}

	tasks.withType<KotlinCompile>().configureEach {
		compilerOptions.jvmTarget.set(JvmTarget.fromTarget(BuildConfig.JAVA_VERSION.majorVersion))
	}
}

tasks.named<Delete>("clean") {
	doLast {
		delete(rootProject.layout.buildDirectory)
	}
}

sonar {
	properties {
		val binaries =
			subprojects.flatMap { subproj ->
				val dirs =
					listOf(
						subproj.layout.buildDirectory
							.dir("classes/java/main")
							.get()
							.asFile,
						subproj.layout.buildDirectory
							.dir("classes/kotlin/main")
							.get()
							.asFile,
						subproj.layout.buildDirectory
							.dir("intermediates/javac/v8Debug/classes")
							.get()
							.asFile,
						subproj.layout.buildDirectory
							.dir("tmp/kotlin-classes/v8Debug")
							.get()
							.asFile,
					)

				// include directories that actually exist
				dirs.filter { it.exists() }.map { it.absolutePath }
			}

		property("sonar.java.binaries", binaries.joinToString(","))

		property("sonar.c.file.suffixes", "-")
		property("sonar.cpp.file.suffixes", "-")
		property("sonar.objc.file.suffixes", "-")

		property(
			"sonar.coverage.jacoco.xmlReportPaths",
			project.layout.buildDirectory
				.dir("reports/jacoco/jacocoAggregateReport/jacocoAggregateReport.xml")
				.get()
				.asFile.absolutePath,
		)

		property("sonar.host.url", "https://sonarcloud.io")
		property("sonar.projectKey", "appdevforall_CodeOnTheGo")
		property("sonar.organization", "app-dev-for-all")
		property("sonar.androidVariant", "v8Debug")
		property("sonar.token", System.getenv("SONAR_TOKEN"))

		// The Sonar Android sensor auto-scans every Android module for a
		// lint XML at the standard AGP path and emits "Unable to import"
		// for each module where lint never ran (~57 warnings, because the
		// analyze workflow uses `-x lint`).  Pin the property to a single
		// empty-but-valid report so the sensor finds something and the
		// auto-scan never runs.  See :generateEmptySonarLintReport below.
		property(
			"sonar.androidLint.reportPaths",
			project.layout.buildDirectory
				.file("reports/sonar/empty-lint-report.xml")
				.get()
				.asFile.absolutePath,
		)
	}
}

val generateEmptySonarLintReport by tasks.registering {
	val output = project.layout.buildDirectory.file("reports/sonar/empty-lint-report.xml")
	outputs.file(output)
	doLast {
		val file = output.get().asFile
		file.parentFile.mkdirs()
		file.writeText(
			"""<?xml version="1.0" encoding="UTF-8"?>
			|<issues format="6" by="empty-placeholder"></issues>
			|
			""".trimMargin(),
		)
	}
}

tasks.named("sonarqube") {
	dependsOn("jacocoAggregateReport", generateEmptySonarLintReport)
}

tasks.register<JacocoReport>("jacocoAggregateReport") {
	val excludedProjects = emptySet<String>()

	// (variant directory, unit-test task) pairs, v8 first so a flavored module keeps using it. Two
	// entries because the module set is not uniform: every flavored module builds `v8Debug`, but a
	// flavorless one such as `:plugin-api` only builds `debug`. Collecting the v8 names alone dropped
	// such a module from this report silently - `mapNotNull` returned nothing for it, so its tests
	// never ran here and its classes counted for nothing.
	val coverageVariants =
		listOf(
			"v8Debug" to "testV8DebugUnitTest",
			"debug" to "testDebugUnitTest",
		)

	// One unit-test task per subproject, not one per variant: a module has only ever one of these.
	dependsOn(
		subprojects
			.filterNot { it.name in excludedProjects }
			.mapNotNull { subproj ->
				coverageVariants.firstNotNullOfOrNull { (_, task) -> subproj.tasks.findByName(task) }
			},
	)

	reports {
		xml.required.set(true)
		html.required.set(true)
	}

	val fileFilter =
		listOf(
			"**/R.class",
			"**/R$*.class",
			"**/BuildConfig.*",
			"**/Manifest*.*",
			"**/*Test*.*",
		)

	// Kotlin and java class directories, for each variant a module might have built. Absent
	// directories contribute nothing, so listing both shapes per module is safe.
	val classDirs =
		subprojects
			.filterNot { it.name in excludedProjects }
			.flatMap { subproj ->
				coverageVariants.flatMap { (variant, _) ->
					listOf(
						fileTree(subproj.layout.buildDirectory.dir("tmp/kotlin-classes/$variant")) {
							exclude(fileFilter)
						},
						fileTree(subproj.layout.buildDirectory.dir("tmp/kotlin-classes/${variant}UnitTest")) {
							exclude(fileFilter)
						},
						fileTree(subproj.layout.buildDirectory.dir("classes/java/$variant")) {
							exclude(fileFilter)
						},
						fileTree(subproj.layout.buildDirectory.dir("intermediates/javac/${variant}UnitTest/classes")) {
							exclude(fileFilter)
						},
					)
				}
			}

	// Untouched on purpose, though it names only `src/main/java` while nine modules keep sources under
	// `src/main/kotlin`: this property is inert for this task. Emptying it outright still renders full
	// Kotlin source in the HTML and leaves the XML byte-identical, so adding the Kotlin roots here
	// buys nothing. Measured, not assumed - do not "fix" it without re-measuring.
	val sourceDirs =
		subprojects
			.filterNot { it.name in excludedProjects }
			.map { it.file("src/main/java") }

	// Collect execution data (.exec files), for each variant a module might have run.
	val execFiles =
		subprojects
			.filterNot { it.name in excludedProjects }
			.flatMap { subproj ->
				coverageVariants.map { (variant, task) ->
					subproj.layout.buildDirectory.file(
						"outputs/unit_test_code_coverage/${variant}UnitTest/$task.exec",
					)
				}
			}

	classDirectories.setFrom(classDirs)
	sourceDirectories.setFrom(sourceDirs)
	executionData.setFrom(execFiles)
}

// ADFA-7451: CoGo's own databases open through :cogo-sqlite, our SQLite build, never the phone's.
// This fails the build when first-party code outside tests names android.database.sqlite, or calls
// openOrCreateDatabase or FrameworkSQLiteOpenHelperFactory, outside the list below. Its exception
// classes are allowed: our SQLite throws them too. The scan is line by line, so a comment naming
// one of these fails too. Room databases are not seen here, because Room reaches Android's SQLite
// through its default factory, not an import.
val androidSQLiteAllowedFiles =
	setOf(
		// The one place that chooses between our SQLite and, for Robolectric's unit tests, Android's
		"cogo-sqlite/src/main/kotlin/org/appdevforall/codeonthego/sqlite/CoGoSQLite.kt",
		// documentation.db and its readers move in a later ADFA-7451 pull request; WebServer.kt also
		// reads RecentProject_database, which moves in the last one.
		"app/src/main/java/org/appdevforall/codeonthego/localWebServer/WebServer.kt",
		"common/src/main/java/org/appdevforall/codeonthego/documentation/ContentBlocks.kt",
		"common/src/main/java/org/appdevforall/codeonthego/documentation/DatabaseTemplateLoader.kt",
		"common/src/main/java/org/appdevforall/codeonthego/documentation/DocumentationContentSource.kt",
		"common/src/main/java/org/appdevforall/codeonthego/utils/DatabaseVersionResolver.kt",
		"common/src/main/java/org/appdevforall/codeonthego/utils/DocumentationCompression.kt",
		"idetooltips/src/main/java/org/appdevforall/codeonthego/idetooltips/ToolTipManager.kt",
		"idetooltips/src/main/java/org/appdevforall/codeonthego/idetooltips/TooltipQuery.kt",
		"plugin-manager/src/main/kotlin/org/appdevforall/codeonthego/plugins/manager/documentation/ExtensionToContentTypeResolver.kt",
		"plugin-manager/src/main/kotlin/org/appdevforall/codeonthego/plugins/manager/documentation/PluginDocumentationManager.kt",
		"plugin-manager/src/main/kotlin/org/appdevforall/codeonthego/plugins/manager/documentation/PluginTooltipTables.kt",
		// Not CoGo's databases (ADFA-7138): the runtime is injected into apps built with CoGo, which
		// have no :cogo-sqlite, and the rewriter only matches openOrCreateDatabase calls in their bytecode.
		"subprojects/sqlite-rewrite-runtime/src/main/java/org/appdevforall/sqliterewrite/SqliteRewriteRuntime.java",
		"gradle-plugin/src/main/java/org/appdevforall/codeonthego/gradle/sqlite/SqliteRewriter.kt",
	)

val checkAndroidSQLiteUses by tasks.registering {
	group = "verification"
	description = "Fails if first-party code uses Android's SQLite instead of :cogo-sqlite (ADFA-7451)."
	// Every source set but the tests' (main, debug, release, v7, v8, testFixtures, ...). requery's
	// own sources are the one place that must use Android's SQLite types.
	val mainSources =
		allprojects
			.filter { it.path != ":subprojects:sqlite-android" }
			.map { p ->
				fileTree(p.layout.projectDirectory.dir("src")) {
					include("*/**/*.kt", "*/**/*.java")
					exclude { el ->
						val sourceSet = el.relativePath.segments[0]
						sourceSet.startsWith("androidTest") || (sourceSet.startsWith("test") && !sourceSet.startsWith("testFixtures"))
					}
				}
			}
	val sources = files(mainSources)
	val root = rootDir
	val allowed = androidSQLiteAllowedFiles
	inputs.files(sources).withPathSensitivity(PathSensitivity.RELATIVE)
	inputs.property("allowed", allowed)
	val marker = layout.buildDirectory.file("checkAndroidSQLiteUses/ok")
	outputs.file(marker)
	doLast {
		// Not after a letter, digit, '_' or '.', so io.requery.android.database.sqlite doesn't match
		val use = Regex("""(?<![\w.])android\.database\.sqlite\.(\w+|\*)|\b(openOrCreateDatabase|FrameworkSQLiteOpenHelperFactory)\b""")
		val exception = Regex("""SQLite\w*Exception""")
		val violations =
			sources.files.sorted().flatMap { file ->
				val path = file.relativeTo(root).invariantSeparatorsPath
				if (path in allowed) {
					emptyList()
				} else {
					file.readLines().withIndex().flatMap { (i, line) ->
						use
							.findAll(line)
							.filterNot { exception.matches(it.groupValues[1]) }
							.map { "$path:${i + 1}: ${it.value}" }
							.toList()
					}
				}
			}
		if (violations.isNotEmpty()) {
			throw GradleException(
				"Use org.appdevforall.codeonthego.sqlite.CoGoSQLite, not Android's SQLite (ADFA-7451):\n" +
					violations.joinToString("\n"),
			)
		}
		marker.get().asFile.apply {
			parentFile.mkdirs()
			writeText("ok\n")
		}
	}
}

val mavenCacheDirProvider = providers.gradleProperty("mavenCacheDir").orElse("build/maven-cache")
val localMavenRepoDirProvider = providers.gradleProperty("localMavenRepoDir").orElse("build/localMavenRepository")
val mavenRepoDirProvider = providers.gradleProperty("mavenRepoDir").orElse(localMavenRepoDirProvider)
val zeroMavenRepoDirProvider =
	providers
		.gradleProperty("zeroMavenRepoDir")
		.orElse(
			mavenRepoDirProvider.map { repoDir ->
				val repoPath = file(repoDir).toPath()
				val fileName = repoPath.fileName.toString()
				repoPath.resolveSibling("$fileName-zero").toString()
			},
		)

tasks.register("cacheToLocalMavenRepo") {
	group = "cicd"
	description = "Converts an exported Gradle module cache into a local Maven repository layout."

	val source = mavenCacheDirProvider.map { file(it) }
	val destination = localMavenRepoDirProvider.map { file(it) }

	inputs.dir(source)
	outputs.dir(destination)

	doLast {
		convertCacheToLocalMavenRepo(source.get().toPath(), destination.get().toPath(), logger)
	}
}

tasks.register("zeroCompressMavenRepo") {
	group = "cicd"
	description = "Copies a Maven repository and rewrites all JAR/AAR archives with ZIP zero compression."

	val source = mavenRepoDirProvider.map { file(it) }
	val destination = zeroMavenRepoDirProvider.map { file(it) }
	val validateArchives =
		providers
			.gradleProperty("zeroMavenRepoValidate")
			.map(String::toBoolean)
			.orElse(true)

	inputs.dir(source)
	inputs.property("validateArchives", validateArchives)
	outputs.dir(destination)

	doLast {
		zeroCompressMavenRepo(
			source = source.get().toPath(),
			destination = destination.get().toPath(),
			validateArchives = validateArchives.get(),
			logger = logger,
		)
	}
}

tasks.register("zeroCompressLocalMavenRepo") {
	group = "cicd"
	description = "Converts an exported Gradle cache to a local Maven repository, then zero-compresses all JAR/AAR archives."
	dependsOn("cacheToLocalMavenRepo", "zeroCompressMavenRepo")
}

tasks.named("zeroCompressMavenRepo") {
	mustRunAfter("cacheToLocalMavenRepo")
}

fun Path.resolveParts(parts: Iterable<String>): Path = parts.fold(this) { path, part -> path.resolve(part) }

fun Path.relativeTo(base: Path): Path = base.relativize(this)

fun Path.normalizedAbsolute(): Path = toAbsolutePath().normalize()

fun convertCacheToLocalMavenRepo(
	source: Path,
	destination: Path,
	logger: Logger,
) {
	val allowedExtensions = setOf("aar", "jar", "module", "pom")
	val normalizedSource = source.normalizedAbsolute()
	val normalizedDestination = destination.normalizedAbsolute()

	require(Files.isDirectory(normalizedSource)) {
		"Maven cache directory does not exist or is not a directory: $normalizedSource"
	}
	require(!normalizedDestination.startsWith(normalizedSource)) {
		"Local Maven output directory must not be inside the input cache: $normalizedDestination"
	}

	Files.createDirectories(normalizedDestination)

	normalizedSource
		.toFile()
		.walkTopDown()
		.filter { it.isFile }
		.filter { it.extension.lowercase() in allowedExtensions }
		.forEach { file ->
			val filePath = file.toPath()
			val relativeParent =
				filePath.parent
					?.let { normalizedSource.relativize(it).map(Path::toString).toList() }
					.orEmpty()

			val targetParts =
				if (relativeParent.firstOrNull()?.contains(".") == true) {
					relativeParent.first().split(".") + relativeParent.drop(1).dropLast(1)
				} else {
					relativeParent.dropLast(1)
				}

			val targetParent = normalizedDestination.resolveParts(targetParts)
			val targetFile = targetParent.resolve(file.name)

			Files.createDirectories(targetParent)
			Files.copy(filePath, targetFile, StandardCopyOption.REPLACE_EXISTING)
			logger.lifecycle("Copied ${filePath.relativeTo(normalizedSource)} -> ${targetFile.relativeTo(normalizedDestination)}")
		}

	// The cache keeps a file under its .module "name"; builds ask for its "url" (ADFA-7220).
	renameFilesToModuleUrls(normalizedDestination).forEach(logger::lifecycle)
}

fun zeroCompressMavenRepo(
	source: Path,
	destination: Path,
	validateArchives: Boolean,
	logger: Logger,
) {
	val normalizedSource = source.normalizedAbsolute()
	val normalizedDestination = destination.normalizedAbsolute()

	require(Files.isDirectory(normalizedSource)) {
		"Maven repository directory does not exist or is not a directory: $normalizedSource"
	}
	require(!normalizedDestination.startsWith(normalizedSource)) {
		"Zero-compressed output directory must not be inside the input repository: $normalizedDestination"
	}

	Files.createDirectories(normalizedDestination)

	normalizedSource
		.toFile()
		.walkTopDown()
		.filter { it.isFile }
		.forEach { file ->
			val sourceFile = file.toPath()
			val targetFile = normalizedDestination.resolve(normalizedSource.relativize(sourceFile))

			Files.createDirectories(targetFile.parent)

			when (file.extension.lowercase()) {
				"aar", "jar" -> {
					zeroCompressArchive(sourceFile, targetFile)
					if (validateArchives) {
						validateZeroCompressedArchive(sourceFile, targetFile)
					}
					logger.lifecycle("Zero-compressed ${sourceFile.relativeTo(normalizedSource)}")
				}

				else -> {
					Files.copy(sourceFile, targetFile, StandardCopyOption.REPLACE_EXISTING)
				}
			}
		}
}

fun zeroCompressArchive(
	source: Path,
	destination: Path,
) {
	ZipInputStream(Files.newInputStream(source).buffered()).use { input ->
		ZipOutputStream(Files.newOutputStream(destination).buffered()).use { output ->
			while (true) {
				val entry = input.nextEntry ?: break
				val bytes = if (entry.isDirectory) ByteArray(0) else input.readBytes()
				val crc = CRC32().apply { update(bytes) }.value

				val outputEntry =
					ZipEntry(entry.name).apply {
						comment = entry.comment
						extra = entry.extra
						method = ZipEntry.STORED
						size = bytes.size.toLong()
						compressedSize = bytes.size.toLong()
						this.crc = crc
						if (entry.time >= 0) {
							time = entry.time
						}
					}

				output.putNextEntry(outputEntry)
				if (!entry.isDirectory) {
					output.write(bytes)
				}
				output.closeEntry()
				input.closeEntry()
			}
		}
	}
}

fun validateZeroCompressedArchive(
	source: Path,
	destination: Path,
) {
	ZipFile(source.toFile()).use { sourceZip ->
		ZipFile(destination.toFile()).use { destinationZip ->
			val sourceEntries =
				sourceZip
					.entries()
					.asSequence()
					.map { it.name }
					.toSet()
			val destinationEntries = destinationZip.entries().asSequence().toList()
			val destinationEntryNames = destinationEntries.map { it.name }.toSet()

			require(sourceEntries == destinationEntryNames) {
				"Entry mismatch after zero-compressing $source"
			}

			val compressedEntry =
				destinationEntries.firstOrNull { !it.isDirectory && it.method != ZipEntry.STORED }

			require(compressedEntry == null) {
				"Archive entry was not zero-compressed in $destination: ${compressedEntry?.name}"
			}
		}
	}
}
