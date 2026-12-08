package org.appdevforall.codeonthego.indexing.jvm

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.indexing.jvm.proto.JvmSymbolProtos.JvmSymbolData
import org.appdevforall.codeonthego.indexing.jvm.proto.JvmSymbolProtos.NameForm
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.nio.file.Paths

/**
 * Every symbol of a real JAR reads back from its payload and columns equal to the symbol written, so
 * leaving out of the payload what the columns and the key hold loses nothing (ADFA-7485).
 */
@RunWith(Parameterized::class)
class PayloadCorpusRoundTripTest(
	private val corpus: String,
	private val anchor: Class<*>,
) {
	companion object {
		@JvmStatic
		@Parameterized.Parameters(name = "{0}")
		fun corpora(): List<Array<Any>> =
			listOf(
				arrayOf("kotlin-stdlib", Unit::class.java),
				arrayOf("junit", Test::class.java),
			)
	}

	private val symbols: List<JvmSymbol> by lazy {
		runBlocking { CombinedJarScanner.scan(Paths.get(testClasspathJar(anchor).absolutePath), corpus).toList() }
	}

	@Test
	fun `every symbol reads back equal to the one written`() {
		assertThat(symbols.size).isGreaterThan(1000)
		val differing = symbols.map { it to it.storedRoundTrip() }.filter { (written, read) -> read != written }
		val first = differing.firstOrNull()
		assertWithMessage("${differing.size} differ; first written ${first?.first}\nread back ${first?.second}")
			.that(differing.size)
			.isEqualTo(0)
	}

	@Test
	fun `nearly every payload rebuilds the name from the key`() {
		val explicit = symbols.count { JvmSymbolData.parseFrom(JvmSymbolDescriptor.serialize(it)).nameForm == NameForm.NAME_EXPLICIT }
		assertWithMessage("$explicit of ${symbols.size} store their name").that(explicit * 20).isLessThan(symbols.size)
	}
}
