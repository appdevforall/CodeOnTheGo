@file:Suppress("UnstableApiUsage")

import com.aayushatharva.brotli4j.Brotli4jLoader
import com.aayushatharva.brotli4j.decoder.BrotliInputStream
import com.android.build.api.artifact.ScopedArtifact
import com.android.build.api.variant.ScopedArtifacts
import com.android.tools.r8.Diagnostic
import com.android.tools.r8.DiagnosticsHandler
import com.android.tools.r8.DiagnosticsLevel
import com.android.tools.r8.diagnostic.MissingDefinitionsDiagnostic
import com.android.tools.r8.tracereferences.TraceReferences
import com.android.tools.r8.tracereferences.TraceReferencesCommand
import com.android.tools.r8.tracereferences.TraceReferencesConsumer
import com.android.tools.r8.tracereferences.TraceReferencesKeepRules
import com.itsaky.androidide.build.config.BuildConfig
import com.itsaky.androidide.desugaring.utils.JavaIOReplacements.applyJavaIOReplacements
import com.itsaky.androidide.plugins.AndroidIDEAssetsPlugin
import com.itsaky.androidide.plugins.conf.hasBundledAssets
import com.itsaky.androidide.plugins.tasks.AddFileToAssetsTask
import com.itsaky.androidide.plugins.tasks.Asset
import com.itsaky.androidide.plugins.tasks.DevAssetsDownloadTask
import com.itsaky.androidide.plugins.tasks.ListLibrariesTask
import org.adfa.constants.GRADLE_API_NAME_JAR_BR
import org.adfa.constants.GRADLE_API_NAME_JAR_ZIP
import org.adfa.constants.GRADLE_DISTRIBUTION_ARCHIVE_NAME
import org.adfa.constants.GRADLE_DISTRIBUTION_KOTLIN_VERSION
import org.adfa.constants.GRADLE_DISTRIBUTION_NAME
import org.gradle.nativeplatform.platform.internal.DefaultNativePlatform
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.InputStream
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

plugins {
	alias(libs.plugins.android.application)
	alias(libs.plugins.android.legacy.kapt)
	alias(libs.plugins.kotlin.parcelize)
	alias(libs.plugins.androidx.navigation.safeargs)
	id("com.itsaky.androidide.desugaring")
	// Sentry gradle plugin; the SDK it wires up reports to our GlitchTip backend.
	alias(libs.plugins.sentry)
	alias(libs.plugins.google.services)
	alias(libs.plugins.kotlin.compose)
}

// Forces :subprojects:java-compiler-carrier to configure eagerly, ahead of app's own
// configuration. Without this, org.gradle.configureondemand=true (gradle.properties) only
// reaches that project lazily via copyJavaCompilerCarrierToAssets's cross-project dependsOn,
// which trips "DefaultClassLoaderScope must be locked before it can be used to compute a
// classpath" for this (com.android.application) target specifically -- plugin-api, referenced
// the same way by copyPluginApiJarToAssets below, doesn't hit this because app already
// configures it naturally as a real compile dependency.
evaluationDependsOn(":subprojects:java-compiler-carrier")

fun propOrEnv(name: String): String =
	project.findProperty(name) as String?
		?: System.getenv(name)
		?: ""

val props =
	Properties().apply {
		val file = rootProject.file("local.properties")
		if (file.exists()) load(file.inputStream())
	}

val glitchtipDsn = props.getProperty("glitchtipDsn") ?: propOrEnv("GLITCHTIP_DSN")

apply {
	plugin(AndroidIDEAssetsPlugin::class.java)
}

buildscript {
	dependencies {
		classpath(libs.composite.desugaringCore)
		classpath(libs.org.json)
	}
}

// ADFA-6821: production sources are warning-free; keep them that way. Test sources
// (compile*UnitTestKotlin, compile*AndroidTestKotlin) still have warnings, so they are left out
// rather than breaking testV8DebugUnitTest and the analysis workflow that depends on it.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
	if (!name.endsWith("TestKotlin")) {
		compilerOptions.allWarningsAsErrors.set(true)
	}
}

android {
	namespace = BuildConfig.PACKAGE_NAME

	defaultConfig {
		applicationId = BuildConfig.PACKAGE_NAME
		vectorDrawables.useSupportLibrary = true
		testInstrumentationRunnerArguments["class"] = "org.appdevforall.codeonthego.OrderedTestSuite"
	}

	signingConfigs {
		// SigningConfigPlugin replaces this with the CI key when IDE_SIGNING_* is set. Without it,
		// every CoGo debug build, including one made in CoGo on a device, shares this public key,
		// so it installs over the others.
		getByName("debug") {
			storeFile = rootProject.file("signing/debug.keystore")
			storePassword = "android"
			keyAlias = "AndroidDebugKey"
			keyPassword = "android"
			enableV2Signing = true
			enableV3Signing = true
		}
	}

	buildTypes {
		debug {
			signingConfig = signingConfigs.getByName("debug")
			manifestPlaceholders["sentryDsn"] = glitchtipDsn
		}
		release {
			manifestPlaceholders["sentryDsn"] = glitchtipDsn
		}
		create("profileable") {
			initWith(getByName("release"))
			isProfileable = true
			matchingFallbacks += "release"
			manifestPlaceholders["sentryDsn"] = glitchtipDsn
			signingConfig = signingConfigs.getByName("debug")
		}
	}

	testOptions {
		unitTests {
			isIncludeAndroidResources = true
			all {
				// Skip TreeSitter native library loading in tests
				it.systemProperty("java.library.path", System.getProperty("java.library.path"))
				it.systemProperty("androidide.test.mode", "true")
				// JUnit Platform, so JUnit Jupiter tests run; the vintage engine dependency
				// below keeps existing JUnit 4/Robolectric tests running unchanged.
				it.useJUnitPlatform()
			}
		}
	}

	androidResources {
		noCompress.add("tflite")
		generateLocaleConfig = true
	}

	buildFeatures {
		compose = true
	}

	sourceSets {
		getByName("androidTest") {
			manifest.srcFile("src/androidTest/AndroidManifest.xml")
		}
		getByName("profileable") {
			java.srcDir("src/release/java")
			kotlin.srcDir("src/release/java")
		}
	}

	lint {
		abortOnError = false
		disable.addAll(arrayOf("VectorPath", "NestedWeights", "ContentDescription", "SmallSp"))
	}

	packaging {
		resources {
			excludes += "META-INF/DEPENDENCIES"
			excludes += "META-INF/gradle/incremental.annotation.processors"

			// Beider-Morse phonetic rule data (commons-codec); unused, no code calls the phonetic encoders.
			excludes += "org/apache/commons/codec/language/bm/**"
			// JLine console resources bundled in the Kotlin analysis-api jar; used headlessly, no REPL/console.
			excludes += "org/jetbrains/kotlin/org/jline/**"
			// IntelliJ plugin K2-mode compatibility manifest; meaningless outside a real IntelliJ session.
			excludes += "pluginsCompatibleWithK2Mode.txt"
			// Raw .proto sources: protobuf well-known types from protobuf jars, plus our own
			// project-models/aapt2-proto/profiler/jvm-symbol-models modules, which the protobuf
			// gradle plugin bundles into "resources" by default. Only protoc/codegen reads these
			// at build time; nothing imports them across module boundaries, so they don't belong
			// in the shipped APK.
			excludes += "**/*.proto"
			// protobuf edition feature-default descriptors, used by protoc/codegen, not the lite runtime.
			excludes += "**/java_features_proto-descriptor-set.proto.bin"
			// httpclient's public-suffix cookie-domain data; unused, no code touches Apache HttpClient directly.
			excludes += "mozilla/public-suffix-list.txt"
			// Apache httpclient/httpcore version metadata, used only to build a default User-Agent string.
			excludes += "org/apache/http/client/version.properties"
			excludes += "org/apache/http/version.properties"
			// Version metadata for transitive google-http-client/google-auth-library deps.
			excludes += "com/google/api/client/http/google-http-client.properties"
			excludes += "com/google/auth/oauth2/google-auth-library.properties"
			// Version metadata for the shaded OpenTelemetry API in the Kotlin compiler embeddable jar.
			excludes += "org/jetbrains/kotlin/io/opentelemetry/**/version.properties"
			// unbescape's own version metadata; unused at runtime.
			excludes += "org/unbescape/unbescape.properties"
			// Shaded log4j NOTICE from the Kotlin compiler embeddable jar.
			excludes += "org/jetbrains/kotlin/org/apache/log4j/NOTICE"
			// IntelliJ platform plugin descriptors for the frontback PSI module; meaningless outside a real IntelliJ session.
			excludes += "intellij.java.frontback.psi.xml"
			excludes += "intellij.java.frontback.psi.impl.xml"
			// jgit's OSGi bundle localization data; unused outside an OSGi runtime.
			excludes += "OSGI-INF/l10n/plugin.properties"
			// kotlinx-coroutines debug-agent resource; no DebugProbes.install() or java agent in this repo.
			excludes += "DebugProbesKt.bin"

			pickFirsts += "kotlin/internal/internal.kotlin_builtins"
			pickFirsts += "kotlin/reflect/reflect.kotlin_builtins"
			pickFirsts += "kotlin/kotlin.kotlin_builtins"
			pickFirsts += "kotlin/coroutines/coroutines.kotlin_builtins"
			pickFirsts += "kotlin/ranges/ranges.kotlin_builtins"
			pickFirsts += "kotlin/concurrent/atomics/atomics.kotlin_builtins"
			pickFirsts += "kotlin/collections/collections.kotlin_builtins"
			pickFirsts += "kotlin/annotation/annotation.kotlin_builtins"

			pickFirsts += "META-INF/FastDoubleParser-LICENSE"
			pickFirsts += "META-INF/thirdparty-LICENSE"
			pickFirsts += "META-INF/FastDoubleParser-NOTICE"
			pickFirsts += "META-INF/thirdparty-NOTICE"
		}

		jniLibs {
			// Every variant ships libs deflate-compressed and extracted to nativeLibraryDir at
			// install time: the IDE executes bundled binaries (aapt2) from there, and it saves
			// ~5.9 MB per APK (ADFA-2306). AGP 9 rejects the manifest's extractNativeLibs for this.
			useLegacyPackaging = true
		}
	}

	compileOptions {
		sourceCompatibility = JavaVersion.VERSION_21
		targetCompatibility = JavaVersion.VERSION_21
		isCoreLibraryDesugaringEnabled = true
	}
}

// DoD coverage gate. Two path traps are baked in below; both fail silently rather
// than erroring, so each is spelled out here to stop the next measurement repeating one.
//
// executionData: the root build attaches the jacoco agent to every Test task, but for an
// Android module the exec lands under outputs/unit_test_code_coverage/<variant>UnitTest/,
// not build/jacoco/. A report pointed at build/jacoco/ SKIPs and measures nothing.
//
// classDirectories: :app runs transformV8DebugClassesWithAsm, so the bytecode the tests
// executed is NOT tmp/kotlin-classes/v8Debug. That path is right for the quickbuild
// modules (they run no ASM transform) and wrong here: measured 2026-09-10 it makes 138
// classes report "Execution data ... does not match" and count as fully uncovered, which
// reads as a real coverage hole rather than a misconfiguration. The transformed dirs
// below give 0 mismatches.
tasks.register<JacocoReport>("jacocoTestReport") {
	group = "verification"
	description = "JaCoCo line+branch coverage for the v8Debug unit tests."
	dependsOn("testV8DebugUnitTest")

	reports {
		xml.required.set(true)
		html.required.set(true)
	}

	classDirectories.setFrom(
		fileTree(
			layout.buildDirectory.dir(
				"intermediates/classes/v8Debug/transformV8DebugClassesWithAsm/dirs",
			),
		) {
			exclude("**/BuildConfig*")
		},
	)
	sourceDirectories.setFrom(files("src/main/java"))
	executionData.setFrom(
		layout.buildDirectory.file(
			"outputs/unit_test_code_coverage/v8DebugUnitTest/testV8DebugUnitTest.exec",
		),
	)
}

// Sentry gradle plugin config (crash reporting to GlitchTip).
sentry {
	includeProguardMapping = false
}

kapt { arguments { arg("eventBusIndex", "${BuildConfig.PACKAGE_NAME}.events.AppEventsIndex") } }

desugaring {
	replacements {
		includePackage("org.eclipse.jgit")

		applyJavaIOReplacements()
	}
}

configurations.matching { it.name.contains("AndroidTest") }.configureEach {
	exclude(group = "com.google.protobuf", module = "protobuf-lite")
}

configurations.configureEach {
	exclude(group = "org.jetbrains.kotlin", module = "kotlin-android-extensions-runtime")
	// auto-value is an annotation processor fat jar (shaded with ASM, JavaPoet, Guava, etc.)
	// and must not appear on the runtime classpath. Each module runs it via annotationProcessor/kapt
	// during its own compilation; the app module doesn't need it at runtime.
	exclude(group = "com.google.auto.value", module = "auto-value")
}

// brotli4j ships its native decoder as a per-OS/arch artifact, so the JVM unit tests need the one
// matching whoever is building. Mirrors build-logic/plugins' dispatch, but degrades to null on an
// unrecognized host instead of throwing: this runs at configuration time, so throwing would fail
// every task in the build -- including :app:assembleV8Debug, which needs no desktop native at all
// -- rather than only the JVM unit-test tasks that actually consume this dependency.
fun brotli4jNativeForHost(): Provider<MinimalExternalModuleDependency>? {
	val arch = DefaultNativePlatform.getCurrentArchitecture()
	val os = DefaultNativePlatform.getCurrentOperatingSystem()
	val native =
		when {
			os.isMacOsX -> {
				when {
					arch.isArm64 -> libs.brotli4j.osx.aarch64
					arch.isAmd64 -> libs.brotli4j.osx.x64
					else -> null
				}
			}

			os.isWindows -> {
				when {
					arch.isArm64 -> libs.brotli4j.windows.aarch64
					arch.isAmd64 -> libs.brotli4j.windows.x64
					else -> null
				}
			}

			os.isLinux -> {
				when {
					arch.isArm64 -> libs.brotli4j.linux.aarch64
					arch.isAmd64 -> libs.brotli4j.linux.x64
					else -> null
				}
			}

			else -> {
				null
			}
		}
	if (native == null) {
		logger.warn(
			"brotli4j: no native decoder for {}/{} -- brotli4j-backed JVM unit tests " +
				"(e.g. BrotliDictionaryDecodeTest) will fail with UnsatisfiedLinkError on this host.",
			os,
			arch,
		)
	}
	return native
}

dependencies {
	debugImplementation(libs.common.leakcanary)

	// Annotation processors
	kapt(libs.common.glide.ap)
	kapt(libs.google.auto.service)
	kapt(projects.annotationProcessors)
	kapt(libs.room.compiler)

	implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.jar"))))

	implementation(platform(libs.sora.bom))
	implementation(libs.common.editor)
	implementation(libs.common.glide)
	implementation(libs.common.jsoup)
	implementation(libs.common.kotlin.coroutines.android)
	implementation(libs.common.retrofit)
	implementation(libs.common.retrofit.gson)
	implementation(libs.common.charts)
	implementation(libs.common.hiddenApiBypass)
	implementation(libs.commons.compress)

	implementation(libs.google.auto.service.annotations)
	implementation(libs.google.gson)
	implementation(libs.google.guava)

	// Room
	implementation(libs.room.ktx)

	// Git
	implementation(libs.git.jgit)

	// Compose (ADR 0009 - new IDE dialogs/screens are Compose)
	implementation(platform(libs.compose.bom))
	implementation(libs.compose.runtime)
	implementation(libs.compose.ui)
	implementation(libs.compose.foundation)
	implementation(libs.compose.material3)
	implementation(libs.compose.activity)
	implementation(libs.compose.lifecycle.runtime)
	implementation(projects.commonCompose)
	implementation(libs.compose.ui.tooling.preview)
	debugImplementation(libs.compose.ui.tooling)

	// AndroidX
	implementation(libs.androidx.splashscreen)
	implementation(libs.androidx.annotation)
	implementation(libs.androidx.appcompat)
	implementation(libs.androidx.cardview)
	implementation(libs.androidx.constraintlayout)
	implementation(libs.androidx.coordinatorlayout)
	implementation(libs.androidx.drawer)
	implementation(libs.androidx.grid)
	implementation(libs.androidx.nav.fragment)
	implementation(libs.androidx.nav.ui)
	implementation(libs.androidx.preference)
	implementation(libs.androidx.recyclerview)
	implementation(libs.androidx.transition)
	implementation(libs.androidx.vectors)
	implementation(libs.androidx.animated.vectors)
	implementation(libs.androidx.work)
	implementation(libs.androidx.work.ktx)
	implementation(libs.google.material)
	// Metrics carousel (ADFA-5487). Already on the classpath transitively; declared so the
	// compile-time use in MetricsCarouselAdapter does not depend on another library's graph.
	implementation(libs.androidx.viewpager2.v110beta02)
	implementation(libs.google.flexbox)
	implementation(libs.libsu.core)

	// Kotlin
	implementation(libs.androidx.core.ktx)
	implementation(libs.common.kotlin)

	// Dependencies in composite build
	implementation(libs.composite.appintro)
	implementation(libs.composite.desugaringCore)
	implementation(libs.composite.javapoet)
	implementation(libs.composite.treeview)

	// Local projects here
	implementation(projects.actions)
	implementation(projects.buildInfo)
	implementation(projects.common)
	implementation(projects.commonUi)
	implementation(projects.editor)
	implementation(projects.termux.termuxApp)
	implementation(projects.termux.termuxView)
	implementation(projects.termux.termuxEmulator)
	implementation(projects.termux.termuxShared)
	implementation(projects.eventbus)
	implementation(projects.eventbusAndroid)
	implementation(projects.eventbusEvents)
	implementation(projects.gradlePluginConfig)
	implementation(projects.subprojects.aaptcompiler)
	implementation(projects.subprojects.kotlinAnalysisApi)
	implementation(projects.subprojects.shizukuApi)
	implementation(projects.subprojects.shizukuManager)
	implementation(projects.subprojects.shizukuProvider)
	implementation(projects.subprojects.shizukuServerShared)
	implementation(projects.subprojects.xmlUtils)
	implementation(projects.subprojects.projects)
	implementation(projects.subprojects.toolingApi)
	implementation(projects.logsender)
	implementation(projects.lsp.api)
	implementation(projects.lsp.external)
	implementation(projects.lsp.java)
	implementation(projects.lsp.jvmSymbolIndex)
	implementation(projects.lsp.kotlin)
	implementation(projects.lsp.xml)
	implementation(projects.lexers)
	implementation(projects.lookup)
	implementation(projects.preferences)
	implementation(projects.resources)
	implementation(projects.security)
	implementation(projects.treeview)
	implementation(projects.templatesApi)
	implementation(projects.templatesImpl)
	implementation(projects.uidesigner)
	implementation(projects.xmlInflater)
	implementation(projects.pluginApi)
	implementation(projects.pluginManager)

	implementation(projects.idetooltips)
	implementation(projects.floatingWindow)
	implementation(projects.gitCore)
	implementation(projects.profiler)
	implementation(projects.quickbuild.core)

	// This is to build the tooling-api-impl project before the app is built
	// So we always copy the latest JAR file to assets
	compileOnly(projects.subprojects.toolingApiImpl)

	testImplementation(projects.testing.unit)
	testImplementation(libs.core.tests.anroidx.arch)
	testImplementation(libs.tests.junit.jupiter)
	testRuntimeOnly(libs.tests.junit.platformLauncher)
	// Keeps existing JUnit 4/Robolectric tests running under the JUnit Platform.
	testRuntimeOnly(libs.tests.junit.vintageEngine)
	androidTestImplementation(projects.common)
	androidTestImplementation(projects.testing.android) {
		exclude(group = "com.google.protobuf", module = "protobuf-lite")
	}
	androidTestImplementation(libs.tests.kaspresso)
	androidTestImplementation(libs.tests.junit.kts)
	androidTestImplementation(libs.tests.androidx.test.runner)
	// androidTestUtil(libs.tests.orchestrator)
	testImplementation(libs.tests.kotlinx.coroutines)

	// brotli4j
	implementation(libs.brotli4j)
	// JVM unit tests (e.g. BrotliDictionaryDecodeTest) run brotli4j's real native decoder, not an
	// Android target -- without a desktop native on the test classpath, Brotli4jLoader has nothing
	// to load and every such test fails with UnsatisfiedLinkError. Pick the native for whoever is
	// building, so the suite runs off a Linux x64 CI runner too (same dispatch as build-logic/plugins').
	// Null on an unrecognized host just means those specific tests fail there -- see
	// brotli4jNativeForHost's own warning -- not that this whole build should refuse to configure.
	brotli4jNativeForHost()?.let { testImplementation(it) }

	implementation(libs.common.markwon.core)
	implementation(libs.common.markwon.linkify)
	implementation(libs.commons.text.v1140)

	// Koin for Dependency Injection
	implementation(libs.koin.android)
	implementation(libs.androidx.security.crypto)

	// Sentry Android SDK (core + replay for quality configuration); our GlitchTip client.
	implementation(libs.sentry.core)
	implementation(libs.sentry.android.core)

	// Firebase Analytics
	implementation(platform(libs.firebase.bom))
	implementation(libs.firebase.analytics)

	// Lifecycle Process for app lifecycle tracking
	implementation(libs.androidx.lifecycle.process)
	implementation(libs.androidx.lifecycle.runtime.ktx)
	coreLibraryDesugaring(libs.desugar.jdk.libs.v215)
}

// Quick Build (ADFA-4128): stage the runtime AAR + daemon (jar + runtime classpath)
// into APK assets, mirroring the LogSender AAR flow in AndroidIDEAssetsPlugin. The
// artifacts are extracted to <ANDROIDIDE_HOME>/quickbuild/ at session start
// (QuickBuildArtifactStager).
evaluationDependsOn(":quickbuild:runtime")
evaluationDependsOn(":quickbuild:daemon")
// The assets plugin bundles its release AAR (ADFA-7131).
evaluationDependsOn(":subprojects:sqlite-debugger")
evaluationDependsOn(":subprojects:sqlite-rewrite-runtime")

// ADFA-4931: jars the daemon loads from the on-device Gradle distribution instead of shipping its
// own copy, since `gradle-dists/` and `quickbuild/` both sit under <ANDROIDIDE_HOME>.
// quickBuildDaemonZip leaves these out and QuickBuildArtifactStager links the distribution's copy
// in under exactly these names, which is what the daemon jar's manifest Class-Path expects.
val quickBuildDistLinkedJars =
	listOf(
		"kotlin-compiler-embeddable-$GRADLE_DISTRIBUTION_KOTLIN_VERSION.jar",
		"kotlin-stdlib-$GRADLE_DISTRIBUTION_KOTLIN_VERSION.jar",
		"kotlin-build-tools-impl-$GRADLE_DISTRIBUTION_KOTLIN_VERSION.jar",
		"kotlin-daemon-embeddable-$GRADLE_DISTRIBUTION_KOTLIN_VERSION.jar",
		"kotlin-script-runtime-$GRADLE_DISTRIBUTION_KOTLIN_VERSION.jar",
		"kotlin-reflect-$GRADLE_DISTRIBUTION_KOTLIN_VERSION.jar",
		// These three carry their own version rather than GRADLE_DISTRIBUTION_KOTLIN_VERSION,
		// pinned in libs.versions.toml to what the distribution ships so they can be linked from there.
		"kotlinx-coroutines-core-jvm-${libs.kotlinx.coroutines.core.jvm.quickBuildDaemon.get().version}.jar",
		"gson-${libs.gson.quickBuildDaemon.get().version}.jar",
		"asm-${libs.ow2.asm.get().version}.jar",
	)

// A broken link surfaces on device as a NoClassDefFoundError partway into the user's first
// compile, far from the change that caused it, so check both ends at build time: the daemon must
// resolve each name, and the distribution this build packages must carry each one.
val quickBuildReleaseDistribution =
	rootProject.file("assets/release/common/data/common/$GRADLE_DISTRIBUTION_ARCHIVE_NAME.br")

val quickBuildDistJarCheck =
	tasks.register("quickBuildDistJarCheck") {
		// Without the ordering, a build that downloads a new distribution can check the old one.
		mustRunAfter("assetsDownloadDebug", "assetsDownloadRelease")
		val expected = quickBuildDistLinkedJars
		val distName = GRADLE_DISTRIBUTION_NAME
		val archiveName = GRADLE_DISTRIBUTION_ARCHIVE_NAME
		val debugArchive = rootProject.file("assets/$archiveName")
		val releaseArchive = quickBuildReleaseDistribution
		val classpath =
			files(
				rootProject
					.project(":quickbuild:daemon")
					.configurations
					.named("runtimeClasspath"),
			)
		inputs.files(classpath)
		inputs
			.files(debugArchive)
			.withPropertyName("debugDistribution")
			.optional(true)
		inputs
			.files(releaseArchive)
			.withPropertyName("releaseDistribution")
			.optional(true)
		doLast {
			val resolved = classpath.files.associateBy { it.name }
			expected.sorted().forEach { name ->
				if (name !in resolved) {
					throw GradleException(
						"$name is linked from the Gradle distribution but is not on the daemon's " +
							"runtime classpath, so quickBuildDaemonZip's exclusion of that name " +
							"matches nothing and the zip carries a copy the stager then links over. " +
							"Point quickBuildDistLinkedJars at the name the daemon now resolves. " +
							"Resolved: ${resolved.keys.sorted()}",
					)
				}
			}

			/** Fails unless every linked jar sits in the distribution's lib/ inside [archive]. */
			fun requireLinkedJars(
				entries: Set<String>,
				archive: File,
			) {
				expected.forEach { name ->
					val entryName = "$distName/lib/$name"
					if (entryName !in entries) {
						throw GradleException(
							"$entryName is missing from ${archive.name}. quickBuildDaemonZip " +
								"excludes $name on the promise that the distribution supplies it, so " +
								"the daemon would start with no copy at all. Either drop it from " +
								"quickBuildDistLinkedJars and let the zip carry it, or correct the name.",
						)
					}
				}
				logger.lifecycle(
					"quickBuildDistJarCheck: found ${expected.size} of ${expected.size} linked jars " +
						"in $distName/lib of ${archive.name}",
				)
			}

			if (debugArchive.isFile) {
				val entries =
					ZipFile(debugArchive).use { zip ->
						zip
							.entries()
							.asSequence()
							.map { it.name }
							.toSet()
					}
				requireLinkedJars(entries, debugArchive)
			}
			if (releaseArchive.isFile) {
				Brotli4jLoader.ensureAvailability()
				val entries = mutableSetOf<String>()
				ZipInputStream(BrotliInputStream(releaseArchive.inputStream().buffered())).use { zip ->
					generateSequence { zip.nextEntry }.forEach { entries += it.name }
				}
				requireLinkedJars(entries, releaseArchive)
			}
			if (!debugArchive.isFile && !releaseArchive.isFile) {
				logger.lifecycle(
					"quickBuildDistJarCheck: NOT PACKAGED - 0 of ${expected.size} linked jars looked " +
						"up. No Gradle distribution archive is on disk; a debug APK gets it from the " +
						"assets zip, which ./gradlew :app:assetsDownloadDebug fetches to check.",
				)
			}
		}
	}

// A variant that bundles the distribution must not package the daemon zip until the check
// above has read it. Wired per variant below rather than inferred from task names.
val quickBuildBundledDistGate =
	tasks.register("quickBuildBundledDistGate") {
		dependsOn(quickBuildDistJarCheck)
		val releaseArchive = quickBuildReleaseDistribution
		doLast {
			if (!releaseArchive.isFile) {
				throw GradleException(
					"${releaseArchive.absolutePath} is absent, so quickBuildDistJarCheck cannot read " +
						"the Gradle distribution this variant packages. Run " +
						":app:assetsDownloadRelease first.",
				)
			}
		}
	}

// The names the stager links, travelling with the zip so the device side reads the build's
// list rather than repeating it.
val quickBuildDistLinkedJarList =
	tasks.register("quickBuildDistLinkedJarList") {
		val names = quickBuildDistLinkedJars.sorted()
		val listFile = layout.buildDirectory.file("intermediates/quickbuild/dist-linked-jars.txt")
		inputs.property("names", names)
		outputs.file(listFile)
		doLast {
			listFile.get().asFile.writeText(names.joinToString("\n", postfix = "\n"))
		}
	}

val quickBuildDaemonZip =
	tasks.register<Zip>("quickBuildDaemonZip") {
		archiveFileName.set("quickbuild-daemon.zip")
		destinationDirectory.set(layout.buildDirectory.dir("intermediates/quickbuild"))
		dependsOn(quickBuildDistJarCheck)
		val daemonProject = rootProject.project(":quickbuild:daemon")
		dependsOn(daemonProject.tasks.named("daemonJar"))
		from(daemonProject.tasks.named("daemonJar"))
		// The daemon jar's manifest Class-Path names these by file name; they must sit
		// next to the jar after extraction.
		// ADFA-4931: except the ones the distribution already carries; the stager links those
		// in at provision time. Scoped to this spec so it cannot filter the other from()s.
		val linked = quickBuildDistLinkedJars.toSet()
		from(daemonProject.configurations.named("runtimeClasspath")) { exclude { it.name in linked } }
		from(quickBuildDistLinkedJarList)
		// Compose compiler plugin, version-matched to the daemon's compiler; the stable
		// name is the contract EnvironmentQuickBuildPaths.composeCompilerPlugin reads.
		from(daemonProject.configurations.named("composeCompilerPlugin")) {
			rename { "compose-compiler-plugin.jar" }
		}
	}

// A fat build bundles add-ons: the *.cgp files of assets/plugins and the *.cgt files of
// assets/templates, put in the APK assets as plugins/<name> and templates/<name>. A folder that is
// missing or empty bundles nothing, and the build is the thin one. Plugin files keep their names:
// the installer names each after the plugin ID in its manifest, which Gradle does not read.
// Beside them goes the bundle index, bundled-addons.tsv (BundledAddons.INDEX_FILE): one line per
// add-on, "<dir>/<name>\t<size>\t<sha256>", empty in a thin build. The app lists and fingerprints
// the bundle from it, so it opens no add-on at start-up and notices a rebuild of the same size.
// The one copy of the add-on file rule and the index format, for the release staging task and the
// debug zip alike. The app's side is BundledAddons (INDEX_FILE, isAddonFile, parseIndex): an index
// it rejects silently loses every copy's SHA-256 check, so these must not drift.
object BundledAddonFiles {
	const val INDEX_FILE = "bundled-addons.tsv"

	/** Each bundled folder with the extension of its add-ons, plugins first. */
	val DIRS = listOf("plugins" to "cgp", "templates" to "cgt")

	/** A file named [name] is a bundled add-on: not hidden, [extension] in any case, not core.cgt. */
	fun isAddonName(
		name: String,
		extension: String,
	): Boolean =
		!name.startsWith(".") &&
			name.endsWith(".$extension", ignoreCase = true) &&
			// core.cgt has its own asset entry; same rule as BundledAddons.isAddonFile.
			!name.equals("core.cgt", ignoreCase = true)

	/**
	 * The index line of the add-on [name] in [dir]: "<dir>/<name>\t<size>\t<sha256 hex>\n". A name
	 * with a tab or line break would make the app reject the whole index and skip every hash check.
	 */
	fun indexLine(
		dir: String,
		name: String,
		size: Long,
		sha256: ByteArray,
	): String {
		if (name.any { it == '\t' || it == '\n' || it == '\r' }) {
			val shown = name.replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")
			throw GradleException("Bundled add-on file name has a tab or line break: $dir/$shown")
		}
		return "$dir/$name\t$size\t${sha256.joinToString("") { "%02x".format(it) }}\n"
	}
}

abstract class StageBundledAddons : DefaultTask() {
	@get:InputFiles
	@get:PathSensitive(PathSensitivity.NAME_ONLY)
	abstract val pluginFiles: ConfigurableFileCollection

	@get:InputFiles
	@get:PathSensitive(PathSensitivity.NAME_ONLY)
	abstract val templateFiles: ConfigurableFileCollection

	@get:OutputDirectory
	abstract val outputDirectory: DirectoryProperty

	@TaskAction
	fun stage() {
		val out = outputDirectory.get().asFile
		out.deleteRecursively()
		out.mkdirs()
		val index = StringBuilder()
		pluginFiles.files
			.filter { !it.name.startsWith(".") }
			.sortedBy { it.name }
			.forEach { index.append(stage(it, "plugins", out)) }
		templateFiles.files
			.filter { !it.name.startsWith(".") }
			.sortedBy { it.name }
			.forEach { index.append(stage(it, "templates", out)) }
		File(out, BundledAddonFiles.INDEX_FILE).writeText(index.toString())
	}

	/** Copies [file] into [dir] of [out], hashing it on the way, and returns its index line. */
	private fun stage(
		file: File,
		dir: String,
		out: File,
	): String {
		val dest = File(out, "$dir/${file.name}")
		dest.parentFile.mkdirs()
		val digest = MessageDigest.getInstance("SHA-256")
		file.inputStream().use { input ->
			DigestOutputStream(dest.outputStream(), digest).use { output -> input.copyTo(output) }
		}
		return BundledAddonFiles.indexLine(dir, file.name, dest.length(), digest.digest())
	}
}

/** A bundled add-on file: directly in its folder, not hidden, with [extension] in any case. */
fun isBundledAddon(
	element: FileTreeElement,
	extension: String,
): Boolean =
	!element.isDirectory &&
		element.relativePath.segments.size == 1 &&
		BundledAddonFiles.isAddonName(element.name, extension)

androidComponents.onVariants { variant ->
	val variantName = variant.name.replaceFirstChar(Char::uppercaseChar)
	val flavorName = variant.flavorName!!

	if (hasBundledAssets(variant)) {
		val stageBundledAddons =
			tasks.register<StageBundledAddons>("stage${variantName}BundledAddons") {
				// Top-level files only, extension in any case, as the debug zip takes them.
				pluginFiles.from(fileTree(rootProject.file("assets/plugins")) { include { isBundledAddon(it, "cgp") } })
				templateFiles.from(fileTree(rootProject.file("assets/templates")) { include { isBundledAddon(it, "cgt") } })
			}
		// AGP sets the task's outputDirectory: build/generated/assets/<task name>.
		variant.sources.assets?.addGeneratedSourceDirectory(
			stageBundledAddons,
			StageBundledAddons::outputDirectory,
		)
	}

	val copyRuntimeAar =
		tasks.register<AddFileToAssetsTask>("copy${variantName}QuickBuildRuntimeAar") {
			val runtimeProject = rootProject.project(":quickbuild:runtime")
			dependsOn(
				runtimeProject.tasks.named(
					"assemble${flavorName.replaceFirstChar(Char::uppercaseChar)}Release",
				),
			)
			inputFile.set(
				runtimeProject.layout.buildDirectory.file(
					"outputs/aar/quickbuild-runtime-$flavorName-release.aar",
				),
			)
			baseAssetsPath.set("data/common")
			// Flavor-agnostic asset name: the runtime AAR is pure Java, both flavors
			// produce identical bits, and the stager doesn't need to care.
			fileName.set("quickbuild-runtime.aar")
		}
	variant.sources.assets?.addGeneratedSourceDirectory(
		copyRuntimeAar,
		AddFileToAssetsTask::outputDirectory,
	)

	// The same test that adds assets/release, and the distribution in it, to this variant.
	val bundlesDistribution = hasBundledAssets(variant)
	val copyDaemonZip =
		tasks.register<AddFileToAssetsTask>("copy${variantName}QuickBuildDaemonZip") {
			dependsOn(quickBuildDaemonZip)
			if (bundlesDistribution) {
				dependsOn(quickBuildBundledDistGate)
			}
			inputFile.set(quickBuildDaemonZip.flatMap { it.archiveFile })
			baseAssetsPath.set("data/common")
		}
	variant.sources.assets?.addGeneratedSourceDirectory(
		copyDaemonZip,
		AddFileToAssetsTask::outputDirectory,
	)
}

tasks.register("downloadDocDb") {
	// Task.project is deprecated at execution time, so resolve the destination while configuring.
	val docDbDir = rootProject.projectDir.resolve("assets")
	doLast {
		val githubRepo = "appdevforall/OfflineDocumentationTools"
		val latestReleaseApiUrl = "https://api.github.com/repos/$githubRepo/releases/latest"

		logger.lifecycle("Fetching latest release metadata...")
		try {
			val jsonResponse = URI(latestReleaseApiUrl).toURL().readText()
			val jsonObject = JSONObject(jsonResponse)

			val assets = jsonObject.getJSONArray("assets")
			var assetUrl: String? = null
			var assetName: String? = null

			for (i in 0 until assets.length()) {
				val asset = assets.getJSONObject(i)
				val name = asset.getString("name")
				if (name.endsWith(".sqlite")) {
					assetUrl = asset.getString("browser_download_url")
					assetName = name
					break
				}
			}

			val dbName = "documentation.db"
			if (assetUrl != null && assetName != null) {
				val destinationPath = docDbDir.resolve(dbName).toPath()

				logger.lifecycle("Downloading : $assetUrl as $destinationPath")

				URL(assetUrl).openStream().use { input ->
					Files.copy(input, destinationPath, StandardCopyOption.REPLACE_EXISTING)
					println("Download complete: $destinationPath")
				}
			} else {
				logger.lifecycle("No `.sqlite` asset found in the latest release.")
			}
		} catch (e: Exception) {
			logger.lifecycle("Failed to fetch documentation.db info: ${e.message}")
		}
	}
}

// Copies the isolated javac carrier APK -- built by :subprojects:java-compiler-carrier, which
// bundles lsp:java-compiler-impl (the vendored javac fork + its LSP consumers) -- straight into
// app's own assets, so it ships in the base APK and D8 never merges it into app's own
// classes*.dex. JavaCompilerLoader (lsp:java) extracts and loads it lazily on
// first real .java-file interaction (ADFA-5053, mirrors ADFA-5010's Kotlin precedent). No PNG
// optimization needed here (unlike the Kotlin carrier) -- this module has no resources at all.
tasks.register("copyJavaCompilerCarrierToAssets") {
	// The source directory below is AGP's own Provider<Directory> for the release variant's real
	// APK output (see releaseApkOutputDir in java-compiler-carrier's build.gradle.kts) --
	// wiring inputs.dir() to it, rather than a hardcoded path guessing the output filename
	// ("-unsigned", versioned, etc.), ties Gradle's dependency tracking to the actual producing
	// task (packageV8Release) instead of just dependsOn ordering, which intermittently raced the
	// file's own write-to-disk on some CI runs (ADFA-5053) even though locally it usually won
	// the race. See evaluationDependsOn(":subprojects:java-compiler-carrier") above for why this
	// avoids project(":subprojects:java-compiler-carrier").layout... here.
	dependsOn(":subprojects:java-compiler-carrier:assembleV8Release")
	@Suppress("UNCHECKED_CAST")
	val sourceDir =
		project(":subprojects:java-compiler-carrier").extensions.extraProperties["releaseApkOutputDir"]
			as Provider<Directory>
	val destFile = layout.projectDirectory.file("src/main/assets/data/common/java-compiler-carrier.apk")
	inputs.dir(sourceDir)
	outputs.file(destFile)
	doLast {
		val apkFile =
			sourceDir
				.get()
				.asFileTree
				.matching { include("*.apk") }
				.singleFile
		apkFile.copyTo(destFile.asFile, overwrite = true)
	}
}

tasks.named("preBuild") {
	dependsOn("copyJavaCompilerCarrierToAssets")
}

tasks.register("copyPluginApiJarToAssets") {
	dependsOn(":plugin-api:createPluginApiJar")
	val sourceFile = project(":plugin-api").layout.buildDirectory.file("libs/plugin-api-1.0.0.jar")
	val destFile = rootProject.layout.projectDirectory.file("assets/plugin-api.jar")
	inputs.file(sourceFile)
	outputs.file(destFile)
	doLast {
		sourceFile.get().asFile.copyTo(destFile.asFile, overwrite = true)
	}
}

tasks.register<Zip>("createPluginArtifactsZip") {
	dependsOn("copyPluginApiJarToAssets")
	dependsOn(gradle.includedBuild("plugin-builder").task(":jar"))

	from(rootProject.file("assets/plugin-api.jar"))
	from(rootProject.file("plugin-api/plugin-builder/build/libs/plugin-builder-1.0.0.jar")) {
		rename { "gradle-plugin.jar" }
	}

	archiveFileName.set("plugin-artifacts.zip")
	destinationDirectory.set(rootProject.file("assets"))
}

// Fat compile-only jar published as org.appdevforall.codeonthego:plugin-api:1.0.0.
// Merges the API surface plugins already compile against (plugin-api + common +
// eventbus-events + idetooltips) into one coordinate. The three add-ons are
// v7/v8-flavored (unlike plugin-api); their classes are ABI-neutral so v8 is used.
val pluginApiFatJar =
	tasks.register<Jar>("assemblePluginApiFatJar") {
		dependsOn(
			":plugin-api:assembleRelease",
			":common:assembleV8Release",
			":eventbus-events:assembleV8Release",
			":idetooltips:assembleV8Release",
		)
		archiveFileName.set("plugin-api-1.0.0.jar")
		destinationDirectory.set(layout.buildDirectory.dir("plugin-maven-repo-staging"))
		duplicatesStrategy = DuplicatesStrategy.EXCLUDE

		from(
			zipTree(
				project(":plugin-api")
					.layout.buildDirectory
					.file("intermediates/aar_main_jar/release/syncReleaseLibJars/classes.jar")
					.get()
					.asFile,
			),
		)
		from(
			zipTree(
				project(":common")
					.layout.buildDirectory
					.file("intermediates/aar_main_jar/v8Release/syncV8ReleaseLibJars/classes.jar")
					.get()
					.asFile,
			),
		)
		from(
			zipTree(
				project(":eventbus-events")
					.layout.buildDirectory
					.file("intermediates/aar_main_jar/v8Release/syncV8ReleaseLibJars/classes.jar")
					.get()
					.asFile,
			),
		)
		from(
			zipTree(
				project(":idetooltips")
					.layout.buildDirectory
					.file("intermediates/aar_main_jar/v8Release/syncV8ReleaseLibJars/classes.jar")
					.get()
					.asFile,
			),
		)
	}

// Plugins load through DexClassLoader, so R8 never sees a reference to the ABI
// they call. Emitting one -keep per class in the fat jar published above makes
// the rules exactly the published ABI, so they cannot drift as classes move
// between the four merged modules.
abstract class GeneratePluginApiKeepRules : DefaultTask() {
	@get:InputFile
	abstract val fatJar: RegularFileProperty

	// Module path -> a class that module must contribute. The fat jar merges four
	// hardcoded AGP intermediate paths with DuplicatesStrategy.EXCLUDE, so a path
	// that stops resolving (AGP layout change, dropped from(...)) drops that
	// module's classes silently instead of failing.
	@get:Input
	abstract val sentinelClasses: MapProperty<String, String>

	@get:OutputFile
	abstract val keepRules: RegularFileProperty

	@TaskAction
	fun generate() {
		val jar = fatJar.get().asFile
		val classes =
			ZipFile(jar).use { zip ->
				zip
					.entries()
					.asSequence()
					.map { it.name }
					.filter { it.endsWith(".class") }
					.map { it.removeSuffix(".class").replace('/', '.') }
					.sorted()
					.toList()
			}

		check(classes.isNotEmpty()) {
			"$jar holds no classes; generating keep rules from it would ship the plugin ABI unprotected."
		}

		val present = classes.toSet()
		val missing = sentinelClasses.get().filterValues { it !in present }
		check(missing.isEmpty()) {
			missing.entries.joinToString(
				prefix = "$jar is missing whole modules, so their ABI would ship unprotected: ",
			) { "${it.key} (no ${it.value})" }
		}

		val header =
			"""
			# Generated by :app:generatePluginApiKeepRules -- do not edit.
			# One -keep per class in the published plugin-api fat jar: plugins resolve the
			# ABI parent-first through DexClassLoader, which R8 cannot see.
			#
			# These cover the ABI only. Plugins also resolve kotlin.** from the app's dex,
			# which app/proguard-rules.pro keeps separately (ADFA-5156).

			""".trimIndent()

		val file = keepRules.get().asFile
		file.parentFile.mkdirs()
		file.writeText(
			classes.joinToString("\n", prefix = header, postfix = "\n") { "-keep class $it { *; }" },
		)
		logger.lifecycle("Wrote ${classes.size} plugin-ABI keep rules to ${file.absolutePath}")
	}
}

val pluginApiKeepRules =
	tasks.register<GeneratePluginApiKeepRules>("generatePluginApiKeepRules") {
		fatJar.set(pluginApiFatJar.flatMap { it.archiveFile })
		sentinelClasses.set(
			mapOf(
				":plugin-api" to "org.appdevforall.codeonthego.plugins.IPlugin",
				":common" to "org.appdevforall.codeonthego.utils.Environment",
				":eventbus-events" to "org.appdevforall.codeonthego.eventbus.events.Event",
				":idetooltips" to "org.appdevforall.codeonthego.idetooltips.IDETooltipItem",
			),
		)
		keepRules.set(layout.buildDirectory.file("generated/proguard/plugin-api-keep.pro"))
	}

// The class loader of the Java compiler asks the compiler's APK first. With a library in both APKs, the
// compiler's objects do not fit the app's classes of the same name, and `common` alone once brought
// 10 MB of copies (ADFA-5053). Compares lists of names, so it is quick enough for every build.
abstract class CheckJavaCompilerLibraries : DefaultTask() {
	@get:InputFile
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val compilerLibraries: RegularFileProperty

	@get:InputFile
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val appLibraries: RegularFileProperty

	@get:OutputFile
	abstract val result: RegularFileProperty

	@TaskAction
	fun check() {
		val inApp = appLibraries.get().asFile.readLines()
		val copies = compilerLibraries.get().asFile.readLines() intersect inApp.toSet() - IN_BOTH
		check(copies.isEmpty()) {
			"These are in the Java compiler's APK and in the app. The two copies do not fit each other when they " +
				"run, and make the app bigger. Use compileOnly for a project of ours, and exclude a library in " +
				"subprojects/java-compiler-carrier/build.gradle.kts:\n" + copies.joinToString("\n")
		}
		result.get().asFile.writeText("ok\n")
	}

	private companion object {
		/** The compiler needs its own google-java-format (see JavaCompilerLoader). A BOM has no classes. */
		val IN_BOTH = setOf(":build-deps:google-java-format", "io.github.Rosemoe.sora-editor:bom")
	}
}

androidComponents.onVariants { variant ->
	val variantName = variant.name.replaceFirstChar(Char::uppercaseChar)
	val listLibraries =
		tasks.register<ListLibrariesTask>("list${variantName}Libraries") {
			root.set(variant.runtimeConfiguration.incoming.resolutionResult.rootComponent)
			libraries.set(layout.buildDirectory.file("intermediates/libraries/${variant.name}.txt"))
		}

	@Suppress("UNCHECKED_CAST")
	val ofCompiler =
		project(":subprojects:java-compiler-carrier").extensions.extraProperties["releaseLibraries"] as Provider<RegularFile>
	val checkLibraries =
		tasks.register<CheckJavaCompilerLibraries>("check${variantName}JavaCompilerLibraries") {
			compilerLibraries.set(ofCompiler)
			appLibraries.set(listLibraries.flatMap { it.libraries })
			result.set(layout.buildDirectory.file("intermediates/java_compiler_libraries/${variant.name}.txt"))
		}
	tasks.matching { it.name == "pre${variantName}Build" }.configureEach { dependsOn(checkLibraries) }
}

// The Java compiler loads from its own APK when a Java file is opened, so R8 never sees what it uses
// here: methods, fields and string IDs. Without these rules a release build loses them, and Java support
// fails when it runs (ADFA-5053).
abstract class GenerateJavaCompilerKeepRules : DefaultTask() {
	@get:Classpath
	abstract val compilerClasses: ConfigurableFileCollection

	@get:Classpath
	abstract val appJars: ListProperty<RegularFile>

	@get:Classpath
	abstract val appDirs: ListProperty<Directory>

	@get:Classpath
	abstract val bootClasspath: ConfigurableFileCollection

	@get:OutputFile
	abstract val keepRules: RegularFileProperty

	@TaskAction
	fun generate() {
		// JavaCompilerLoader takes this package from the compiler's APK, and every other one from the app.
		val fromCompiler = "com/google/googlejavaformat/"
		val appJar = temporaryDir.resolve("app.jar")
		val inApp = pack((appJars.get() + appDirs.get()).map { it.asFile }, appJar) { !it.startsWith(fromCompiler) }
		val compilerJar = temporaryDir.resolve("compiler.jar")
		val inBoth = mutableListOf<String>()
		val traced =
			pack(compilerClasses.files, compilerJar) {
				if (it in inApp) inBoth += it
				it !in inApp
			}
		check(inBoth.isEmpty()) {
			"These classes are in the Java compiler's APK and in the app, and the two do not fit each other when they " +
				"run:\n" + inBoth.joinToString("\n")
		}
		check("org/appdevforall/codeonthego/lsp/java/compiler/JavaCompilerSessionFactoryImpl.class" in traced) {
			"The Java compiler's classes are missing, so what they use in the app would ship unprotected."
		}
		check("org/appdevforall/codeonthego/lsp/java/loader/JavaCompilerLoader.class" in inApp) {
			"The app's classes are missing, so nothing would protect what the Java compiler uses in them."
		}

		val output = keepRules.get().asFile
		output.parentFile.mkdirs()
		val consumer = MissingMembers(TraceReferencesKeepRules.builder().setOutputPath(output.toPath()).build(), inApp)
		TraceReferences.run(
			TraceReferencesCommand
				.builder(IgnoreMissingDefinitions)
				.addLibraryFiles(bootClasspath.files.map { it.toPath() })
				.addTargetFiles(appJar.toPath())
				.addSourceFiles(compilerJar.toPath())
				.setConsumer(consumer)
				.build(),
		)
		check(consumer.missing.isEmpty()) {
			"The Java compiler uses these, but the app does not have them, so Java support would fail when it runs. " +
				"For a class: do not exclude its library in subprojects/java-compiler-carrier/build.gradle.kts, or add it " +
				"to the app. For a member: use the same version of the library in both.\n" +
				consumer.missing.joinToString("\n")
		}
		logger.lifecycle("Traced ${traced.size} classes of the Java compiler to ${output.absolutePath}")
	}

	/** Copies the classes that [include] accepts into [jar], the first of each name, and returns their names. */
	private fun pack(
		classpath: Collection<File>,
		jar: File,
		include: (String) -> Boolean,
	): Set<String> {
		val names = mutableSetOf<String>()
		ZipOutputStream(jar.outputStream().buffered()).use { out ->
			out.setLevel(Deflater.NO_COMPRESSION)

			fun add(
				name: String,
				bytes: () -> ByteArray,
			) {
				if (!name.endsWith(".class") || name.startsWith("META-INF/") || name.endsWith("module-info.class")) return
				if (!include(name) || !names.add(name)) return
				out.putNextEntry(ZipEntry(name))
				out.write(bytes())
			}
			classpath.forEach { file ->
				if (file.isDirectory) {
					file.walk().filter { it.isFile }.forEach { add(it.relativeTo(file).invariantSeparatorsPath, it::readBytes) }
				} else if (file.isFile) {
					ZipFile(file).use { zip ->
						zip.entries().asSequence().forEach { entry -> add(entry.name) { zip.getInputStream(entry).readBytes() } }
					}
				}
			}
		}
		return names
	}

	/** The compiler's libraries name optional classes that neither APK has. */
	private object IgnoreMissingDefinitions : DiagnosticsHandler {
		override fun modifyDiagnosticsLevel(
			level: DiagnosticsLevel,
			diagnostic: Diagnostic,
		) = if (diagnostic is MissingDefinitionsDiagnostic) DiagnosticsLevel.NONE else level
	}

	/**
	 * Passes all references on to [rules] and collects what the compiler uses and the app does not have:
	 * members of a class in the app, and classes of our own or of the libraries that are excluded from
	 * the compiler's APK. The other missing classes are optional parts of the compiler's libraries.
	 */
	private class MissingMembers(
		rules: TraceReferencesConsumer,
		private val inApp: Set<String>,
	) : TraceReferencesConsumer.ForwardingConsumer(rules) {
		val missing = sortedSetOf<String>()

		override fun acceptType(
			type: TraceReferencesConsumer.TracedClass,
			handler: DiagnosticsHandler,
		) {
			val name = type.reference.binaryName
			if (type.isMissingDefinition && EXPECTED_IN_APP.any(name::startsWith)) missing += name
			super.acceptType(type, handler)
		}

		override fun acceptField(
			field: TraceReferencesConsumer.TracedField,
			handler: DiagnosticsHandler,
		) {
			if (field.isMissingDefinition) collect(field.reference.holderClass.binaryName, field.reference)
			super.acceptField(field, handler)
		}

		override fun acceptMethod(
			method: TraceReferencesConsumer.TracedMethod,
			handler: DiagnosticsHandler,
		) {
			if (method.isMissingDefinition) collect(method.reference.holderClass.binaryName, method.reference)
			super.acceptMethod(method, handler)
		}

		private fun collect(
			holder: String,
			member: Any,
		) {
			if ("$holder.class" in inApp) missing += member.toString()
		}

		private companion object {
			val EXPECTED_IN_APP =
				listOf("org/appdevforall/", "openjdk/", "jdkx/", "kotlin/", "kotlinx/", "com/google/common/", "androidx/", "org/slf4j/")
		}
	}
}

// proguardFiles (not dependsOn) so Gradle infers the dependency for every
// consumer: R8 and lint both read this list, and wiring only R8 fails validation
// in a real release build. Unminified variants skip the rules.
androidComponents.onVariants { variant ->
	if (variant.isMinifyEnabled) {
		variant.proguardFiles.add(pluginApiKeepRules.flatMap { it.keepRules })

		val javaCompilerKeepRules =
			tasks.register<GenerateJavaCompilerKeepRules>(
				"generate${variant.name.replaceFirstChar { it.uppercase() }}JavaCompilerKeepRules",
			) {
				compilerClasses.from(
					project(":subprojects:java-compiler-carrier").extensions.extraProperties["releaseClasses"],
				)
				bootClasspath.from(androidComponents.sdkComponents.bootClasspath)
				keepRules.set(layout.buildDirectory.file("generated/proguard/java-compiler-keep-${variant.name}.pro"))
			}
		variant.artifacts
			.forScope(ScopedArtifacts.Scope.ALL)
			.use(javaCompilerKeepRules)
			.toGet(
				ScopedArtifact.CLASSES,
				GenerateJavaCompilerKeepRules::appJars,
				GenerateJavaCompilerKeepRules::appDirs,
			)
		variant.proguardFiles.add(javaCompilerKeepRules.flatMap { it.keepRules })
	}
}

// Dependency-free POM for the fat plugin-api coordinate: it is compile-only/provided,
// so it must NOT drag transitives that would need offline resolution.
tasks.register("writePluginApiPom") {
	val pomFile = layout.buildDirectory.file("plugin-maven-repo-staging/plugin-api-1.0.0.pom")
	outputs.file(pomFile)
	doLast {
		val file = pomFile.get().asFile
		file.parentFile.mkdirs()
		file.writeText(
			"""<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
		xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
		xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
	<modelVersion>4.0.0</modelVersion>
	<groupId>org.appdevforall.codeonthego</groupId>
	<artifactId>plugin-api</artifactId>
	<version>1.0.0</version>
	<packaging>jar</packaging>
</project>
""",
		)
	}
}

// Assembles the shippable Maven layout: the fat plugin-api coordinate + the
// builder impl/POM/marker published by the plugin-builder included build.
tasks.register<Zip>("createPluginMavenRepoZip") {
	dependsOn("assemblePluginApiFatJar", "writePluginApiPom")
	dependsOn(
		gradle
			.includedBuild("plugin-builder")
			.task(":publishAllPublicationsToPluginMavenRepoRepository"),
	)

	archiveFileName.set("plugin-maven-repo.zip")
	destinationDirectory.set(rootProject.file("assets"))

	into("org/appdevforall/codeonthego/plugin-api/1.0.0") {
		from(layout.buildDirectory.file("plugin-maven-repo-staging/plugin-api-1.0.0.jar"))
		from(layout.buildDirectory.file("plugin-maven-repo-staging/plugin-api-1.0.0.pom"))
	}
	// Builder tree is already in Maven layout (org/appdevforall/codeonthego/plugins/...).
	from(rootProject.file("plugin-api/plugin-builder/build/plugin-maven-repo"))
}

// Packages the on-device installer payload (assets-<arch>.zip) consumed by
// SplitAssetsInstaller on debug builds. Entry names must match the installer
// contract in AssetsInstallationHelper.expectedEntries.
fun createAssetsZip(arch: String) {
	val outputDir =
		project.layout.buildDirectory
			.dir("outputs/assets")
			.get()
			.asFile
	if (!outputDir.exists()) {
		outputDir.mkdirs()
	}
	val zipFile = outputDir.resolve("assets-$arch.zip")

	val sourceDir = project.rootDir.resolve("assets")
	val bootstrapName = "bootstrap-$arch.zip"
	val androidSdkName = "android-sdk-$arch.zip"
	ZipOutputStream(zipFile.outputStream()).use { zipOut ->
		arrayOf(
			androidSdkName,
			"localMvnRepository.zip",
			"$GRADLE_DISTRIBUTION_ARCHIVE_NAME",
			"$GRADLE_API_NAME_JAR_ZIP",
			"documentation.db",
			bootstrapName,
			"plugin-artifacts.zip",
			"plugin-maven-repo.zip",
			"core.cgt",
		).forEach { fileName ->
			val filePath = sourceDir.resolve(fileName)
			if (!filePath.exists()) {
				throw FileNotFoundException(filePath.absolutePath)
			}

			project.logger.lifecycle("Zipping $fileName from ${filePath.absolutePath}")
			val entryName =
				when (fileName) {
					bootstrapName -> "bootstrap.zip"
					androidSdkName -> "android-sdk.zip"
					else -> fileName
				}

			zipOut.putNextEntry(ZipEntry(entryName))
			filePath.inputStream().use { input -> input.copyTo(zipOut) }
			zipOut.closeEntry()
		}

		// Add-ons of a fat build, as plugins/<name> and templates/<name>; none in a thin one. Then the
		// bundle index, as StageBundledAddons writes it for a release build.
		val index = StringBuilder()
		BundledAddonFiles.DIRS.forEach { (dirName, extension) ->
			sourceDir
				.resolve(dirName)
				.listFiles { file -> file.isFile && BundledAddonFiles.isAddonName(file.name, extension) }
				.orEmpty()
				.sortedBy { it.name }
				.forEach { file ->
					project.logger.lifecycle("Zipping bundled add-on $dirName/${file.name} from ${file.absolutePath}")
					val digest = MessageDigest.getInstance("SHA-256")
					zipOut.putNextEntry(ZipEntry("$dirName/${file.name}"))
					file.inputStream().use { input -> DigestInputStream(input, digest).copyTo(zipOut) }
					zipOut.closeEntry()
					index.append(BundledAddonFiles.indexLine(dirName, file.name, file.length(), digest.digest()))
				}
		}
		zipOut.putNextEntry(ZipEntry(BundledAddonFiles.INDEX_FILE))
		zipOut.write(index.toString().toByteArray(Charsets.UTF_8))
		zipOut.closeEntry()
	}
	project.logger.lifecycle("Created ${zipFile.name} at ${zipFile.parentFile.absolutePath}")
}

tasks.register("assembleV8Assets") {
	dependsOn("createPluginArtifactsZip")
	dependsOn("createPluginMavenRepoZip")
	if (!isCiCd) {
		dependsOn("assetsDownloadDebug")
	}
	doLast {
		createAssetsZip("arm64-v8a")
	}
}

tasks.register("assembleV7Assets") {
	dependsOn("createPluginArtifactsZip")
	dependsOn("createPluginMavenRepoZip")
	if (!isCiCd) {
		dependsOn("assetsDownloadDebug")
	}
	doLast {
		createAssetsZip("armeabi-v7a")
	}
}

tasks.register("assembleAssets") {
	dependsOn("assembleV8Assets", "assembleV7Assets")
}

tasks.register("recompressApk") {
	// Task.project is deprecated at execution time, so read the properties while configuring.
	val abiProperty = providers.gradleProperty("recompressAbi")
	val buildNameProperty = providers.gradleProperty("recompressBuildName")
	doLast {
		// abi/buildName are set by the assemble finalizers below; the project
		// properties allow a standalone run against an already-built APK:
		//   ./gradlew :app:recompressApk -PrecompressAbi=v8 -PrecompressBuildName=release
		val extraProps = extensions.extraProperties
		val abi: String =
			if (extraProps.has("abi")) {
				extraProps["abi"].toString()
			} else {
				abiProperty.orNull
					?: error("recompressApk: set -PrecompressAbi=v7|v8")
			}
		val buildName: String =
			if (extraProps.has("buildName")) {
				extraProps["buildName"].toString()
			} else {
				buildNameProperty.orNull
					?: error("recompressApk: set -PrecompressBuildName=debug|release")
			}
		val noCompressExtensions =
			if (extraProps.has("noCompressExtensions")) {
				@Suppress("UNCHECKED_CAST")
				(extraProps["noCompressExtensions"] as? Set<String>).orEmpty()
			} else if (buildName == "debug") {
				noCompressDebug
			} else {
				noCompressRelease
			}

		logger.lifecycle("Calling recompressApk abi:$abi buildName:$buildName")

		val start = System.nanoTime()
		recompressApk(abi, buildName, noCompressExtensions)
		val durationMs = "%.2f".format((System.nanoTime() - start) / 1_000_000.0)

		logger.lifecycle("recompressApk completed in ${durationMs}ms")
	}
}

val isCiCd = System.getenv("GITHUB_ACTIONS") == "true"

val noCompress =
	setOf(
		"so",
		"ogg",
		"mp3",
		"mp4",
		"zip",
		"jar",
		"ttf",
		"otf",
		"br",
		"tflite",
		"binarypb",
		"bincfg",
		"conv_model",
		"lstm_model",
	)

// Debug APKs DEFLATE jar assets (tooling-api-all.jar, cogo-plugin.jar) for
// ~75% size reduction (ADFA-4188). Release keeps jars STORED because
// tooling-api-all.jar ships as a brotli-encoded .jar.br.
//
// "so" stays DEFLATED in both lists (ADFA-2306 release, ADFA-4729 CI debug): the app
// packages jniLibs with useLegacyPackaging = true, so the installer extracts libs to
// nativeLibraryDir at install time and AGP already packages them deflate-compressed
// (~5.9 MB smaller per APK). Re-storing them here would silently undo that, which is
// exactly what happened to CI debug APKs before ADFA-4729. Local debug builds never
// run this task and get AGP's deflated packaging as-is.
val noCompressDebug = noCompress - "jar" - "so"
val noCompressRelease = noCompress - "so"

afterEvaluate {
	tasks.named("assembleV8Release").configure {
		finalizedBy("recompressApk")

		doLast {
			tasks.named("recompressApk").configure {
				extensions.extraProperties["abi"] = "v8"
				extensions.extraProperties["buildName"] = "release"
				extensions.extraProperties["noCompressExtensions"] = noCompressRelease
			}
		}

		if (!isCiCd) {
			dependsOn("assetsDownloadRelease")
		}
	}

	tasks.named("assembleV7Release").configure {
		finalizedBy("recompressApk")

		doLast {
			tasks.named("recompressApk").configure {
				extensions.extraProperties["abi"] = "v7"
				extensions.extraProperties["buildName"] = "release"
				extensions.extraProperties["noCompressExtensions"] = noCompressRelease
			}
		}

		if (!isCiCd) {
			dependsOn("assetsDownloadRelease")
		}
	}

	tasks.named("assembleV8Debug").configure {
		// Only CI recompresses debug APKs. Adding the action unconditionally would make every
		// local and on-device debug build capture the script, which the configuration cache
		// cannot serialize.
		if (isCiCd) {
			finalizedBy("recompressApk")

			doLast {
				tasks.named("recompressApk").configure {
					extensions.extraProperties["abi"] = "v8"
					extensions.extraProperties["buildName"] = "debug"
					extensions.extraProperties["noCompressExtensions"] = noCompressDebug
				}
			}
		}

		if (!isCiCd) {
			dependsOn("assetsDownloadDebug")
		}
	}

	tasks.named("assembleV7Debug").configure {
		// Only CI recompresses debug APKs. Adding the action unconditionally would make every
		// local and on-device debug build capture the script, which the configuration cache
		// cannot serialize.
		if (isCiCd) {
			finalizedBy("recompressApk")

			doLast {
				tasks.named("recompressApk").configure {
					extensions.extraProperties["abi"] = "v7"
					extensions.extraProperties["buildName"] = "debug"
					extensions.extraProperties["noCompressExtensions"] = noCompressDebug
				}
			}
		}

		if (!isCiCd) {
			dependsOn("assetsDownloadDebug")
		}
	}
}

fun recompressApk(
	abi: String,
	buildName: String,
	noCompressExtensions: Set<String>,
) {
	project.logger.lifecycle("Recompressing APK with exclusions: $noCompressExtensions")

	val apkDir: File =
		layout.buildDirectory
			.dir("outputs/apk/$abi/$buildName")
			.get()
			.asFile
	project.logger.lifecycle("Recompressing APK Dir: ${apkDir.path}")

	// advzip runs for release APKs, and for debug APKs only with -Padvzip, which
	// debug.yml passes for stage builds, the debug builds most testers install.
	// On a debug APK it takes 200-300 s and saves only about 3.7% (2.9 MB of
	// 77 MB, ADFA-6957). Local debug assembles never run this task (ADFA-1167).
	val useAdvzip = buildName == "release" || project.hasProperty("advzip")
	if (!useAdvzip) {
		project.logger.lifecycle("Skipping advzip: only release APKs and builds with -Padvzip use it (ADFA-6957)")
	}

	// 7z-level deflate (-3) by default; -Pzopfli (-4) buys only ~50 KB more per
	// release APK at ~4x the CPU time (ADFA-1167).
	val advzipArgs =
		if (project.hasProperty("zopfli")) {
			listOf("-4", "-i", "5")
		} else {
			listOf("-3")
		}

	apkDir.walk().filter { it.extension == "apk" }.forEach { apkFile ->
		project.logger.lifecycle("Recompressing APK: ${apkFile.name}")
		val tempZipFile = File(apkFile.parentFile, "${apkFile.name}.tmp")
		recompressZip(apkFile, tempZipFile, noCompressExtensions, if (useAdvzip) advzipArgs else null)
		signApk(tempZipFile)
		Files.move(
			tempZipFile.toPath(),
			apkFile.toPath(),
			StandardCopyOption.REPLACE_EXISTING,
		)
	}
}

// Raw (still-compressed) entry data plus the metadata needed to write it into
// a zip without recompressing it.
class RecompressedData(
	val method: Int,
	val crc: Long,
	val data: ByteArray,
)

fun findAdvzip(): File? {
	System.getenv("ADVZIP")?.let { override ->
		return File(override).takeIf { it.canExecute() }
	}
	val dirs =
		System.getenv("PATH").orEmpty().split(File.pathSeparator) +
			listOf("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin")
	return dirs.map { File(it, "advzip") }.firstOrNull { it.canExecute() }
}

// Preallocation hint for deflateBest's output buffer: assume roughly 3:1
// compression, plus slack so empty/tiny inputs don't start at zero capacity.
// The buffer grows as needed; these only avoid early re-allocations.
val assumedDeflateRatio = 3
val deflateOutputSlackBytes = 64

fun deflateBest(data: ByteArray): RecompressedData {
	val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
	deflater.setInput(data)
	deflater.finish()
	val out = ByteArrayOutputStream(data.size / assumedDeflateRatio + deflateOutputSlackBytes)
	val buf = ByteArray(DEFAULT_BUFFER_SIZE)
	while (!deflater.finished()) {
		out.write(buf, 0, deflater.deflate(buf))
	}
	deflater.end()
	val crc = CRC32().apply { update(data) }.value
	return RecompressedData(ZipEntry.DEFLATED, crc, out.toByteArray())
}

fun leU16(
	bytes: ByteArray,
	offset: Int,
): Int = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

fun leU32(
	bytes: ByteArray,
	offset: Int,
): Long = leU16(bytes, offset).toLong() or (leU16(bytes, offset + 2).toLong() shl 16)

// java.util.zip has no API to read entry data without inflating it, so walk
// the central directory by hand.
fun readRawZipEntries(zipFile: File): Map<String, RecompressedData> {
	val bytes = zipFile.readBytes()
	var eocd = bytes.size - 22
	while (eocd >= 0 && leU32(bytes, eocd) != 0x06054b50L) {
		eocd--
	}
	require(eocd >= 0) { "EOCD not found in ${zipFile.name}" }
	val count = leU16(bytes, eocd + 10)
	var pos = leU32(bytes, eocd + 16).toInt()
	val result = LinkedHashMap<String, RecompressedData>(count * 2)
	repeat(count) {
		require(leU32(bytes, pos) == 0x02014b50L) { "bad central directory record in ${zipFile.name}" }
		val method = leU16(bytes, pos + 10)
		val crc = leU32(bytes, pos + 16)
		val compressedSize = leU32(bytes, pos + 20).toInt()
		val nameLen = leU16(bytes, pos + 28)
		val extraLen = leU16(bytes, pos + 30)
		val commentLen = leU16(bytes, pos + 32)
		val headerOffset = leU32(bytes, pos + 42).toInt()
		val name = String(bytes, pos + 46, nameLen, Charsets.UTF_8)
		val dataOffset = headerOffset + 30 + leU16(bytes, headerOffset + 26) + leU16(bytes, headerOffset + 28)
		result[name] = RecompressedData(method, crc, bytes.copyOfRange(dataOffset, dataOffset + compressedSize))
		pos += 46 + nameLen + extraLen + commentLen
	}
	return result
}

// Compresses all entries in one advzip run (a per-file invocation would pay
// process startup ~2000 times). Returns null on failure so the caller can
// fall back to Deflater.
fun advzipCompress(
	entries: Map<String, ByteArray>,
	workDir: File,
	advzip: File,
	advzipArgs: List<String>,
): Map<String, RecompressedData>? {
	val workZip = File.createTempFile("advzip-work", ".zip", workDir)
	try {
		ZipOutputStream(BufferedOutputStream(FileOutputStream(workZip))).use { zos ->
			for ((name, data) in entries) {
				// STORED: advzip recompresses every entry anyway, so don't
				// waste time deflating here.
				val entry = ZipEntry(name)
				entry.method = ZipEntry.STORED
				entry.size = data.size.toLong()
				entry.crc = CRC32().apply { update(data) }.value
				entry.time = 0L
				zos.putNextEntry(entry)
				zos.write(data)
				zos.closeEntry()
			}
		}

		val process =
			ProcessBuilder(listOf(advzip.absolutePath, "-z", "-q") + advzipArgs + workZip.absolutePath)
				.redirectErrorStream(true)
				.start()
		val output = process.inputStream.bufferedReader().readText()
		if (process.waitFor() != 0) {
			project.logger.warn("advzip failed, falling back to Deflater: $output")
			return null
		}
		return readRawZipEntries(workZip)
	} finally {
		workZip.delete()
	}
}

// Minimal zip writer that can emit pre-compressed (raw deflate) entry data,
// which ZipOutputStream cannot. Timestamps are zeroed for deterministic
// output (-X); STORED entry data is 4-byte aligned via zero-padded extra
// fields (zipalign parity, so the runtime can mmap uncompressed assets).
// No zip64 support: APKs stay under 4 GiB / 65535 entries.
class RawZipWriter(
	file: File,
) : Closeable {
	private class CentralRecord(
		val nameBytes: ByteArray,
		val method: Int,
		val crc: Long,
		val compressedSize: Long,
		val size: Long,
		val headerOffset: Long,
	)

	private val out = BufferedOutputStream(FileOutputStream(file))
	private val central = mutableListOf<CentralRecord>()
	private var offset = 0L

	private fun u16(value: Int) {
		out.write(value and 0xFF)
		out.write((value ushr 8) and 0xFF)
		offset += 2
	}

	private fun u32(value: Long) {
		require(value in 0..0xFFFFFFFFL) { "zip64 required but not supported (value $value)" }
		for (shift in 0..24 step 8) {
			out.write(((value ushr shift) and 0xFF).toInt())
		}
		offset += 4
	}

	private fun raw(bytes: ByteArray) {
		out.write(bytes)
		offset += bytes.size
	}

	fun addEntry(
		name: String,
		method: Int,
		crc: Long,
		size: Long,
		compressedSize: Long,
		data: InputStream,
	) {
		require(central.size < 0xFFFF) { "too many zip entries" }
		val nameBytes = name.toByteArray(Charsets.UTF_8)
		// Zero-padded extra field so STORED data starts on a 4-byte boundary
		val padding =
			if (method == ZipEntry.STORED) {
				((4 - (offset + 30 + nameBytes.size) % 4) % 4).toInt()
			} else {
				0
			}
		central.add(CentralRecord(nameBytes, method, crc, compressedSize, size, offset))
		u32(0x04034b50L)
		u16(20) // version needed to extract
		u16(0x800) // general purpose flags: UTF-8 names
		u16(method)
		u16(0) // dos time
		u16(0) // dos date
		u32(crc)
		u32(compressedSize)
		u32(size)
		u16(nameBytes.size)
		u16(padding) // extra field length
		raw(nameBytes)
		raw(ByteArray(padding))
		var copied = 0L
		val buf = ByteArray(DEFAULT_BUFFER_SIZE)
		while (true) {
			val n = data.read(buf)
			if (n < 0) break
			out.write(buf, 0, n)
			copied += n
		}
		offset += copied
		require(copied == compressedSize) { "entry $name: wrote $copied bytes, expected $compressedSize" }
	}

	override fun close() {
		val cdStart = offset
		for (record in central) {
			u32(0x02014b50L)
			u16(20) // version made by
			u16(20) // version needed to extract
			u16(0x800)
			u16(record.method)
			u16(0) // dos time
			u16(0) // dos date
			u32(record.crc)
			u32(record.compressedSize)
			u32(record.size)
			u16(record.nameBytes.size)
			u16(0) // extra field length
			u16(0) // comment length
			u16(0) // disk number
			u16(0) // internal attributes
			u32(0L) // external attributes
			u32(record.headerOffset)
			raw(record.nameBytes)
		}
		val cdSize = offset - cdStart
		u32(0x06054b50L)
		u16(0)
		u16(0)
		u16(central.size)
		u16(central.size)
		u32(cdSize)
		u32(cdStart)
		u16(0)
		out.close()
	}
}

fun recompressZip(
	inputZip: File,
	outputZip: File,
	noCompressExtensions: Set<String>,
	advzipArgs: List<String>?,
) {
	fun extensionOf(name: String) = name.substringAfterLast('.', "").lowercase()

	ZipFile(inputZip).use { zip ->
		val entries =
			zip
				.entries()
				.asSequence()
				.filter { !it.isDirectory }
				.toList()

		val deflatable = LinkedHashMap<String, ByteArray>()
		for (entry in entries) {
			if (extensionOf(entry.name) !in noCompressExtensions) {
				deflatable[entry.name] = zip.getInputStream(entry).readBytes()
			}
		}

		// advzip's 7z/zopfli deflate shaves ~4% off the deflated payload
		// (~2 MB per release APK) over Deflater BEST_COMPRESSION (ADFA-1167).
		// Without advzip, fall back to Deflater: same output as before
		// ADFA-1167. advzipArgs == null means advzip is intentionally skipped.
		val advzip = if (advzipArgs != null) findAdvzip() else null
		val advzipped =
			if (advzip != null && advzipArgs != null) {
				project.logger.lifecycle(
					"Compressing ${deflatable.size} entries with advzip ${advzipArgs.joinToString(" ")}: ${advzip.path}",
				)
				advzipCompress(deflatable, outputZip.parentFile, advzip, advzipArgs)
			} else {
				if (advzipArgs != null) {
					project.logger.lifecycle(
						"advzip not found; using Deflater BEST_COMPRESSION " +
							"(install advancecomp or set ADVZIP for a ~2 MB smaller APK)",
					)
				}
				null
			}

		RawZipWriter(outputZip).use { writer ->
			for (entry in entries) {
				if (extensionOf(entry.name) in noCompressExtensions) {
					// Force STORE for no-compress extensions, streaming
					// straight from the source zip
					zip.getInputStream(entry).use { input ->
						writer.addEntry(entry.name, ZipEntry.STORED, entry.crc, entry.size, entry.size, input)
					}
				} else {
					val data = deflatable.getValue(entry.name)
					val compressed = advzipped?.get(entry.name) ?: deflateBest(data)
					writer.addEntry(
						entry.name,
						compressed.method,
						compressed.crc,
						data.size.toLong(),
						compressed.data.size.toLong(),
						ByteArrayInputStream(compressed.data),
					)
				}
			}
		}
	}
}

fun signApk(apkFile: File) {
	project.logger.lifecycle("Signing APK: ${apkFile.name}")

	val isWindows = System.getProperty("os.name").lowercase().contains("windows")
	var signerExec = "apksigner"
	if (isWindows) {
		signerExec = "apksigner.bat"
	}

	val signingConfig =
		android.signingConfigs.findByName("common")
			?: android.signingConfigs.getByName("debug")

	project.logger.lifecycle("Signing Config: ${signingConfig.name}")

	val keystorePath = signingConfig.storeFile?.absolutePath ?: error("Keystore not found!")
	val keystorePassword = signingConfig.storePassword ?: error("Keystore password missing!")
	val keyAlias = signingConfig.keyAlias ?: error("Key alias missing!")
	val keyPassword = signingConfig.keyPassword ?: error("Key password missing!")

	val androidSdkDir =
		androidComponents.sdkComponents.sdkDirectory
			.get()
			.asFile.absolutePath
	val apkSignerPath: File =
		File(androidSdkDir, "build-tools")
			.listFiles()
			?.filter { it.isDirectory && File(it, signerExec).exists() }
			?.maxByOrNull { it.name } // pick the highest version
			?.resolve(signerExec)
			?: error("Could not find apksigner in any build-tools directory")

	project.logger.lifecycle("APK Signer: ${apkSignerPath.absolutePath}")

	ant.withGroovyBuilder {
		"exec"(
			"executable" to apkSignerPath.absolutePath,
			"failonerror" to "true",
		) {
			"arg"("value" to "sign")
			"arg"("value" to "--v3-signing-enabled")
			"arg"("value" to "true")
			"arg"("value" to "--v2-signing-enabled")
			"arg"("value" to "true")
			"arg"("value" to "--ks")
			"arg"("value" to keystorePath)
			"arg"("value" to "--ks-key-alias")
			"arg"("value" to keyAlias)
			"arg"("value" to "--ks-pass")
			"arg"("value" to "pass:$keystorePassword")
			"arg"("value" to "--key-pass")
			"arg"("value" to "pass:$keyPassword")
			"arg"("value" to apkFile.absolutePath)
		}
	}
}

val devAssetsBaseUrl = "https://dev-assets.appdevforall.org"

val debugAssets =
	listOf(
		Asset(
			"assets/android-sdk-arm64-v8a.zip",
			"$devAssetsBaseUrl/debug/android-sdk-arm64-v8a.zip",
		),
		Asset(
			"assets/android-sdk-armeabi-v7a.zip",
			"$devAssetsBaseUrl/debug/android-sdk-armeabi-v7a.zip",
		),
		Asset(
			"assets/bootstrap-arm64-v8a.zip",
			"$devAssetsBaseUrl/debug/bootstrap-arm64-v8a.zip",
		),
		Asset(
			"assets/bootstrap-armeabi-v7a.zip",
			"$devAssetsBaseUrl/debug/bootstrap-armeabi-v7a.zip",
		),
		Asset(
			"assets/documentation.db",
			"$devAssetsBaseUrl/debug/documentation.db",
		),
		Asset(
			"assets/$GRADLE_DISTRIBUTION_ARCHIVE_NAME",
			"$devAssetsBaseUrl/debug/$GRADLE_DISTRIBUTION_ARCHIVE_NAME",
		),
		Asset(
			"assets/$GRADLE_API_NAME_JAR_ZIP",
			"$devAssetsBaseUrl/debug/$GRADLE_API_NAME_JAR_ZIP",
		),
		Asset(
			"assets/localMvnRepository.zip",
			"$devAssetsBaseUrl/debug/localMvnRepository.zip",
		),
		Asset(
			"assets/core.cgt",
			"$devAssetsBaseUrl/debug/core.cgt",
		),
	)

val releaseAssets =
	listOf(
		Asset(
			"assets/release/common/data/common/$GRADLE_DISTRIBUTION_ARCHIVE_NAME.br",
			"$devAssetsBaseUrl/release/$GRADLE_DISTRIBUTION_ARCHIVE_NAME.br",
		),
		Asset(
			"assets/release/common/data/common/$GRADLE_API_NAME_JAR_BR",
			"$devAssetsBaseUrl/release/$GRADLE_API_NAME_JAR_BR",
		),
		Asset(
			"assets/release/common/data/common/localMvnRepository.zip.br",
			"$devAssetsBaseUrl/release/localMvnRepository.zip.br",
		),
		Asset(
			"assets/release/common/database/documentation.db.br",
			"$devAssetsBaseUrl/release/documentation.db.br",
		),
		Asset(
			"assets/release/v7/data/common/android-sdk.zip.br",
			"$devAssetsBaseUrl/release/v7/android-sdk.zip.br",
		),
		Asset(
			"assets/release/v7/data/common/bootstrap.zip.br",
			"$devAssetsBaseUrl/release/v7/bootstrap.zip.br",
		),
		Asset(
			"assets/release/v8/data/common/android-sdk.zip.br",
			"$devAssetsBaseUrl/release/v8/android-sdk.zip.br",
		),
		Asset(
			"assets/release/v8/data/common/bootstrap.zip.br",
			"$devAssetsBaseUrl/release/v8/bootstrap.zip.br",
		),
		Asset(
			"assets/release/common/data/common/core.cgt.br",
			"$devAssetsBaseUrl/release/core.cgt.br",
		),
	)

val assetsSkip =
	providers
		.gradleProperty("assetsSkip")
		.map { it.split(',') }
		.orElse(emptyList())

tasks.register<DevAssetsDownloadTask>("assetsDownloadDebug") {
	group = "setup"
	description = "Download and verify debug assets"
	assets.set(debugAssets)
	skipped.set(assetsSkip)
	rootDir.set(rootProject.layout.projectDirectory)
}

tasks.register<DevAssetsDownloadTask>("assetsDownloadRelease") {
	group = "setup"
	description = "Download and verify release assets"
	assets.set(releaseAssets)
	skipped.set(assetsSkip)
	rootDir.set(rootProject.layout.projectDirectory)
}
