import com.itsaky.androidide.build.config.BuildConfig
import com.itsaky.androidide.plugins.extension.AssetSource

plugins {
	alias(libs.plugins.android.library)
	id("com.itsaky.androidide.build.external-assets")
}

android {
	namespace = "${BuildConfig.PACKAGE_NAME}.kt.analysis"
}

// Bumping the jar changes the Kotlin payload key (ADR 0020): run generate_assets.yml.
val ktAndroidRepo = "https://github.com/appdevforall/kotlin-android"
val ktAndroidVersion = "2.3.255"
val ktAndroidTag = "v$ktAndroidVersion-b006e8c"
val ktAndroidJarName = "analysis-api-standalone-embeddable-for-ide-$ktAndroidVersion-SNAPSHOT.jar"

// The jar as downloaded. Nothing consumes it directly: stripKtAndroidJar does.
val ktAndroidUnstripped: Configuration by configurations.creating {
	isCanBeConsumed = false
	isCanBeResolved = true
}

externalAssets {
	jarDependency("kt-android") {
		configuration = ktAndroidUnstripped.name
		source =
			AssetSource.External(
				url = uri("$ktAndroidRepo/releases/download/$ktAndroidTag/$ktAndroidJarName"),
				sha256Checksum = "0793c08f666157aa091055a498f9c231a42ced31ad5a019c9875cf814e719bbb",
			)
	}
}

// ADFA-7712: drop what the jar bundles that is not the compiler.
// - kotlin-reflect (kotlin/reflect/**, its Java 9 copy, service files, module files and R8 rules):
//   the app ships kotlin-reflect at the stdlib's version instead (below). The stdlib finds it through the app's
//   class loader, so it must not move with the compiler when the compiler is loaded on demand.
//   The jar calls only its public API (KClasses, KCallablesJvm, KTypesJvm, ReflectJvmMapping).
//   descriptors*.kotlin_module stay: they describe the compiler's own packages.
// - JLine (classes and resources): only the scripting REPL's ConsoleReplCommandReader uses it, and
//   nothing runs a REPL.
// - META-INF/versions: Android ignores multi-release entries; after the above it held only
//   StreamEx's Java 9 variant and a module-info.
// The unit tests compile and run against this same jar, so they see what the device sees.
val stripKtAndroidJar by tasks.registering(Jar::class) {
	archiveFileName.set("kt-android-stripped.jar")
	destinationDirectory.set(layout.buildDirectory.dir("ktAndroidStripped"))
	from({ ktAndroidUnstripped.map { zipTree(it) } }) {
		exclude("kotlin/reflect/**")
		exclude("META-INF/services/kotlin.reflect.*")
		exclude("META-INF/kotlin-reflection.kotlin_module")
		exclude("META-INF/descriptors.runtime.kotlin_module")
		exclude("META-INF/util.runtime.kotlin_module")
		exclude("META-INF/metadata.kotlin_module")
		exclude("META-INF/metadata.jvm.kotlin_module")
		exclude("META-INF/**/kotlin-reflect.pro")
		exclude("org/jetbrains/kotlin/org/jline/**")
		exclude("META-INF/maven/org.jline/**")
		exclude("META-INF/native-image/org.jline/**")
		exclude("META-INF/services/org/jline/**")
		exclude("META-INF/versions/**")
		exclude("META-INF/MANIFEST.MF")
	}
	duplicatesStrategy = DuplicatesStrategy.FAIL
	isPreserveFileTimestamps = false
	isReproducibleFileOrder = true
}

// ADFA-7712: :app dexes this jar into the stable part of the Kotlin payload (ADR 0020).
val ktAndroidStrippedElements: Configuration by configurations.creating {
	isCanBeConsumed = true
	isCanBeResolved = false
	attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named("cogo-kt-android-stripped")) }
	outgoing.artifact(stripKtAndroidJar)
}

dependencies {
	api(files(stripKtAndroidJar))
	api(libs.common.kotlin.reflect)
}
