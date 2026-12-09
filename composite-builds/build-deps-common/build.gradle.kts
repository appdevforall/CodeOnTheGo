import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("java")
    alias(libs.plugins.kotlin.jvm)
}

allprojects {
    plugins.withId("java-library") {
        java {
            sourceCompatibility = JavaVersion.VERSION_21
            targetCompatibility = JavaVersion.VERSION_21
        }
    }

    plugins.withId("org.jetbrains.kotlin.jvm") {
        kotlin {
            compilerOptions.jvmTarget.set(JvmTarget.JVM_21)
        }
    }
}
