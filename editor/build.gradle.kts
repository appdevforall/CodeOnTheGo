import com.itsaky.androidide.build.config.BuildConfig

plugins {
	alias(libs.plugins.android.library)
	alias(libs.plugins.android.legacy.kapt)
	alias(libs.plugins.ksp)
}

android {
	namespace = "${BuildConfig.PACKAGE_NAME}.editor"
}

kapt {
	arguments {
		arg("eventBusIndex", "${BuildConfig.PACKAGE_NAME}.events.EditorEventsIndex")
	}
}

dependencies {
	ksp(projects.annotationProcessorsKsp)
	kapt(projects.annotationProcessors)

	api(libs.androidide.ts)
	api(libs.androidide.ts.java)
	api(libs.androidide.ts.json)
	api(libs.androidide.ts.kotlin)
	api(libs.androidide.ts.log)
	api(libs.androidide.ts.xml)
	api(projects.subprojects.treeSitterJavascript)
	api(libs.androidx.collection)
	api(platform(libs.sora.bom))
	api(libs.common.editor)

	api(projects.editorApi)
	api(projects.editorTreesitter)

	implementation(libs.androidx.annotation)
	implementation(libs.androidx.appcompat)
	implementation(libs.androidx.constraintlayout)
	implementation(libs.androidx.tracing)
	implementation(libs.androidx.tracing.ktx)

	implementation(libs.google.material)

	implementation(projects.actions)
	implementation(projects.annotations)
	implementation(projects.common)
	implementation(projects.eventbusAndroid)
	implementation(projects.eventbusEvents)
	implementation(projects.lexers)
	implementation(projects.shared)
	implementation(projects.resources)

	implementation(projects.lsp.api)
	implementation(projects.lsp.java)
	implementation(projects.lsp.kotlinShim)
	implementation(projects.lsp.xml)

	implementation(projects.idetooltips)

	testImplementation(projects.testing.unit)
	androidTestImplementation(projects.testing.android) {
		exclude(group = "org.appdevforall.codeonthego", module = "common")
	}
}
