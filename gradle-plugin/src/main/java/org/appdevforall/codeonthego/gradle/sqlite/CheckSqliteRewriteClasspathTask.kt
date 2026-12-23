package org.appdevforall.codeonthego.gradle.sqlite

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/**
 * Fails the build, before anything is compiled or rewritten, when the variant's runtime classpath
 * lacks what the rewritten classes load: requery itself, androidx.sqlite (whose interfaces requery
 * implements) and androidx.core (whose CancellationSignal requery's API takes, and the rewrite
 * converts android's signal to). requery reaches an app as a file dependency from `libs/`, which
 * brings none of its own dependencies.
 */
abstract class CheckSqliteRewriteClasspathTask : DefaultTask() {
	@get:Input
	abstract val variantName: Property<String>

	@get:Classpath
	abstract val runtimeClasspath: ConfigurableFileCollection

	/** Written on success, so an unchanged classpath is not scanned again. */
	@get:OutputFile
	abstract val stamp: RegularFileProperty

	@TaskAction
	fun check() {
		val files = runtimeClasspath.files
		val unreadable = linkedMapOf<File, String>()
		val missing = REQUIRED.filter { (_, entry) -> files.none { contains(it, entry, unreadable) } }
		if (missing.isNotEmpty()) {
			throw GradleException(message(variantName.get(), missing.map { it.first }, unreadable))
		}
		stamp.get().asFile.apply {
			parentFile.mkdirs()
			writeText("ok")
		}
	}

	companion object {
		internal const val REQUERY_ENTRY = "io/requery/android/database/sqlite/SQLiteDatabase.class"
		internal const val ANDROIDX_SQLITE_ENTRY = "androidx/sqlite/db/SupportSQLiteDatabase.class"
		internal const val ANDROIDX_CORE_ENTRY = "${SqliteRewriteRules.CORE_SIGNAL}.class"

		private val REQUIRED =
			listOf(
				"requery's SQLiteDatabase ($REQUERY_ENTRY)" to REQUERY_ENTRY,
				"androidx.sqlite's SupportSQLiteDatabase ($ANDROIDX_SQLITE_ENTRY)" to ANDROIDX_SQLITE_ENTRY,
				"androidx.core's CancellationSignal ($ANDROIDX_CORE_ENTRY)" to ANDROIDX_CORE_ENTRY,
			)

		/**
		 * Whether [file] (a class directory or a jar) holds [entry]. A jar that cannot be read counts as not
		 * holding it, and is recorded in [unreadable] with the cause, so the failure can name it.
		 */
		internal fun contains(
			file: File,
			entry: String,
			unreadable: MutableMap<File, String>,
		): Boolean =
			when {
				file.isDirectory -> {
					File(file, entry).isFile
				}

				file.isFile -> {
					try {
						ZipFile(file).use { it.getEntry(entry) != null }
					} catch (e: IOException) {
						unreadable.putIfAbsent(file, e.toString())
						false
					}
				}

				else -> {
					false
				}
			}

		internal fun message(
			variant: String,
			missing: List<String>,
			unreadable: Map<File, String> = emptyMap(),
		) = "cogo.sqliteDebugger=true moves the app to requery, but the runtime classpath of variant '$variant' has no " +
			missing.joinToString(" and no ") +
			". requery's AAR comes from the project's libs/ directory as a file dependency, which brings none of its own " +
			"dependencies: add requery's AAR to libs/ (implementation(files(\"libs/sqlite-android.aar\"))), androidx.sqlite " +
			"(implementation(\"androidx.sqlite:sqlite:<version>\"), or a library that depends on it, such as Room or WorkManager) " +
			"and androidx.core (implementation(\"androidx.core:core:<version>\"), or a library that depends on it, such as AppCompat). " +
			"Set cogo.sqliteDebugger=false in gradle.properties to build without them." +
			unreadable.entries.joinToString("") { (file, cause) -> "\nCould not read: ${file.path} ($cause)" }

		/** The tasks of a variant that must not start before the check: compiling and the rewrite itself. */
		internal fun guardedTaskNames(capitalizedVariant: String) =
			setOf(
				"compile${capitalizedVariant}JavaWithJavac",
				"compile${capitalizedVariant}Kotlin",
				"transform${capitalizedVariant}ClassesWithAsm",
			)
	}
}
