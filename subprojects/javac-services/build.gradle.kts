import com.itsaky.androidide.build.config.BuildConfig

plugins {
	alias(libs.plugins.android.library)
}

android {
	namespace = "${BuildConfig.PACKAGE_NAME}.javac.services"

	buildTypes {
		release {
			isMinifyEnabled = false
		}
	}
}

dependencies {
	// Resident, so not in the carrier: `common` alone would bring about 100 of the app's libraries.
	compileOnly(libs.common.kotlin)
	compileOnly(libs.google.guava)
	compileOnly(projects.common)
	compileOnly(projects.logger)

	// The actual javac fork this module wraps -- bundled with this module wherever it ends up
	// (isolated carrier, per ADFA-5053).
	api(libs.composite.jdkCompiler)

	// Resident (see docs/adr/0021): must never be duplicated into the isolated carrier, so
	// these are compileOnly even though this module's own code (ReusableContext.kt, etc.)
	// references their types directly.
	compileOnly(libs.composite.javaCompiler)
	compileOnly(projects.subprojects.javacFs)

	// compileOnly (above) does not reach the test runtime classpath.
	testImplementation(libs.google.guava)
	testImplementation(projects.common)
	testImplementation(projects.logger)
	testImplementation(libs.composite.javaCompiler)
	testImplementation(projects.subprojects.javacFs)
	testImplementation(libs.tests.junit)
	testImplementation(libs.tests.google.truth)
	testImplementation(libs.tests.robolectric)
}
