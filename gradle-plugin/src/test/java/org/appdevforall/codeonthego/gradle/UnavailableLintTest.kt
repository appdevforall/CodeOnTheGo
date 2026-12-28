package org.appdevforall.codeonthego.gradle

import com.android.build.gradle.internal.lint.AndroidLintAnalysisTask
import com.android.build.gradle.internal.lint.AndroidLintTextOutputTask
import com.android.build.gradle.tasks.ExtractAnnotations
import com.google.common.truth.Truth.assertThat
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Attribute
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
	fun `the lint libraries are looked up with the versions and exclusions the project sets`(
		@TempDir repo: File,
	) {
		val lintGradle = "com.android.tools.lint:lint-gradle"
		File(repo, "com/android/tools/lint/lint-gradle/1.0").mkdirs()
		File(repo, "com/android/tools/lint/lint-gradle/1.0/lint-gradle-1.0.jar").writeText("")
		project.gradle.startParameter.isOffline = true
		project.repositories.maven {
			it.url = repo.toURI()
			it.metadataSources { sources -> sources.artifact() }
		}

		fun lintTask(
			name: String,
			configure: Configuration.() -> Unit,
		) = project.tasks.register("lint$name", AndroidLintAnalysisTask::class.java).get().also {
			val lint = project.configurations.create("lintTool$name")
			project.dependencies.add(lint.name, "$lintGradle:1.0")
			lint.configure()
			it.lintTool.classpath.from(lint)
		}

		val plain = lintTask("Plain") {}
		val forced = lintTask("Forced") { resolutionStrategy.force("$lintGradle:2.0") }
		val constrained = lintTask("Constrained") { project.dependencies.constraints.add(name, "$lintGradle:2.0") }
		val excluded =
			lintTask("Excluded") {
				project.dependencies.add(name, "com.example:missing:1.0")
				exclude(mapOf("group" to "com.example"))
			}

		assertThat(plain.lintDownloadFailure()).isNull()
		assertThat(forced.lintDownloadFailure()).isNotNull()
		assertThat(constrained.lintDownloadFailure()).isNotNull()
		assertThat(excluded.lintDownloadFailure()).isNull()
	}

	@Test
	fun `the lint libraries are looked up with the attributes AGP sets`() {
		val usage = Attribute.of("usage", String::class.java)
		val lint = project.configurations.create("androidLintTool") { it.attributes.attribute(usage, "java-runtime") }

		assertThat(project.detachedCopy(lint).attributes.getAttribute(usage)).isEqualTo("java-runtime")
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

	@Test
	fun `the message names the server's answer, and asks for a connection only without one`() {
		val httpError = HttpErrorStatusCodeException("GET", "https://repo/lint.pom?name='a'&token=secret", 403, "Forbidden")
		val refused = DefaultMultiCauseException("", GradleException("Could not find lint-gradle"), httpError)
		val noConnection = GradleException("Could not GET", ConnectException("Connection refused"))

		assertThat(refused.lintSkippedMessage()).contains("'https://repo'. ")
		assertThat(refused.lintSkippedMessage()).contains("403")
		assertThat(refused.lintSkippedMessage()).doesNotContain("secret")
		assertThat(refused.lintSkippedMessage()).doesNotContain("connect to the internet")
		assertThat(noConnection.lintSkippedMessage()).isEqualTo(LINT_UNAVAILABLE_MESSAGE)
	}

	@Test
	fun `the logged stack trace names every cause and server, without the private parts of addresses`() {
		val refused = HttpErrorStatusCodeException("GET", "https://one/a.pom?name='a'&token=secret", 403, "Forbidden")
		val noConnection = ConnectException("Searched in:\n  - https://user:secret@two/b.pom\n  - file:/maven/c.pom")

		val log = DefaultMultiCauseException("", refused, noConnection).stackTraceToString().withoutUrlSecrets()

		assertThat(log).contains("'https://one'. ")
		assertThat(log).contains("403")
		assertThat(log).contains("- https://two\n  - file:/maven/c.pom")
		assertThat(log).contains("UnavailableLintTest")
		assertThat(log).doesNotContain("secret")
	}

	@Test
	fun `an address keeps its server only`() {
		val cleaned =
			mapOf(
				"GET 'https://repo:8443/secret/a.pom'. Received" to "GET 'https://repo:8443'. Received",
				"GET 'https://repo?token=secret'. Received" to "GET 'https://repo'. Received",
				"host name: https://user:s%40cret@repo/a.pom" to "host name: https://repo",
				"host name: https://user:sec/ret@repo/a.pom" to "host name: https://...",
				"host name: https://user:sec?ret@repo/a.pom" to "host name: https://...",
				"host name: https://user:se@c/ret@repo/a.pom" to "host name: https://...",
				"GET 'https://repo?user=me@corp&token=secret'. Received" to "GET 'https://...'. Received",
				"file:///maven/a.pom" to "file:///maven/a.pom",
				"Is it there? No." to "Is it there? No.",
			)

		cleaned.forEach { (text, expected) -> assertThat(text.withoutUrlSecrets()).isEqualTo(expected) }
	}
}
