import com.itsaky.androidide.plugins.conf.configureApiDump

plugins {
	alias(libs.plugins.android.library)
	alias(libs.plugins.kotlin.parcelize)
}

android {
	namespace = "org.appdevforall.codeonthego.plugins.api"
	compileSdk = 36

	defaultConfig {
		minSdk = 28
	}

	compileOptions {
		sourceCompatibility = JavaVersion.VERSION_17
		targetCompatibility = JavaVersion.VERSION_17
	}
}

kotlin {
	compilerOptions {
		// Emit metadata every supported on-device Kotlin compiler can read (<= 2.0.0), so a
		// device still on an older bundled toolchain keeps working after a KOTLIN_VERSION bump.
		// This jar ships in the plugin-api coordinate on-device plugins compile against.
		apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
		languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
		jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.ENABLE)
	}
}

// Set on the tasks, not the extension: the root build sets every KotlinCompile task to
// BuildConfig.JAVA_VERSION, and a task value beats the extension's. This published jar stays
// on Java 17 so plugin authors building on a JDK 17 can still compile against it.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
	compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

configureApiDump("release") {
	ignoredClasses.add("org.appdevforall.codeonthego.plugins.api.BuildConfig")
	nonPublicMarkers.add("org.appdevforall.codeonthego.plugins.base.InternalPluginApi")
}

dependencies {
	// Only include Android context for basic Android functionality
	compileOnly(libs.plugin.api.appcompat)
	compileOnly(libs.plugin.api.fragment.ktx)
	compileOnly(libs.plugin.api.material)

	api(libs.plugin.api.coroutines.core)

	// Logging goes through SLF4J, not android.util.Log. Not `compileOnly` like the Android artifacts
	// above: these classes run in the host's process, which already resolves slf4j-api and the IDE's
	// provider via :common -> :logger, so declaring it keeps the compile and runtime views the same.
	implementation(libs.tooling.slf4j)

	// Reads AI plugins' prompt config (ai.prompt.PromptConfigLoader). Host-side for the same reason as
	// slf4j: the loader runs in the host's process, so plugins stop bundling a YAML library of their own.
	implementation(libs.snakeyaml.engine)

	// Test dependencies
	testImplementation(libs.tests.junit)

	// KeystoreSecretStore reaches for android.util.Base64 and a real SharedPreferences, so its tests
	// need the framework on the JVM.
	testImplementation(libs.tests.robolectric)
	testImplementation(libs.tests.google.truth)
	testRuntimeOnly(libs.plugin.api.fragment.ktx)
}

tasks.register<Copy>("createPluginApiJar") {
	dependsOn("assembleRelease")
	from(layout.buildDirectory.file("intermediates/aar_main_jar/release/syncReleaseLibJars/classes.jar"))
	into(layout.buildDirectory.dir("libs"))
	rename { "plugin-api-1.0.0.jar" }
}
