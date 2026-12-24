import com.itsaky.androidide.build.config.BuildConfig

plugins {
	alias(libs.plugins.android.library)
}

description = "Runtime added to debuggable apps built with CoGo, so CoGo can debug them without Shizuku (ADFA-7162)"

android {
	namespace = "${BuildConfig.PACKAGE_NAME}.targetruntime"

	defaultConfig {
		// Runs inside apps BUILT WITH CoGo, not inside the IDE.
		minSdk = BuildConfig.MIN_SDK_FOR_APPS_BUILT_WITH_COGO
		consumerProguardFiles("consumer-rules.pro")
	}

	compileOptions {
		// Java-only and Java 8, like :logsender - the AAR is injected as a bare file into user
		// projects and must not drag kotlin-stdlib or any other dependency in.
		sourceCompatibility = JavaVersion.VERSION_1_8
		targetCompatibility = JavaVersion.VERSION_1_8
	}

	buildFeatures.apply {
		viewBinding = false
		buildConfig = false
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
	testImplementation(libs.tests.junit.jupiter)
	testImplementation(libs.tests.google.truth)
	testRuntimeOnly(libs.tests.junit.platformLauncher)
	// Robolectric for the tests that need Android classes; it runs on JUnit 4, so the vintage engine
	// runs those beside the Jupiter tests.
	testImplementation(libs.tests.junit)
	testImplementation(libs.tests.robolectric)
	testRuntimeOnly(libs.tests.junit.vintageEngine)
}
