package org.appdevforall.codeonthego.gradle

import com.android.build.api.component.analytics.AnalyticsEnabledApplicationVariant
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.android.build.api.variant.ApplicationVariant
import com.android.build.api.variant.impl.ApplicationVariantImpl
import com.itsaky.androidide.buildinfo.BuildInfo
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_TARGET_RUNTIME_AAR
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.logging.Logging
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.Callable

/**
 * Adds the target runtime AAR (`:subprojects:target-runtime`, ADFA-7720) to the debuggable variants
 * of an app built with CoGo: the control channel CoGo uses to debug and profile the app without
 * Shizuku. Applied beside [JdwpPlugin] when `cotg.targetruntime.enabled` is true. The profiler's
 * release build (ADFA-7190 D1) is Phase 4's to add.
 */
class TargetRuntimePlugin : Plugin<Project> {
	companion object {
		private val logger = Logging.getLogger(TargetRuntimePlugin::class.java)
	}

	override fun apply(target: Project) {
		if (!target.plugins.hasPlugin(APP_PLUGIN)) {
			return
		}

		if (target.isTestEnv) {
			logger.lifecycle("Applying {} to project '{}'", javaClass.simpleName, target.path)
		}

		val runtimeAar =
			target.findProperty(PROPERTY_TARGET_RUNTIME_AAR)?.let { aarPath -> File(aarPath.toString()) }
				?: throw GradleException("TargetRuntimePlugin has been applied but no property '$PROPERTY_TARGET_RUNTIME_AAR' is set")

		if (!runtimeAar.isFile) {
			throw FileNotFoundException("Target runtime AAR file not found at '${runtimeAar.absolutePath}'")
		}

		target.extensions.getByType(ApplicationAndroidComponentsExtension::class.java).apply {
			onDebuggableVariants { variant ->
				variant.withRuntimeConfiguration {
					// Decided when the files are resolved: the applicationId is final only then.
					val runtimeFiles by lazy {
						if (variant.applicationId.get() == BuildInfo.PACKAGE_NAME) {
							// CoGo building itself: the runtime must never sit inside the IDE.
							logger.lifecycle(
								"Skipping target runtime AAR for variant '{}' of project '{}': this is CoGo itself",
								variant.name,
								target.path,
							)
							emptyList<File>()
						} else {
							listOf(runtimeAar)
						}
					}
					dependencies.add(target.dependencies.create(target.files(Callable { runtimeFiles })))
				}
			}
		}
	}

	private fun ApplicationVariant.withRuntimeConfiguration(action: Configuration.() -> Unit) {
		if (this is ApplicationVariantImpl) {
			variantDependencies.runtimeClasspath.action()
		} else if (this is AnalyticsEnabledApplicationVariant) {
			delegate.withRuntimeConfiguration(action)
		}
	}
}
