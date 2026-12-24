package org.appdevforall.codeonthego.gradle

import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.itsaky.androidide.buildinfo.BuildInfo
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_IDE_CERT
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_TARGET_RUNTIME_AAR
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.logging.Logging
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.Callable

/**
 * Adds the target runtime AAR (`:subprojects:target-runtime`, ADFA-7162) to the debuggable variants
 * of an app built with CoGo, so CoGo can debug it: the app attaches the debugger to itself.
 *
 * Also bakes `cotg.ide.cert` into the runtime's provider meta-data through the
 * [IDE_CERT_PLACEHOLDER] manifest placeholder: the runtime answers only a caller signed with that
 * certificate. Without the property the value is empty and the runtime refuses every caller, CoGo
 * included.
 */
class TargetRuntimePlugin : Plugin<Project> {
	companion object {
		private val logger = Logging.getLogger(TargetRuntimePlugin::class.java)

		/** Referenced by the runtime AAR's manifest; must be set wherever the AAR is merged, or the merge fails. */
		const val IDE_CERT_PLACEHOLDER = "cotgIdeCert"

		private val SHA256_HEX = Regex("[0-9a-f]{64}")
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

		val ideCert =
			target
				.findProperty(PROPERTY_IDE_CERT)
				?.toString()
				?.trim()
				?.lowercase()
				.orEmpty()
		if (!SHA256_HEX.matches(ideCert)) {
			logger.warn(
				"'{}' is not a SHA-256 digest; the target runtime in '{}' will refuse CoGo's calls",
				PROPERTY_IDE_CERT,
				target.path,
			)
		}

		// Adds android.permission.INTERNET to the debuggable variants: the debugger agent connects
		// over loopback TCP, so INTERNET is needed for debugging. Without it the app dies silently
		// in the attach.
		target.pluginManager.apply(JdwpPlugin::class.java)

		target.extensions.getByType(ApplicationAndroidComponentsExtension::class.java).apply {
			onDebuggableVariants { variant ->
				variant.manifestPlaceholders.put(IDE_CERT_PLACEHOLDER, ideCert)
				val runtimeConfiguration = variant.runtimeConfigurationOrNull()
				if (runtimeConfiguration == null) {
					logger.warn(
						"Not adding the target runtime to variant '{}' of project '{}': unrecognized variant type {}",
						variant.name,
						target.path,
						variant.javaClass.name,
					)
					return@onDebuggableVariants
				}
				runtimeConfiguration.apply {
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
}
