import com.itsaky.androidide.build.config.BuildConfig

plugins {
	alias(libs.plugins.android.library)
}

android {
	namespace = "${BuildConfig.PACKAGE_NAME}.plugins.manager"

	lint {
		abortOnError = false
	}
}

kotlin {
	compilerOptions {
		optIn.add("org.appdevforall.codeonthego.plugins.base.InternalPluginApi")
	}
}

dependencies {
	api(projects.pluginApi)

	implementation(projects.actions)
	implementation(projects.common)
	implementation(projects.logger)
	implementation(projects.lookup)
	implementation(projects.preferences)
	implementation(projects.resources)
	implementation(projects.idetooltips)
	implementation(projects.shared)
	implementation(projects.subprojects.pebble)
	implementation(projects.subprojects.projects)

	implementation(libs.androidx.appcompat)
	implementation(libs.gson.v2101)
	implementation(libs.commons.compress)
	implementation(libs.tukaani.xz)

	testImplementation(libs.tests.junit)
	testImplementation(libs.tests.google.truth)
	testImplementation(libs.tests.robolectric)
}
