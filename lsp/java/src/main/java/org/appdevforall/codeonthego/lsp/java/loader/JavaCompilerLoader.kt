/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.appdevforall.codeonthego.lsp.java.loader

import android.content.Context
import androidx.annotation.VisibleForTesting
import dalvik.system.DexClassLoader
import org.appdevforall.codeonthego.lsp.java.api.IJavaCompilerSession
import org.appdevforall.codeonthego.lsp.java.api.IJavaCompilerSessionFactory
import org.appdevforall.codeonthego.projects.api.Workspace
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.CompletableFuture

/**
 * Extracts the javac carrier APK from assets and loads it via [DexClassLoader] on first use,
 * so the vendored javac fork (ADFA-5053) is never resident in the main app dex or
 * classloaded until a real `.java`-file interaction actually needs it. Mirrors
 * `plugin-manager`'s `PluginLoader` construction -- the same lazy-`DexClassLoader` pattern
 * ADFA-5010's `KotlinCompilerLoader` (its ADR is not on stage yet) applies to the Kotlin Analysis API, a concurrent
 * sibling effort not yet merged into `stage` as of this change (see docs/adr/0021).
 */
class JavaCompilerLoader
	@VisibleForTesting
	constructor(
		private val context: Context,
		private val testFactory: IJavaCompilerSessionFactory?,
	) {
	constructor(context: Context) : this(context, null)

	@Volatile
	private var session: IJavaCompilerSession? = null

	private val carrierApk: File by lazy { extractCarrierApk() }

	private fun extractCarrierApk(): File {
		val dir = context.getDir(CARRIER_DIR_NAME, Context.MODE_PRIVATE)
		val dest = File(dir, CARRIER_APK_FILE_NAME)
		val markerFile = File(dir, "$CARRIER_APK_FILE_NAME.marker")

		// The main APK's own mtime as a cheap "has the app been updated/reinstalled since we
		// last extracted" marker -- avoids re-extracting on every process start.
		val currentMarker = File(context.applicationInfo.sourceDir).lastModified().toString()
		val previousMarker = runCatching { markerFile.readText() }.getOrNull()

		if (!dest.exists() || previousMarker != currentMarker) {
			logger.info("Extracting Java compiler carrier APK to {}", dest)
			context.assets.open(CARRIER_APK_ASSET_PATH).use { input ->
				dest.outputStream().use { output -> input.copyTo(output) }
			}
			markerFile.writeText(currentMarker)
		}

		return dest
	}

	/**
	 * Returns the current session, creating one (extracting the carrier APK and
	 * `DexClassLoader`-loading it if needed) on first call. Blocking, like the
	 * `JavaCompilerService`/`SourceFileManager` construction it replaces was already
	 * blocking when it ran inside `ensureProjectReset()`.
	 */
	fun getOrCreateSession(workspace: Workspace): IJavaCompilerSession {
		session?.let { return it }

		synchronized(this) {
			session?.let { return it }

			val factory = testFactory ?: loadFactory()
			val created = factory.create(workspace)
			session = created
			return created
		}
	}

	private fun loadFactory(): IJavaCompilerSessionFactory {
		val optimizedDir = File(context.codeCacheDir, "java_compiler_dex").apply { mkdirs() }
		val classLoader =
			CarrierClassLoader(
				carrierApk.absolutePath,
				optimizedDir.absolutePath,
				this::class.java.classLoader,
			)

		return classLoader
			.loadClass(FACTORY_CLASS_NAME)
			.getDeclaredConstructor()
			.newInstance() as IJavaCompilerSessionFactory
	}

	fun currentSession(): IJavaCompilerSession? = session

	/** Closes the session, if there is one. See [IJavaCompilerSession.close] for the returned future. */
	fun close(): CompletableFuture<Void> {
		synchronized(this) {
			try {
				return session?.close() ?: CompletableFuture.completedFuture(null)
			} finally {
				session = null
			}
		}
	}

	/**
	 * Takes google-java-format from the carrier, not from the app. The app has a copy too, for ktfmt,
	 * but without the javac parser that formatting Java needs, and a plain [DexClassLoader] asks its
	 * parent first (docs/adr/0021).
	 */
	private class CarrierClassLoader(
		dexPath: String,
		optimizedDirectory: String,
		parent: ClassLoader?,
	) : DexClassLoader(dexPath, optimizedDirectory, null, parent) {
		override fun loadClass(
			name: String,
			resolve: Boolean,
		): Class<*> =
			if (name.startsWith(GOOGLE_JAVA_FORMAT_PACKAGE)) {
				findLoadedClass(name) ?: findClass(name)
			} else {
				super.loadClass(name, resolve)
			}
	}

	companion object {
		private const val CARRIER_DIR_NAME = "java_compiler"
		private const val CARRIER_APK_FILE_NAME = "java-compiler-carrier.apk"
		private const val CARRIER_APK_ASSET_PATH = "data/common/$CARRIER_APK_FILE_NAME"
		private const val GOOGLE_JAVA_FORMAT_PACKAGE = "com.google.googlejavaformat."
		private const val FACTORY_CLASS_NAME =
			"org.appdevforall.codeonthego.lsp.java.compiler.JavaCompilerSessionFactoryImpl"
		private val logger = LoggerFactory.getLogger(JavaCompilerLoader::class.java)
	}
}
