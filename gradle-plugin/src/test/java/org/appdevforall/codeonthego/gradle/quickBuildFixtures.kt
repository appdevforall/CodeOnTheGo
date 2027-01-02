package org.appdevforall.codeonthego.gradle

import com.itsaky.androidide.buildinfo.BuildInfo
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_QUICK_BUILD_ENABLED
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_QUICK_BUILD_RUNTIME_AAR
import org.gradle.testkit.runner.BuildResult
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * An AGP release, the Gradle version a fixture runs it on, and the build-tools it pins.
 *
 * @property buildToolsVersion written into the fixture's `android {}` block, or null for AGP's
 *   default. AGP 8.7.3 defaults to build-tools 34, which a read-only SDK cannot install on demand.
 */
data class AgpToolchain(
	val agpVersion: String,
	val gradleVersion: String,
	val buildToolsVersion: String?,
) {
	override fun toString(): String = "AGP $agpVersion"

	companion object {
		val LATEST = AgpToolchain(BuildInfo.AGP_VERSION_LATEST, BuildInfo.AGP_VERSION_GRADLE_LATEST, null)

		/** The oldest AGP the plugin tests exercise (see `LogSenderPluginTest`). */
		val AGP_8_7 = AgpToolchain("8.7.3", "8.10.2", "35.0.0")
	}
}

internal const val RUNTIME_ONLY_PROVIDER_CLASS = "com.example.plumber.PlumberInstaller"
internal const val RUNTIME_ONLY_SERVICE_CLASS = "com.example.plumber.PlumberService"

/**
 * Writes a project whose `:app` depends on `:plumber` with `runtimeOnly`, so no `:plumber` class
 * is on the app's compile classpath. `:plumber` declares a non-final provider
 * ([RUNTIME_ONLY_PROVIDER_CLASS]) and a non-final service ([RUNTIME_ONLY_SERVICE_CLASS]), the
 * shape of LeakCanary's PlumberInstaller arriving through plumber-android. `:app` also depends on
 * `:common` with `implementation`, so one library's classes sit on both the compile and the
 * runtime classpath, as in any real project.
 *
 * @return the project root, under [dir].
 */
internal fun writeRuntimeOnlyComponentProject(
	dir: File,
	toolchain: AgpToolchain,
): File {
	val project = File(dir, "project").apply { mkdirs() }
	File(project, "settings.gradle.kts").writeText(
		"""
		pluginManagement {
			repositories {
				google()
				mavenCentral()
				gradlePluginPortal()
			}
		}
		dependencyResolutionManagement {
			repositories {
				google()
				mavenCentral()
			}
		}
		rootProject.name = "runtime-only-component"
		include(":app", ":plumber", ":common")
		""".trimIndent(),
	)
	File(project, "build.gradle.kts").writeText(
		"""
		plugins {
			id("com.android.application") version "${toolchain.agpVersion}" apply false
			id("com.android.library") version "${toolchain.agpVersion}" apply false
		}
		""".trimIndent(),
	)
	val app = File(project, "app")
	writeAndroidModule(app, "com.android.application", toolchain)
	File(app, "build.gradle.kts").appendText(
		"""
		android { namespace = "com.example.app" }
		dependencies {
			runtimeOnly(project(":plumber"))
			implementation(project(":common"))
		}
		""".trimIndent(),
	)
	val plumber = File(project, "plumber")
	writeAndroidModule(plumber, "com.android.library", toolchain)
	File(plumber, "build.gradle.kts").appendText("android { namespace = \"com.example.plumber\" }\n")
	writePlumberSources(plumber)
	val common = File(project, "common")
	writeAndroidModule(common, "com.android.library", toolchain)
	File(common, "build.gradle.kts").appendText("android { namespace = \"com.example.common\" }\n")
	File(common, "src/main/java/com/example/common").mkdirs()
	File(common, "src/main/java/com/example/common/Greeter.java").writeText(
		"package com.example.common;\n\npublic class Greeter {}\n",
	)
	return project
}

/**
 * Runs `:app:dexDebugQuickBuildPayload` - the proxy compile - on [project] with Quick Build on.
 *
 * @param configureArgs extra Gradle arguments, e.g. `--dry-run`.
 * @throws org.gradle.testkit.runner.UnexpectedBuildFailure when the build fails.
 */
internal fun buildQuickBuildPayload(
	project: File,
	toolchain: AgpToolchain,
	configureArgs: (MutableList<String>) -> Unit = {},
): BuildResult {
	val runtimeAar = writeQuickBuildRuntimeAar(project.parentFile)
	return buildProject(
		agpVersion = toolchain.agpVersion,
		gradleVersion = toolchain.gradleVersion,
		task = ":app:dexDebugQuickBuildPayload",
		projectDir = project.toPath(),
		configureArgs = {
			it.add("-P$PROPERTY_QUICK_BUILD_ENABLED=true")
			it.add("-P$PROPERTY_QUICK_BUILD_RUNTIME_AAR=${runtimeAar.absolutePath}")
			configureArgs(it)
		},
	)
}

private fun writeAndroidModule(
	module: File,
	plugin: String,
	toolchain: AgpToolchain,
) {
	File(module, "src/main").mkdirs()
	File(module, "src/main/AndroidManifest.xml").writeText("<manifest />\n")
	val buildTools = toolchain.buildToolsVersion?.let { "buildToolsVersion = \"$it\"" }.orEmpty()
	File(module, "build.gradle.kts").writeText(
		"""
		plugins { id("$plugin") }
		android {
			compileSdk = 36
			$buildTools
			defaultConfig { minSdk = 21 }
		}

		""".trimIndent(),
	)
}

private fun writePlumberSources(plumber: File) {
	File(plumber, "src/main/AndroidManifest.xml").writeText(
		"""
		<manifest xmlns:android="http://schemas.android.com/apk/res/android">
			<application>
				<provider
					android:name="$RUNTIME_ONLY_PROVIDER_CLASS"
					android:authorities="com.example.plumber.installer"
					android:exported="false" />
				<service
					android:name="$RUNTIME_ONLY_SERVICE_CLASS"
					android:exported="false" />
			</application>
		</manifest>
		""".trimIndent(),
	)
	val sources = File(plumber, "src/main/java/com/example/plumber").apply { mkdirs() }
	File(sources, "PlumberInstaller.java").writeText(
		"""
		package com.example.plumber;

		import android.content.ContentProvider;
		import android.content.ContentValues;
		import android.database.Cursor;
		import android.net.Uri;

		public class PlumberInstaller extends ContentProvider {
			@Override public boolean onCreate() { return true; }
			@Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) { return null; }
			@Override public String getType(Uri uri) { return null; }
			@Override public Uri insert(Uri uri, ContentValues values) { return null; }
			@Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
			@Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
		}
		""".trimIndent(),
	)
	File(sources, "PlumberService.java").writeText(
		"""
		package com.example.plumber;

		import android.app.Service;
		import android.content.Intent;
		import android.os.IBinder;

		public class PlumberService extends Service {
			@Override public IBinder onBind(Intent intent) { return null; }
		}
		""".trimIndent(),
	)
}

/**
 * A real zip with a class in its classes.jar: the payload dex task opens the runtime AAR as a
 * jar, and the real runtime's classes reach the proxy classpath twice (extracted, and through
 * the runtime configuration it is injected into), which D8 rejects unless deduplicated.
 */
private fun writeQuickBuildRuntimeAar(dir: File): File {
	val aar = File(dir, "quickbuild-runtime.aar")
	ZipOutputStream(aar.outputStream()).use { zip ->
		zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
		zip.write("<manifest package=\"org.appdevforall.codeonthego.quickbuild.runtime\" />\n".toByteArray())
		zip.closeEntry()
		zip.putNextEntry(ZipEntry("classes.jar"))
		zip.write(jarWithEmptyClass("org.appdevforall.codeonthego.quickbuild.runtime.QuickBuildAppComponentFactory"))
		zip.closeEntry()
	}
	return aar
}

/** A jar holding one empty, non-final, public class with a public no-arg constructor. */
internal fun jarWithEmptyClass(className: String): ByteArray {
	val internalName = className.replace('.', '/')
	val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
	writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", null)
	writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
		visitCode()
		visitVarInsn(Opcodes.ALOAD, 0)
		visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
		visitInsn(Opcodes.RETURN)
		visitMaxs(0, 0)
		visitEnd()
	}
	writer.visitEnd()
	val bytes = ByteArrayOutputStream()
	ZipOutputStream(bytes).use { zip ->
		zip.putNextEntry(ZipEntry("$internalName.class"))
		zip.write(writer.toByteArray())
		zip.closeEntry()
	}
	return bytes.toByteArray()
}
