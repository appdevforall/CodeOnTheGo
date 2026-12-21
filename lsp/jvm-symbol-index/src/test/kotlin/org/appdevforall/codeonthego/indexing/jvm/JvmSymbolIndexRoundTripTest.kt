package org.appdevforall.codeonthego.indexing.jvm

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.indexing.SQLiteIndex
import org.appdevforall.codeonthego.indexing.api.IndexQuery
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class JvmSymbolIndexRoundTripTest {
	private val index =
		SQLiteIndex(JvmSymbolDescriptor, ApplicationProvider.getApplicationContext<Context>(), null, JvmSymbolIndex.FORMAT_VERSION)

	@After
	fun tearDown() {
		index.close()
	}

	@Test
	fun `symbols read back from the index equal the symbols written`() =
		runTest {
			index.insertSource(JAR, "fp", SYMBOLS.asFlow())

			assertThat(index.query(IndexQuery.bySource(JAR)).toList()).containsExactlyElementsIn(SYMBOLS)
			assertThat(index.get("com/example/Widget")).isEqualTo(SYMBOLS[0])
		}

	private companion object {
		const val JAR = "/libs/widget.jar"

		val SYMBOLS =
			listOf(
				JvmSymbol(
					"com/example/Widget",
					JAR,
					"com/example/Widget",
					"Widget",
					"com.example",
					JvmSymbolKind.CLASS,
					JvmSourceLanguage.JAVA,
					data = JvmClassInfo(),
				),
				JvmSymbol(
					jvmCallableKey("shout", "kotlin/String", emptyList()),
					JAR,
					"com/example/WidgetKt#shout",
					"shout",
					"com.example",
					JvmSymbolKind.EXTENSION_FUNCTION,
					JvmSourceLanguage.KOTLIN,
					data =
						JvmFunctionInfo(
							returnTypeName = "kotlin/String",
							kotlin = KotlinFunctionInfo(receiverTypeName = "kotlin/String"),
						),
				),
				JvmSymbol("TopKt", JAR, "TopKt", "TopKt", "", JvmSymbolKind.FILE_FACADE, JvmSourceLanguage.KOTLIN, data = JvmClassInfo()),
			)
	}
}
