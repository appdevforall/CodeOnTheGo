package org.appdevforall.codeonthego.indexing.jvm

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.io.File

/**
 * A scan submitted under an identity reads the JAR its open file holds, which a rewrite of the path
 * after the identity was read may have replaced: those classes must not be stored under the old identity.
 */
@RunWith(JUnit4::class)
class CombinedJarScannerChangedJarTest {
	@get:Rule
	val temp = TemporaryFolder()

	@Test
	fun `a JAR rewritten after its identity was read is not scanned under that identity`() {
		val jar = writeClassesJar(File(temp.root, "lib.jar"), "p/Aa")
		val identity = JarContentIdentity.identityOf(jar)
		writeClassesJar(jar, "p/Zz")

		val emitted = mutableListOf<JvmSymbol>()
		val exception =
			assertThrows(JarChangedException::class.java) {
				runBlocking { CombinedJarScanner.scan(jar.toPath(), identity, expectedIdentity = identity).collect { emitted += it } }
			}

		assertThat(exception.path).isEqualTo(jar.toPath())
		assertThat(emitted).isEmpty()
	}

	@Test
	fun `a JAR rewritten while it is scanned fails the scan`() {
		val jar = writeClassesJar(File(temp.root, "lib.jar"), "p/Aa", "p/Bb", "p/Cc")
		val identity = JarContentIdentity.identityOf(jar)
		var rewritten = false

		assertThrows(JarChangedException::class.java) {
			runBlocking {
				CombinedJarScanner.scan(jar.toPath(), identity, expectedIdentity = identity).collect {
					if (!rewritten) {
						rewritten = true
						writeClassesJar(jar, "p/Zz")
						jar.setLastModified(jar.lastModified() + 10_000L)
					}
				}
			}
		}
		assertThat(rewritten).isTrue()
	}

	@Test
	fun `an unchanged JAR is scanned under its identity`() {
		val jar = writeClassesJar(File(temp.root, "lib.jar"), "p/Aa")
		val identity = JarContentIdentity.identityOf(jar)

		val symbols = runBlocking { CombinedJarScanner.scan(jar.toPath(), identity, expectedIdentity = identity).toList() }

		assertThat(symbols.map { it.shortName }).contains("Aa")
		assertThat(symbols.map { it.sourceId }.distinct()).containsExactly(identity)
	}

	@Test
	fun `a JAR with a damaged class fails the scan instead of skipping the class`() {
		val jar = writeClassesJar(File(temp.root, "lib.jar"), "p/Aa", "p/Bb")
		val identity = JarContentIdentity.identityOf(jar)
		corruptFirstEntry(jar)
		assertThat(JarContentIdentity.identityOf(jar)).isEqualTo(identity)

		val exception =
			assertThrows(UnreadableJarException::class.java) {
				runBlocking { CombinedJarScanner.scan(jar.toPath(), identity, expectedIdentity = identity).toList() }
			}

		assertThat(exception.path).isEqualTo(jar.toPath())
	}
}
