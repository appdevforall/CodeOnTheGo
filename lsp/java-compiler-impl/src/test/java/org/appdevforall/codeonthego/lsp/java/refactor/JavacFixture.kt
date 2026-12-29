package org.appdevforall.codeonthego.lsp.java.refactor

import com.itsaky.androidide.javac.config.JavacConfigProvider
import jdkx.tools.JavaFileManager
import jdkx.tools.JavaFileObject
import jdkx.tools.SimpleJavaFileObject
import jdkx.tools.StandardJavaFileManager
import jdkx.tools.StandardLocation
import openjdk.source.tree.CompilationUnitTree
import openjdk.source.util.JavacTask
import openjdk.source.util.Trees
import openjdk.tools.javac.api.JavacTool
import org.appdevforall.codeonthego.lsp.refactor.RewriteSpan
import java.io.File
import java.net.URI

/**
 * One attributed compile of a source string, with no project model and no tooling API.
 *
 * The Robolectric `JavaLSPTest` harness cannot serve this layer: it boots the Gradle tooling API in a
 * separate process, which needs a resolved project and does not start at all in some environments.
 * Everything the extract-variable analysis needs is a `CompilationUnitTree` plus `Trees`, and
 * `JavacTool` supplies both directly, so these tests are hermetic and run in milliseconds.
 */
class JavacFixture(
	val text: String,
	fileName: String = "Fixture.java",
) : AutoCloseable {
	val task: JavacTask
	val root: CompilationUnitTree

	// The manager has to outlive the task -- javac reads through it lazily -- so it is held here and
	// closed with the fixture rather than around the compile.
	private val fileManager: JavaFileManager

	val trees: Trees get() = Trees.instance(task)

	init {
		val tool = JavacTool.create()
		fileManager = platformFileManager(tool)
		val source =
			object : SimpleJavaFileObject(URI.create("string:///$fileName"), JavaFileObject.Kind.SOURCE) {
				override fun getCharContent(ignoreEncodingErrors: Boolean): CharSequence = text
			}

		task = tool.getTask(null, fileManager, null, listOf("-proc:none", "-g"), null, listOf(source))
		root = task.parse().first()
		// Attribution is what fills in types and elements; without it getTypeMirror answers nothing.
		task.analyze()
	}

	override fun close() = fileManager.close()

	/**
	 * The offset immediately after [prefix]'s first occurrence.
	 *
	 * Prefer this over `indexOf(x) + n`: one character into `a + b * c` sits inside `a` and resolves to
	 * that identifier, not to the binary expression, so a delta silently tests a different candidate
	 * than the case name claims.
	 */
	fun cursorAfter(prefix: String): Int {
		val index = text.indexOf(prefix)
		require(index >= 0) { "the fixture contains no '$prefix'" }
		return index + prefix.length
	}

	/** The plan for a cursor placed just after [prefix]. */
	fun planAfter(
		prefix: String,
		documentVersion: Int = 1,
	): ExtractionPlan {
		val cursor = cursorAfter(prefix)
		return buildExtractionPlan(task, root, text, cursor, cursor, documentVersion)
	}

	/**
	 * The file as it reads after extracting at [prefix] into [name], picking the rung labelled [scope].
	 *
	 * This is the assertion that actually matters for the rewrite bugs: a span or ordering error shows up
	 * as broken source here, where comparing a `RewriteSpan` in isolation hides it.
	 */
	fun applyAfter(
		prefix: String,
		name: String,
		scope: ScopeLabel? = null,
		replaceAll: Boolean = false,
	): String {
		val plan = planAfter(prefix)
		val candidate = plan.candidates.firstOrNull() ?: error("no candidate after '$prefix'")
		val option =
			if (scope == null) {
				candidate.scopes.first()
			} else {
				candidate.scopes.firstOrNull { it.label == scope }
					?: error("no scope $scope in ${candidate.scopes.map { it.label }}")
			}
		val rewrite =
			buildExtractVariableRewrite(
				fileText = plan.fileText,
				candidateSpan = candidate.span,
				declaredType = candidate.declaredType,
				scope = option,
				name = name,
				replaceAll = replaceAll,
			) ?: error("no rewrite for '$prefix' in scope '${option.label}'")
		return text.substring(0, rewrite.span.start) + rewrite.newText + text.substring(rewrite.span.end)
	}

	/** The extract-method plan for a bare cursor placed just after [prefix]. */
	fun methodPlanAfter(
		prefix: String,
		documentVersion: Int = 1,
	): ExtractMethodPlan {
		val cursor = cursorAfter(prefix)
		return buildExtractMethodPlan(task, root, text, cursor, cursor, documentVersion)
	}

	/**
	 * The extract-method plan for a selection covering [selection] verbatim.
	 *
	 * Selecting by text rather than by offsets keeps a case readable and makes a snap-outward test say
	 * what it means: the selection is written exactly as a finger would have dragged it.
	 */
	fun methodPlanOver(
		selection: String,
		documentVersion: Int = 1,
	): ExtractMethodPlan {
		val start = text.indexOf(selection)
		require(start >= 0) { "the fixture contains no '$selection'" }
		return buildExtractMethodPlan(task, root, text, start, start + selection.length, documentVersion)
	}

	/** The file as it reads after applying [plan]'s candidate at [index] under [name]. */
	fun applyMethod(
		plan: ExtractMethodPlan,
		name: String,
		index: Int = 0,
	): String {
		val candidate = plan.candidates.getOrNull(index) ?: error("no candidate at $index: ${plan.refusal}")
		val rewrites = buildExtractMethodRewrites(plan.fileText, candidate, name) ?: error("no rewrite for '$name'")
		var result = text
		// Descending, as the language client applies them: an earlier edit must not shift a later one.
		// Asserted rather than imposed -- re-sorting here would keep every caller green if the
		// production sort were dropped.
		check(rewrites == rewrites.sortedByDescending { it.span.start }) {
			"rewrites are not in descending document order: ${rewrites.map { it.span.start }}"
		}
		rewrites.forEach { rewrite ->
			result = result.substring(0, rewrite.span.start) + rewrite.newText + result.substring(rewrite.span.end)
		}
		return result
	}
}

/** Whether [source] compiles on its own, which is what most of these findings are really about. */
fun compiles(source: String): Boolean {
	val tool = JavacTool.create()
	val file =
		object : SimpleJavaFileObject(URI.create("string:///Probe.java"), JavaFileObject.Kind.SOURCE) {
			override fun getCharContent(ignoreEncodingErrors: Boolean): CharSequence = source
		}
	val diagnostics = mutableListOf<String>()
	// Nothing here outlives analyze(), so the manager is scoped to the probe rather than leaked per call.
	platformFileManager(tool).use { fileManager ->
		val task =
			tool.getTask(
				null,
				fileManager,
				{ d -> if (d.kind.name == "ERROR") diagnostics += d.getMessage(null) },
				listOf("-proc:none"),
				null,
				listOf(file),
			)
		task.analyze()
	}
	if (diagnostics.isNotEmpty()) println("  compile errors: $diagnostics")
	return diagnostics.isEmpty()
}

/**
 * A file manager whose platform classes are android.jar's, with modules off, as `CompileBatch` sets
 * up an Android module.
 *
 * The bundled javac reads class files only up to Java 17. With modules on it takes the platform from
 * the running JVM's system image, which on the Java 21 test JVM it cannot read ("Unable to find
 * package java.lang"), and every case fails before it starts (ADFA-7727). android.jar's classes
 * are Java 8 class files. `CompileBatch` sets the module switch itself before each compile.
 */
private fun platformFileManager(tool: JavacTool): StandardJavaFileManager {
	JavacConfigProvider.disableModules()
	return tool.getStandardFileManager(null, null, null).apply {
		setLocation(StandardLocation.PLATFORM_CLASS_PATH, listOf(androidJar))
	}
}

private val androidJar: File by lazy {
	val path =
		requireNotNull(System.getProperty("cogo.test.androidJar")) {
			"cogo.test.androidJar is not set; lsp/java-compiler-impl/build.gradle.kts sets it for the Gradle test task"
		}
	File(path).also { require(it.isFile) { "$it is not a file; install the SDK platform it names" } }
}
