import com.itsaky.androidide.build.config.BuildConfig
import com.itsaky.androidide.plugins.tasks.CollectPrebuiltJarsTask
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import java.time.Duration

plugins {
	alias(libs.plugins.android.library)
}

android {
	namespace = "${BuildConfig.PACKAGE_NAME}.lsp.java.indexing"
}

dependencies {
	api(libs.google.protobuf.java)
	api(libs.google.protobuf.kotlin)
	api(libs.kotlinx.coroutines.core)
	api(libs.kotlinx.metadata)

	api(projects.common)
	api(projects.logger)
	api(projects.lsp.indexing)
	api(projects.lsp.jvmSymbolModels)
	api(projects.subprojects.kotlinAnalysisApi)
	api(projects.subprojects.projects)

	implementation(libs.brotli4j)
	implementation(projects.shared)

	testImplementation(projects.testing.unit)
	testImplementation(libs.tests.kotlinx.coroutines)
}

// The test classpath includes BuildInfo, which records the commit: without this, every commit regenerates
// the prebuilt symbols, and every commit re-runs the unit tests.
normalization {
	runtimeClasspath {
		ignore("com/itsaky/androidide/buildinfo/BuildInfo.class")
	}
}

// ADFA-7441: the library symbols the app ships prebuilt. The app's assets plugin compresses the generated
// files into its assets; without the downloaded SDK and Maven repository archives, nothing is generated.
val prebuiltDir = layout.buildDirectory.dir("prebuilt-jvm-symbols")
val collectPrebuiltJars =
	tasks.register<CollectPrebuiltJarsTask>("collectPrebuiltJars") {
		// Without the ordering, a build that downloads new archives can read the old ones.
		mustRunAfter(":app:assetsDownloadDebug", ":app:assetsDownloadRelease")
		val assets = rootProject.layout.projectDirectory.dir("assets")
		sdkArchives.from(assets.file("android-sdk-arm64-v8a.zip"), assets.file("release/v8/data/common/android-sdk.zip.br"))
		mavenArchives.from(assets.file("localMvnRepository.zip"), assets.file("release/common/data/common/localMvnRepository.zip.br"))
		outputDirectory.set(prebuiltDir.map { it.dir("jars") })
	}

// Runs PrebuiltLibrariesGenerator under Robolectric, since the index needs Android's SQLite.
tasks.register<Test>("generatePrebuiltJvmSymbols") {
	// About 9 minutes the first time: the root's 10-minute backstop for hung tests would fail a release.
	timeout.set(Duration.ofMinutes(30))
	// Not a test: coverage only slows it.
	extensions.configure<JacocoTaskExtension> { isEnabled = false }
	// AGP creates the unit test task after this script runs, so it is looked up only when needed.
	val unitTests = { tasks.getByName<Test>("testV8DebugUnitTest") }
	val jarList = collectPrebuiltJars.flatMap { it.outputDirectory.file("jars.txt") }
	val outDir = prebuiltDir.map { it.dir("generated") }
	testClassesDirs = files({ unitTests().testClassesDirs })
	classpath = files({ unitTests().classpath })
	jvmArgumentProviders += CommandLineArgumentProvider { unitTests().jvmArgs.orEmpty() }
	doFirst { systemProperties(unitTests().systemProperties) }
	maxHeapSize = "2g"
	filter.includeTestsMatching("*.PrebuiltLibrariesGenerator")
	inputs.file(jarList).withPathSensitivity(PathSensitivity.NONE)
	inputs.dir(collectPrebuiltJars.flatMap { it.outputDirectory.dir("jars") }).withPathSensitivity(PathSensitivity.RELATIVE)
	outputs.dir(outDir)
	onlyIf("JARs were collected") {
		jarList
			.get()
			.asFile
			.readText()
			.isNotBlank()
	}
	doFirst { outDir.get().asFile.deleteRecursively() }
	systemProperty("prebuilt.jarList", jarList.get().asFile.path)
	systemProperty("prebuilt.outDir", outDir.get().asFile.path)
}
