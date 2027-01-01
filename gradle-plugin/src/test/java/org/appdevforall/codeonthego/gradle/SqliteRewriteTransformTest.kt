@file:Suppress("ktlint:standard:max-line-length")

package org.appdevforall.codeonthego.gradle

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.gradle.sqlite.Compiler
import org.appdevforall.codeonthego.gradle.sqlite.JavaSource
import org.appdevforall.codeonthego.gradle.sqlite.TestJars
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_SQLITE_DEBUGGER_AAR
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_SQLITE_DEBUGGER_ENABLED
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_SQLITE_REWRITE_RUNTIME_AAR
import org.appdevforall.codeonthego.utils.FileProvider
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * A real build, not a dry run: AGP runs the ASM transform of a variant over a class in a local AAR, and the
 * transformed class refers to requery. The check of the classpath passes because stand-in jars hold the class
 * entries it looks for; nothing loads them.
 */
class SqliteRewriteTransformTest {
	private fun classesJar(classes: Map<String, ByteArray>): ByteArray {
		val bytes = ByteArrayOutputStream()
		ZipOutputStream(bytes).use { zip ->
			zip.putNextEntry(ZipEntry("META-INF/stand-in"))
			zip.closeEntry()
			for ((name, content) in classes) {
				zip.putNextEntry(ZipEntry("$name.class"))
				zip.write(content)
				zip.closeEntry()
			}
		}
		return bytes.toByteArray()
	}

	private fun aar(
		file: File,
		namespace: String,
		classes: Map<String, ByteArray>,
	): File =
		standIn(
			file,
			"AndroidManifest.xml" to
				"<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" package=\"$namespace\"/>".toByteArray(),
			"R.txt" to ByteArray(0),
			"classes.jar" to classesJar(classes),
		)

	/**
	 * AGP instruments the classes of dependencies with artifact transforms, which the dex builder triggers, not
	 * in the variant's transform task, so the output is in Gradle's transform cache, which every run of this test
	 * shares: the bytes of [read] in each jar that holds [marker]. [marker] names a class no earlier run used, so a
	 * hit is this run's.
	 */
	private fun transformedJarsWith(
		marker: String,
		read: String = marker,
	): List<ByteArray> {
		val cache = FileProvider.projectRoot().resolve("gradle-plugin/build/tmp/test/work/.gradle-test-kit/caches").toFile()
		return cache
			.walkTopDown()
			.filter { it.extension == "jar" && "/transforms/" in it.path }
			.mapNotNull { jar ->
				try {
					ZipFile(jar).use { zip ->
						if (zip.getEntry(marker) == null) null else zip.getEntry(read)?.let { zip.getInputStream(it).readBytes() }
					}
				} catch (e: IOException) {
					// the shared cache can hold a jar another run is still writing; named here in case it was the marker's
					println("Skipping unreadable transform cache jar ${jar.path}: $e")
					null
				}
			}.toList()
	}

	/** Real, empty classes: the dex builder reads them. */
	private fun requery(dir: File): File {
		val database =
			JavaSource(
				"io.requery.android.database.sqlite.SQLiteDatabase",
				"package io.requery.android.database.sqlite; public class SQLiteDatabase {}",
			)
		val classes = Compiler.compile(listOf(database)).map { (name, bytes) -> "$name.class" to bytes }
		return standIn(File(dir, "libs/requery.jar"), *classes.toTypedArray())
	}

	/** Every method with a loop calls the debugger, so without its classes the app's own unit tests would fail. */
	@Test
	fun `the app's unit tests have the debugger's classes, as they get checked ones`(
		@TempDir dir: File,
	) {
		val checks =
			JavaSource(
				"org.appdevforall.sqlitedebugger.engine.LoopChecks",
				"package org.appdevforall.sqlitedebugger.engine; public class LoopChecks { public static void check() {} }",
			)
		val debuggerAar = aar(File(dir, "sqlite-debugger-release.aar"), "org.appdevforall.sqlitedebugger", Compiler.compile(listOf(checks)))
		val runtimeAar = aar(File(dir, "sqlite-rewrite-runtime-release.aar"), "org.appdevforall.sqliterewrite", emptyMap())
		val project =
			copySampleProject(
				dir,
				"""
				android { compileSdk = 36 }
				dependencies { implementation(files("${requery(dir).invariantSeparatorsPath}")) }
				afterEvaluate {
					tasks.register("printUnitTestClasses") {
						val classpath = (tasks.getByName("testDemoDebugUnitTest") as Test).classpath
						inputs.files(classpath)
						doLast {
							fun bytes(name: String) = classpath.files.filter { it.exists() }.firstNotNullOfOrNull { entry ->
								(if (entry.isDirectory) fileTree(entry) else zipTree(entry)).files.find { it.path.endsWith(name) }?.readBytes()
							}
							println("CHECKED " + ("LoopChecks" in bytes("/x/Loops.class")!!.toString(Charsets.ISO_8859_1)))
							println("DEBUGGER " + (bytes("/sqlitedebugger/engine/LoopChecks.class") != null))
						}
					}
				}
				""".trimIndent(),
			)
		File(project.toFile(), "app/src/main/java/x/Loops.java").apply {
			parentFile.mkdirs()
			writeText("package x; public class Loops { static int f(int n) { int s = 0; while (n-- > 0) s += n; return s; } }")
		}
		val result =
			buildProject(
				task = ":app:printUnitTestClasses",
				projectDir = project,
				configureArgs = {
					it += "-P$PROPERTY_SQLITE_DEBUGGER_ENABLED=true"
					it += "-P$PROPERTY_SQLITE_DEBUGGER_AAR=${debuggerAar.absolutePath}"
					it += "-P$PROPERTY_SQLITE_REWRITE_RUNTIME_AAR=${runtimeAar.absolutePath}"
				},
			)
		assertThat(result.output).contains("CHECKED true")
		assertThat(result.output).contains("DEBUGGER true")
	}

	@Test
	fun `AGP's transform rewrites a class of a local AAR to call requery with Object arrays`(
		@TempDir dir: File,
	) {
		val daoName = "Dao${System.nanoTime()}"
		val library =
			Compiler
				.compile(
					listOf(
						JavaSource(
							"x.lib.$daoName",
							"package x.lib; public class $daoName { public Object q(android.database.sqlite.SQLiteDatabase db, String[] a) { return db.rawQuery(\"select 1\", a); } " +
								"public boolean probe(com.unknown.Row r) { return r.isString(0); } }",
						),
						JavaSource(
							"com.unknown.Row",
							"package com.unknown; public class Row { public boolean isString(int column) { return false; } }",
						),
						JavaSource(
							"androidx.room.EntityInsertAdapter",
							"package androidx.room; public abstract class EntityInsertAdapter { protected abstract void bind(Object statement, Object item); " +
								"public void insert(Object statement, Object[] items) { for (Object i : items) bind(statement, i); } }",
						),
						// It uses SQLite too, so both transforms rewrite it
						JavaSource(
							"x.lib.Provider",
							"package x.lib; import android.content.*; import android.net.Uri; public abstract class Provider extends ContentProvider { " +
								"android.database.sqlite.SQLiteDatabase db; public int bulkInsert(Uri u, ContentValues[] vs) { " +
								"for (ContentValues v : vs) db.insert(\"t\", null, v); return vs.length; } }",
						),
					),
				)
				// left out of the AAR, as an optional class a library references and the app does not ship
				.filterKeys { it != "com/unknown/Row" }
		val helperSource =
			FileProvider
				.projectRoot()
				.resolve("subprojects/sqlite-rewrite-runtime/src/main/java/org/appdevforall/sqliterewrite/SqliteRewriteRuntime.java")
				.toFile()
		// The helper's name is fixed, so its AAR also carries a class of this run's, to tell its transformed jar apart
		val markerName = "Marker${System.nanoTime()}"
		val helper =
			Compiler.compile(
				listOf(
					JavaSource("org.appdevforall.sqliterewrite.SqliteRewriteRuntime", helperSource.readText()),
					JavaSource(
						"org.appdevforall.sqliterewrite.$markerName",
						"package org.appdevforall.sqliterewrite; class $markerName {}",
					),
				),
				listOf(TestJars.androidJar, TestJars.androidxCoreJar),
			)
		val libAar = aar(File(dir, "libs/x.aar"), "x.lib", library)
		val runtimeAar = aar(File(dir, "sqlite-rewrite-runtime-release.aar"), "org.appdevforall.sqliterewrite", helper)
		val requery = requery(dir)
		// the debugger goes into the debug variants with the rewrite, and AGP reads its manifest
		val debuggerAar = aar(File(dir, "sqlite-debugger-release.aar"), "org.appdevforall.sqlitedebugger", emptyMap())
		val project =
			copySampleProject(
				dir,
				"""
				// the sample compiles against 33, which AGP's AAR metadata check rejects for its own view binding
				android { compileSdk = 36 }
				dependencies {
					implementation(files("${libAar.invariantSeparatorsPath}"))
					implementation(files("${requery.invariantSeparatorsPath}"))
				}
				""".trimIndent(),
			)

		val result =
			buildProject(
				task = ":app:dexBuilderDemoDebug",
				projectDir = project,
				configureArgs = {
					it += "-P$PROPERTY_SQLITE_DEBUGGER_ENABLED=true"
					it += "-P$PROPERTY_SQLITE_DEBUGGER_AAR=${debuggerAar.absolutePath}"
					it += "-P$PROPERTY_SQLITE_REWRITE_RUNTIME_AAR=${runtimeAar.absolutePath}"
				},
			)

		assertThat(result.task(":app:checkDemoDebugSqliteRewriteClasspath")!!.outcome).isEqualTo(TaskOutcome.SUCCESS)
		assertThat(result.task(":app:transformDemoDebugClassesWithAsm")!!.outcome).isEqualTo(TaskOutcome.SUCCESS)
		// isString(I)Z names no SQLite type, so the owner that cannot be resolved is only reported through Gradle's logger,
		// at the calling method and line (the library's source is one line)
		val warning =
			"x.lib.$daoName.probe (line 1): com.unknown.Row cannot be resolved, so the rewrite cannot tell whether its isString(I)Z is " +
				"SQLiteCursor.isString, which it changes or rejects; the call is left as it is, and fails at run time if the owner " +
				"extends that class"
		assertThat(result.output).contains(warning)
		println("WARNING LINE: " + result.output.lines().first { warning in it })

		// the unmodified copy from extracting the AAR is in the cache too; the rewritten one is the other
		val daos = transformedJarsWith("x/lib/$daoName.class").map { bytes -> ClassNode().also { ClassReader(bytes).accept(it, 0) } }
		assertThat(daos).isNotEmpty()
		val rewritten =
			daos.filter { dao ->
				dao.methods
					.first { it.name == "q" }
					.instructions
					.filterIsInstance<MethodInsnNode>()
					.any { it.owner.startsWith("io/requery/") }
			}
		assertThat(rewritten).isNotEmpty()
		val q = rewritten.first().methods.first { it.name == "q" }
		val call = q.instructions.filterIsInstance<MethodInsnNode>().first { it.name == "rawQuery" }
		assertThat(call.owner).isEqualTo("io/requery/android/database/sqlite/SQLiteDatabase")
		assertThat(call.desc).isEqualTo("(Ljava/lang/String;[Ljava/lang/Object;)Landroid/database/Cursor;")
		assertThat(q.desc).isEqualTo("(Lio/requery/android/database/sqlite/SQLiteDatabase;[Ljava/lang/String;)Ljava/lang/Object;")

		// the debugger's own transform runs too, over the same library
		val room =
			transformedJarsWith("x/lib/$daoName.class", read = "androidx/room/EntityInsertAdapter.class").map { bytes ->
				ClassNode().also { ClassReader(bytes).accept(it, 0) }
			}
		val calls =
			room.map { adapter ->
				adapter.methods
					.first { it.name == "insert" }
					.instructions
					.filterIsInstance<MethodInsnNode>()
					.filter { it.owner == "org/appdevforall/sqlitedebugger/engine/RoomArrays" }
					.map { it.name }
			}
		assertThat(calls).contains(listOf("clear", "binding", "clear"))

		val providers =
			transformedJarsWith("x/lib/$daoName.class", read = "x/lib/Provider.class").map { bytes ->
				ClassNode().also { ClassReader(bytes).accept(it, 0) }
			}
		val provider = providers.first { p -> p.methods.any { it.name == "applyBatch" } }
		val bulkInsert = provider.methods.single { it.name == "bulkInsert" }.instructions
		assertThat(bulkInsert.filterIsInstance<MethodInsnNode>().map { it.owner.substringAfterLast('/') + "." + it.name })
			.containsExactly(
				"LoopChecks.check",
				"ContentArrays.inserting",
				"ContentArrays.loaded",
				"SQLiteDatabase.insert",
				"LoopChecks.check",
				"ContentArrays.leave",
				"ContentArrays.leave",
			).inOrder()
		assertThat(bulkInsert.filterIsInstance<MethodInsnNode>().first { it.name == "insert" }.owner).startsWith("io/requery/")

		// the injected helper AAR goes through the same transform: its class is rewritten to requery too
		val helpers =
			transformedJarsWith(
				"org/appdevforall/sqliterewrite/$markerName.class",
				read = "org/appdevforall/sqliterewrite/SqliteRewriteRuntime.class",
			).map { bytes -> ClassNode().also { ClassReader(bytes).accept(it, 0) } }
		assertThat(helpers).isNotEmpty()
		assertThat(
			helpers.any { helper ->
				helper.methods.any { method ->
					"io/requery/" in method.desc ||
						method.instructions.filterIsInstance<MethodInsnNode>().any { it.owner.startsWith("io/requery/") }
				}
			},
		).isTrue()
	}
}
