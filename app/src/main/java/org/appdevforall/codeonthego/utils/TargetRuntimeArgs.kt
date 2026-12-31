package org.appdevforall.codeonthego.utils

import android.content.Context
import org.appdevforall.codeonthego.quickbuild.ApkSigningCert
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_IDE_CERT
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_TARGET_RUNTIME_AAR
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_TARGET_RUNTIME_ENABLED
import org.slf4j.LoggerFactory

/** The Gradle arguments that add the debugger's target runtime to a build (ADFA-7162). */
object TargetRuntimeArgs {
	private val log = LoggerFactory.getLogger(TargetRuntimeArgs::class.java)

	private var ownCert: String? = null

	/**
	 * For a Run or Debug build. The plugin adds the runtime to debuggable variants only, and the
	 * runtime answers only a caller signed with CoGo's certificate, so the certificate goes too.
	 * Empty when the runtime is missing, as after a setup without free space: Run needs none, and Debug
	 * then says that it can't reach the app's debug support.
	 */
	fun forRunAndDebug(context: Context): List<String> {
		if (!Environment.TARGET_RUNTIME_AAR.isFile) {
			log.error("The target runtime is missing: {}", Environment.TARGET_RUNTIME_AAR)
			return emptyList()
		}
		val cert =
			ownCert ?: ApkSigningCert.ownSha256(context)?.also { ownCert = it }
		if (cert == null) {
			log.error("Cannot read CoGo's signing certificate; the target runtime will refuse CoGo")
		}
		return listOfNotNull(
			"-P$PROPERTY_TARGET_RUNTIME_ENABLED=true",
			"-P$PROPERTY_TARGET_RUNTIME_AAR=${Environment.TARGET_RUNTIME_AAR.absolutePath}",
			cert?.let { "-P$PROPERTY_IDE_CERT=$it" },
		)
	}
}
