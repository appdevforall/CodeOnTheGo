import com.itsaky.androidide.build.config.BuildConfig

plugins {
	alias(libs.plugins.android.library)
}

description = "SQLite debugger for debug builds of apps built with Code on the Go (ADFA-7131)"

android {
	namespace = "org.appdevforall.sqlitedebugger"
	ndkVersion = BuildConfig.NDK_VERSION

	defaultConfig {
		// requery's minSdk, not MIN_SDK_FOR_APPS_BUILT_WITH_COGO: the debugger runs on requery's SQLite
		minSdk = 21
		// One AAR for both ABIs of the phones apps built with CoGo run on, unlike CoGo's own
		// modules: this module has no v7/v8 flavors (AndroidModuleConf).
		ndk {
			abiFilters.clear()
			abiFilters += listOf("arm64-v8a", "armeabi-v7a")
		}
		externalNativeBuild {
			cmake {
				arguments += "-DANDROID_STL=none"
			}
		}
		// The keep rules for the JNI-registered NativeBridge: an app's R8 would otherwise rename or strip them
		consumerProguardFiles("consumer-rules.pro")
	}

	compileOptions {
		sourceCompatibility = JavaVersion.VERSION_1_8
		targetCompatibility = JavaVersion.VERSION_1_8
	}

	testOptions {
		unitTests.isIncludeAndroidResources = true
	}

	buildFeatures {
		viewBinding = false
		buildConfig = false
	}

	externalNativeBuild {
		cmake {
			path = file("src/main/cpp/CMakeLists.txt")
			version = "3.31.0+"
		}
	}
}

// Set on the tasks, not the extension: the root build sets every KotlinCompile task's jvmTarget
// to 17, which overrides the extension and no longer matches compileOptions above.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
	compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
}

kotlin {
	compilerOptions {
		// Apps compile against this library with Code on the Go's on-device Kotlin compiler,
		// which can be older than the one that builds it (as in :plugin-api).
		apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
		languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
	}
}

dependencies {
	// For its statement hook only. The app brings its own copy, which can be older (RequeryStatementHook)
	compileOnly(projects.subprojects.sqliteAndroid)

	// Android provides org.json on a device
	testImplementation(libs.org.json)
	testImplementation(libs.tests.junit)
	testImplementation(libs.tests.google.truth)
	testImplementation(libs.tests.robolectric)
	testImplementation(libs.tests.androidx.test.core)
}
