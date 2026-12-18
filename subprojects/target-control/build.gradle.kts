import com.itsaky.androidide.build.config.BuildConfig

plugins {
	alias(libs.plugins.android.library)
}

description = "IDE side of the control channel to apps built with CoGo, replacing Shizuku (ADFA-7720)"

android {
	namespace = "${BuildConfig.PACKAGE_NAME}.targetcontrol"

	buildFeatures.aidl = true

	// The host tests run the binder on the JVM, where Binder and Log are stubs.
	testOptions.unitTests.isReturnDefaultValues = true

	sourceSets {
		named("main") {
			// The channel's AIDL lives in :subprojects:target-runtime (the app side). Compile the
			// SAME .aidl here instead of depending on that module: its manifest declares the
			// runtime's provider and exported service, which must never merge into CoGo's APK.
			aidl.srcDir("../target-runtime/src/main/aidl")
		}
	}
}

// The runtime's manifest leaves ${cotgIdeCert} for TargetRuntimePlugin to fill in user apps; the
// AAR must keep it unresolved, so only this module's test variants get an (empty) value.
androidComponents {
	onVariants { variant ->
		val tests = variant.hostTests.values + variant.deviceTests.values
		tests.forEach { it.manifestPlaceholders.put("cotgIdeCert", "") }
	}
}

tasks.withType<Test> {
	useJUnitPlatform()
}

dependencies {
	implementation(projects.logger)
	implementation(libs.common.kotlin.coroutines.android)

	// For TargetRuntimeContractTest only. A test dependency never reaches CoGo's manifest.
	testImplementation(projects.subprojects.targetRuntime)
	testImplementation(libs.tests.junit.jupiter)
	testImplementation(libs.tests.google.truth)
	testRuntimeOnly(libs.tests.junit.platformLauncher)
}
