import com.itsaky.androidide.build.config.BuildConfig

plugins {
	id("com.android.library")
	id("kotlin-android")
}

android {
	namespace = "${BuildConfig.PACKAGE_NAME}.lsp.indexing"

	// The device tests need only SQLite, not the IDE runner's :common (ADFA-7451)
	defaultConfig {
		testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
		// AndroidModuleConf's arguments are for that runner and the orchestrator
		testInstrumentationRunnerArguments.clear()
	}
}

dependencies {
	api(libs.androidx.annotation)
	api(libs.androidx.sqlite.ktx)
	api(projects.cogoSqlite)
	api(libs.kotlinx.coroutines.core)

	api(projects.logger)
	implementation(projects.shared)

	testImplementation(projects.testing.unit)
	testImplementation(libs.androidx.sqlite.framework)
	testImplementation(libs.tests.kotlinx.coroutines)

	androidTestImplementation(libs.tests.androidx.junit)
	androidTestImplementation(libs.tests.androidx.test.core)
	androidTestImplementation(libs.tests.androidx.test.runner)
}
