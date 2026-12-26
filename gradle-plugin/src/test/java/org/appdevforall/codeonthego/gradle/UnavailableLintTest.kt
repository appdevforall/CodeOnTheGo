package org.appdevforall.codeonthego.gradle

import com.android.build.gradle.internal.lint.AndroidLintAnalysisTask
import com.android.build.gradle.internal.lint.AndroidLintTextOutputTask
import com.android.build.gradle.tasks.ExtractAnnotations
import com.google.common.truth.Truth.assertThat
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.internal.TaskInternal
import org.gradle.internal.exceptions.DefaultMultiCauseException
import org.gradle.internal.resource.transport.http.HttpErrorStatusCodeException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.ConnectException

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
	fun `the lint libraries are read from the tasks that load lint`() {
		val lint = project.configurations.create("androidLintTool")
		val analyze = project.tasks.register("lintAnalyzeDebug", AndroidLintAnalysisTask::class.java).get()
		val report = project.tasks.register("lintDebug", AndroidLintTextOutputTask::class.java).get()
		analyze.lintTool.classpath.from(lint)

		assertThat(analyze.lintToolConfigurations()).containsExactly(lint)
		assertThat(report.lintToolConfigurations()).isEmpty()
	}

	@Test
	fun `a library's annotation extraction is recognised, and its lint libraries are read`() {
		val lint = project.configurations.create("androidLintTool")
		val extract = project.tasks.register("extractDebugAnnotations", ExtractAnnotations::class.java).get()
		extract.lintTool.classpath.from(lint)

		assertThat(extract.isAgpAnnotationExtraction()).isTrue()
		assertThat(extract.isAgpLintTask()).isFalse()
		assertThat(extract.lintToolConfigurations()).containsExactly(lint)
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
	fun `a missing lint library is a download failure offline, a wrong version online is not`(
		@TempDir repo: File,
	) {
		project.repositories.maven { it.url = repo.toURI() }
		val lint = project.configurations.create("androidLintTool")
		val analyze = project.tasks.register("lintAnalyzeDebug", AndroidLintAnalysisTask::class.java).get()
		analyze.lintTool.classpath.from(lint)
		assertThat(analyze.lintDownloadFailure()).isNull()

		project.dependencies.add(lint.name, "com.android.tools.lint:lint-gradle:99.9.9")
		assertThat(analyze.lintDownloadFailure()).isNull()

		project.gradle.startParameter.isOffline = true
		assertThat(analyze.lintDownloadFailure()).isNotNull()
	}

	@Test
	fun `online, no connection or an HTTP error is a download failure, a missing library is not`() {
		val noConnection = GradleException("Could not GET", ConnectException("Connection refused"))
		val filtered = GradleException("Could not GET", HttpErrorStatusCodeException("GET", "https://repo", 403, "Forbidden"))
		val notFound = GradleException("Could not find lint-gradle")

		assertThat(DefaultMultiCauseException("", notFound, noConnection).isDownloadFailure(offline = false)).isTrue()
		assertThat(DefaultMultiCauseException("", notFound, filtered).isDownloadFailure(offline = false)).isTrue()
		assertThat(DefaultMultiCauseException("", notFound).isDownloadFailure(offline = false)).isFalse()
	}
}
