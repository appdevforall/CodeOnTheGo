package com.itsaky.androidide.plugins.conf

import com.google.protobuf.gradle.ProtobufExtension
import com.itsaky.androidide.build.config.BuildConfig
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import java.io.File

fun Project.configureProtoc(
	protobuf: ProtobufExtension,
	protocVersion: Provider<String>,
) {
	if (configureOnDeviceProtoc(protobuf)) return

	configureProtocArtifact(protobuf, protocVersion)
}

private fun Project.configureOnDeviceProtoc(protobuf: ProtobufExtension): Boolean {
	if (isTermuxAppPackageNameSet() || isTermuxJdk()) {
		// Search PATH in-process instead of running `which`: the configuration cache
		// rejects an external process started at configuration time.
		val searchPath = providers.environmentVariable("PATH").orNull.orEmpty()
		val protoc = findExecutableOnPath("protoc", searchPath)
		if (protoc == null) {
			logger.warn(
				"Unable to find an executable protoc on PATH for on-device build." +
					" Falling back to using maven artifact, which is likely to fail.",
			)
			return false
		}

		logger.lifecycle("Using protoc from ${protoc.absolutePath}")
		protobuf.protoc {
			path = protoc.absolutePath
		}

		return true
	}

	return false
}

/**
 * Returns the first executable regular file named [name] in the [path] entries, as `which`
 * would, or null if there is none. Unlike `which`, an empty entry does not mean the working
 * directory, since a daemon's working directory is arbitrary.
 */
internal fun findExecutableOnPath(
	name: String,
	path: String,
): File? =
	path
		.split(File.pathSeparator)
		.asSequence()
		.filter { it.isNotEmpty() }
		.map { File(it, name) }
		.firstOrNull { it.isFile && it.canExecute() }

fun Project.configureProtocArtifact(
	protobuf: ProtobufExtension,
	protocVersion: Provider<String>,
) {
	val protocModule = "com.google.protobuf:protoc:${protocVersion.get()}"
	logger.lifecycle("Using protoc module: $protocModule")

	protobuf.protoc {
		artifact = protocModule
	}
}

fun isTermuxAppPackageNameSet() = System.getenv("TERMUX_APP__PACKAGE_NAME") == BuildConfig.PACKAGE_NAME

fun isTermuxJdk() =
	System.getProperty("java.vendor") == "Termux" ||
		System.getProperty("java.vm.vendor") == "Termux"
