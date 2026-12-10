import com.itsaky.androidide.build.config.BuildConfig

plugins {
	id("com.android.library")
	id("kotlin-android")
}

android {
	namespace = "${BuildConfig.PACKAGE_NAME}.sqlite"

	// The device tests need only SQLite, not the IDE runner's :common (ADFA-7451)
	defaultConfig {
		testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
		// AndroidModuleConf's arguments are for that runner and the orchestrator
		testInstrumentationRunnerArguments.clear()
	}
}

dependencies {
	api(projects.subprojects.sqliteAndroid)
	api(libs.androidx.sqlite.api)
	// Robolectric can't load requery's library, so unit tests open through Android's (ADFA-7451)
	implementation(libs.androidx.sqlite.framework)

	testImplementation(projects.testing.unit)

	androidTestImplementation(libs.tests.androidx.junit)
	androidTestImplementation(libs.tests.androidx.test.core)
	androidTestImplementation(libs.tests.androidx.test.runner)
}
