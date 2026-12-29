package org.appdevforall.codeonthego.assets

import com.google.common.truth.Truth.assertThat
import org.adfa.constants.GRADLE_LINKED_JARS_FILE
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

class GradleJarLinksTest {
	@get:Rule
	val temp = TemporaryFolder()

	private lateinit var gradleHome: File
	private lateinit var repository: File

	private val asm = "lib/asm-9.9.jar" to "org/ow2/asm/asm/9.9/asm-9.9.jar"
	private val grpc = "lib/plugins/grpc-context-1.27.2.jar" to "io/grpc/grpc-context/1.27.2/grpc-context-1.27.2.jar"

	/** The folders sit where they do on device, so the relative links have the same shape. */
	@Before
	fun setup() {
		gradleHome = File(temp.root, "home/.cg/gradle-dists/gradle-9.6.1").apply { mkdirs() }
		repository = File(temp.root, "home/maven/localMvnRepository").apply { mkdirs() }
	}

	private fun list(vararg jars: Pair<String, String>) =
		File(gradleHome, GRADLE_LINKED_JARS_FILE)
			.writeText(jars.joinToString("") { (link, target) -> "$link $target ${"0".repeat(64)}\n" })

	private fun inLibrary(vararg jars: Pair<String, String>) =
		jars.forEach { (_, target) ->
			File(repository, target).apply { parentFile!!.mkdirs() }.writeText("bytes of $target")
		}

	private fun ensure() = GradleJarLinks.ensure(gradleHome.toPath(), repository.toPath())

	private fun link(jar: Pair<String, String>) = File(gradleHome, jar.first)

	@Test
	fun `each listed jar becomes a relative link to the library's jar`() {
		list(asm, grpc)
		inLibrary(asm, grpc)

		assertThat(ensure()).isEqualTo(2)

		listOf(asm, grpc).forEach { jar ->
			assertThat(link(jar).readText()).isEqualTo("bytes of ${jar.second}")
			assertThat(Files.readSymbolicLink(link(jar).toPath()).isAbsolute).isFalse()
		}
		assertThat(link(asm).parentFile!!.list()).asList().containsExactly("asm-9.9.jar", "plugins")
	}

	@Test
	fun `a distribution without a list is left alone`() {
		assertThat(ensure()).isEqualTo(0)
		assertThat(gradleHome.list()).isEmpty()
	}

	@Test
	fun `it is complete once every listed jar resolves, and with no list`() {
		fun complete() = GradleJarLinks.isComplete(gradleHome.toPath())
		assertThat(complete()).isTrue()

		list(asm, grpc)
		inLibrary(asm, grpc)
		assertThat(complete()).isFalse()
		assertThat(link(asm).exists()).isFalse()

		ensure()
		assertThat(complete()).isTrue()

		File(repository, grpc.second).delete()
		assertThat(complete()).isFalse()

		File(gradleHome, GRADLE_LINKED_JARS_FILE).writeText("malformed")
		assertThat(complete()).isFalse()
	}

	@Test
	fun `a second run changes nothing`() {
		list(asm)
		inLibrary(asm)
		ensure()

		assertThat(ensure()).isEqualTo(0)
		assertThat(link(asm).readText()).isEqualTo("bytes of ${asm.second}")
	}

	@Test
	fun `a run after a killed one links what is left`() {
		list(asm, grpc)
		inLibrary(asm)
		assertThrows(FileNotFoundException::class.java) { ensure() }
		inLibrary(grpc)
		link(grpc).parentFile!!.mkdirs()
		File(gradleHome, "${grpc.first}.tmp").writeText("half a jar")

		assertThat(ensure()).isEqualTo(1)
		assertThat(link(grpc).readText()).isEqualTo("bytes of ${grpc.second}")
		assertThat(link(grpc).parentFile!!.list()).asList().containsExactly("grpc-context-1.27.2.jar")
	}

	@Test
	fun `a dangling link is replaced`() {
		list(asm)
		inLibrary(asm)
		link(asm).parentFile!!.mkdirs()
		Files.createSymbolicLink(link(asm).toPath(), File("gone.jar").toPath())

		assertThat(ensure()).isEqualTo(1)
		assertThat(link(asm).readText()).isEqualTo("bytes of ${asm.second}")
	}

	@Test
	fun `a jar the library lacks is named, and the others are still linked`() {
		list(grpc, asm)
		inLibrary(asm)

		val thrown = assertThrows(FileNotFoundException::class.java) { ensure() }

		assertThat(thrown).hasMessageThat().contains(grpc.second)
		assertThat(thrown).hasMessageThat().doesNotContain(asm.second)
		assertThat(link(asm).isFile).isTrue()
	}

	@Test
	fun `jars that cannot be placed are all named, and the others are still linked`() {
		val inBlocked = listOf("grpc", "guava").map { "lib/plugins/$it.jar" to "x/$it.jar" }
		list(*inBlocked.toTypedArray(), asm)
		inLibrary(*inBlocked.toTypedArray(), asm)
		// A file where lib/plugins should be, so nothing can go in it.
		File(gradleHome, "lib").mkdirs()
		File(gradleHome, "lib/plugins").writeText("x")

		val thrown = assertThrows(IOException::class.java) { ensure() }

		assertThat(link(asm).isFile).isTrue()
		assertThat(thrown).hasMessageThat().contains(inBlocked[0].first)
		assertThat(thrown.suppressed.single()).hasMessageThat().contains(inBlocked[1].first)
	}

	@Test
	fun `a missing jar and one that cannot be placed are both reported`() {
		list(grpc, asm)
		inLibrary(grpc)
		File(gradleHome, "lib").mkdirs()
		File(gradleHome, "lib/plugins").writeText("x")

		val thrown = assertThrows(FileNotFoundException::class.java) { ensure() }

		assertThat(thrown).hasMessageThat().contains(asm.second)
		assertThat(thrown.suppressed.single()).hasMessageThat().contains(grpc.first)
	}

	@Test
	fun `a jar that cannot be linked is copied`() {
		list(asm, grpc)
		inLibrary(asm, grpc)
		val refusals = ArrayDeque(listOf(IOException("denied"), UnsupportedOperationException("no links")))

		GradleJarLinks.ensure(gradleHome.toPath(), repository.toPath()) { _, _ -> throw refusals.removeFirst() }

		listOf(asm, grpc).forEach { jar ->
			assertThat(Files.isSymbolicLink(link(jar).toPath())).isFalse()
			assertThat(link(jar).readText()).isEqualTo("bytes of ${jar.second}")
		}
	}

	@OptIn(ExperimentalPathApi::class)
	@Test
	fun `deleting the distribution, as a reinstall does, leaves the library's jars`() {
		list(asm)
		inLibrary(asm)
		ensure()

		gradleHome.toPath().deleteRecursively()

		assertThat(File(repository, asm.second).readText()).isEqualTo("bytes of ${asm.second}")
	}

	@Test
	fun `a path that could leave its folder is refused and nothing is linked`() {
		inLibrary(asm)
		val outside = File(repository.parentFile, "outside.jar").apply { writeText("x") }
		listOf(
			"lib/../../evil.jar" to asm.second,
			"/lib/evil.jar" to asm.second,
			"bin/evil.jar" to asm.second,
			"lib/evil.sh" to asm.second,
			"lib/evil.jar" to "../outside.jar",
			"lib/evil.jar" to outside.absolutePath,
		).forEach { bad ->
			list(asm, bad)

			assertThrows("$bad", IllegalArgumentException::class.java) { ensure() }
			assertThat(gradleHome.list()).asList().containsExactly(GRADLE_LINKED_JARS_FILE)
		}
	}
}
