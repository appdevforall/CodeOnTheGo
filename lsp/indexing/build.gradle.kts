import com.itsaky.androidide.build.config.BuildConfig

plugins {
	alias(libs.plugins.android.library)
	alias(libs.plugins.kotlin.android)
}

android {
	namespace = "${BuildConfig.PACKAGE_NAME}.lsp.indexing"
}

dependencies {
	api(libs.androidx.annotation)
	api(libs.androidx.sqlite.ktx)
	api(libs.androidx.sqlite.framework)
	api(libs.kotlinx.coroutines.core)

	api(projects.logger)
	implementation(projects.shared)

	testImplementation(projects.testing.unit)
	testImplementation(libs.tests.kotlinx.coroutines)
}
