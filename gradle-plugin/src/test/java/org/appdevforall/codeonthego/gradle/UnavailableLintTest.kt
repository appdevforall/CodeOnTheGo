package org.appdevforall.codeonthego.gradle

import com.android.build.gradle.internal.lint.AndroidLintAnalysisTask
import com.android.build.gradle.internal.lint.AndroidLintTextOutputTask
import com.android.build.gradle.tasks.ExtractAnnotations
import com.google.common.truth.Truth.assertThat
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.internal.TaskInternal
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class UnavailableLintTest {
	private val project: Project = ProjectBuilder.builder().build()

	@Test
	fun `AGP lint tasks are recognised by class, a user task named lint is not`() {
		val analyze = project.tasks.register("lintAnalyzeDebug", AndroidLintAnalysisTask::class.java).get()
		val report = project.tasks.register("lintDebug", AndroidLintTextOutputTask::class.java).get()
		val user = project.tasks.register("lintMarkdown", DefaultTask::class.java).get()

		assertThat(analyze.isAgpLintTask()).isTrue()
		assertThat(report.isAgpLintTask()).isTrue()
		assertThat(user.isAgpLintTask()).isFalse()
	}

	@Test
	fun `the lint classpath is read from the tasks that load lint`() {
		val analyze = project.tasks.register("lintAnalyzeDebug", AndroidLintAnalysisTask::class.java).get()
		val report = project.tasks.register("lintDebug", AndroidLintTextOutputTask::class.java).get()

		assertThat(analyze.lintToolClasspath()).isSameInstanceAs(analyze.lintTool.classpath)
		assertThat(report.lintToolClasspath()).isNull()
	}

	@Test
	fun `a library's annotation extraction is recognised, and its lint classpath is read`() {
		val extract = project.tasks.register("extractDebugAnnotations", ExtractAnnotations::class.java).get()

		assertThat(extract.isAgpAnnotationExtraction()).isTrue()
		assertThat(extract.isAgpLintTask()).isFalse()
		assertThat(extract.lintToolClasspath()).isSameInstanceAs(extract.lintTool.classpath)
	}

	@Test
	fun `skipped annotation extraction leaves an empty list for the next task and no old annotations`(
		@TempDir dir: File,
	) {
		val typedefs = File(dir, "out/typedefs.txt")
		val oldAnnotations = File(dir, "annotations.zip").apply { writeText("from an earlier build") }
		val extract = project.tasks.register("extractDebugAnnotations", ExtractAnnotations::class.java).get()
		extract.typedefFile.set(typedefs)
		extract.output.set(oldAnnotations)

		extract.skipAnnotationExtraction()

		assertThat((extract as TaskInternal).onlyIf.isSatisfiedBy(extract)).isFalse()
		assertThat(typedefs.readText()).isEmpty()
		assertThat(oldAnnotations.exists()).isFalse()
	}

	@Test
	fun `a classpath is resolvable only when every library is found`(
		@TempDir repo: File,
	) {
		project.repositories.maven { it.url = repo.toURI() }
		val missing =
			project.configurations.detachedConfiguration(
				project.dependencies.create("com.android.tools.lint:lint-gradle:32.3.1"),
			)

		assertThat(missing.isResolvable()).isFalse()
		assertThat(project.files(repo).isResolvable()).isTrue()
	}
}
