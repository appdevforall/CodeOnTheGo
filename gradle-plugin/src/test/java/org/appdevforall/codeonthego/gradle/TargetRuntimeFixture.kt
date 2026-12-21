package org.appdevforall.codeonthego.gradle

import com.itsaky.androidide.buildinfo.BuildInfo
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A stand-in for the target runtime AAR, for tests whose builds apply [TargetRuntimePlugin]. */
internal object TargetRuntimeFixture {
	const val RUNTIME_NAMESPACE = "${BuildInfo.PACKAGE_NAME}.targetruntime"
	const val PROVIDER = "org.appdevforall.codeonthego.targetruntime.TargetRuntimeInstaller"
	const val SERVICE = "org.appdevforall.codeonthego.targetruntime.TargetControlService"
	const val IDE_CERT_META = "org.appdevforall.codeonthego.targetruntime.IDE_CERT"

	/** A stand-in AAR with the runtime's manifest (keep it in step with target-runtime's), so the test needs no build of the real module. */
	fun writeRuntimeAar(dir: File): File {
		val aar = File(dir, "target-runtime.aar")
		if (aar.isFile) {
			return aar
		}
		val manifest =
			"""
			<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$RUNTIME_NAMESPACE">
				<queries><package android:name="${BuildInfo.PACKAGE_NAME}" /></queries>
				<application>
					<provider android:name="$PROVIDER" android:authorities="${'$'}{applicationId}.cotg-target-runtime" android:exported="true">
						<meta-data android:name="$IDE_CERT_META" android:value="sha256:${'$'}{cotgIdeCert}" />
					</provider>
					<service android:name="$SERVICE" android:exported="true" />
				</application>
			</manifest>
			""".trimIndent()
		ZipOutputStream(aar.outputStream()).use { zip ->
			zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
			zip.write(manifest.toByteArray())
			zip.closeEntry()
			zip.putNextEntry(ZipEntry("classes.jar"))
			zip.write(emptyJar())
			zip.closeEntry()
		}
		return aar
	}

	private fun emptyJar(): ByteArray {
		val bytes = ByteArrayOutputStream()
		ZipOutputStream(bytes).use { it.putNextEntry(ZipEntry("META-INF/")) }
		return bytes.toByteArray()
	}
}
