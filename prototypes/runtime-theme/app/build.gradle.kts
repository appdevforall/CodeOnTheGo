plugins {
	id("com.android.application")
	id("org.jetbrains.kotlin.android")
	id("org.jetbrains.kotlin.plugin.compose")
}

android {
	namespace = "org.appdevforall.prototype.runtimetheme"
	compileSdk = 36
	buildToolsVersion = "36.0.0"
	defaultConfig {
		applicationId = "org.appdevforall.prototype.runtimetheme"
		// Both match CoGo; targetSdk 28 keeps the hidden AssetManager methods reachable.
		minSdk = 28
		targetSdk = 28
		versionCode = 1
		versionName = "0.1"
	}
	buildFeatures { compose = true }
	compileOptions {
		sourceCompatibility = JavaVersion.VERSION_17
		targetCompatibility = JavaVersion.VERSION_17
	}
	kotlinOptions { jvmTarget = "17" }
	lint { disable += "ExpiredTargetSdkVersion" }
}

dependencies {
	implementation("androidx.appcompat:appcompat:1.7.0")
	implementation("com.google.android.material:material:1.12.0")
	implementation(platform("androidx.compose:compose-bom:2024.02.00"))
	implementation("androidx.compose.material3:material3")
	implementation("io.github.Rosemoe.sora-editor:editor:0.23.6")
}
