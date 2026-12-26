package org.appdevforall.codeonthego.gradle

import com.itsaky.androidide.buildinfo.BuildInfo
import org.appdevforall.codeonthego.utils.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A stand-in for the target runtime AAR, for tests whose builds apply [TargetRuntimePlugin]. */
internal object TargetRuntimeFixture {
	const val PROVIDER = "org.appdevforall.codeonthego.targetruntime.TargetRuntimeInstaller"
	const val IDE_CERT_META = "org.appdevforall.codeonthego.targetruntime.IDE_CERT"

	/** The real module's manifest, with no classes, so the test needs no build of the module. */
	fun writeRuntimeAar(dir: File): File {
		val aar = File(dir, "target-runtime.aar")
		if (aar.isFile) {
			return aar
		}
		val source =
			FileProvider
				.projectRoot()
				.resolve("subprojects/target-runtime/src/main/AndroidManifest.xml")
				.toFile()
				.readText()
		val manifest =
			source.replaceFirst("<manifest ", "<manifest package=\"${BuildInfo.PACKAGE_NAME}.targetruntime\" ")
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
