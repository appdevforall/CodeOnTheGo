package org.appdevforall.codeonthego.documentation

import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import java.io.File

/** Tries each example of the page the way a breakpoint of the database debugger does. */
class SqlBreakpointRegexPageTest {
	private val page = File("src/main/assets/help/sql-breakpoint-regex.html").readText()

	@Test
	fun `each example matches what the page says`() {
		val examples = page.split("<section class=\"example\"").drop(1).map { it.substringBefore("</section>") }
		assertWithMessage("examples").that(examples.size).isAtLeast(20)

		for (example in examples) {
			val pattern = codes(example, "<h3>").single()
			val regex = Regex(pattern, RegexOption.IGNORE_CASE)
			val matches: (String) -> Boolean =
				when (val where = example.substringAfter("data-in=\"").substringBefore('"')) {
					"text" -> regex::containsMatchIn
					"name" -> regex::matches
					else -> error("$pattern: data-in is $where")
				}
			val yes = codes(example, "<li class=\"yes\">")
			val no = codes(example, "<li class=\"no\">")
			assertWithMessage("$pattern has both kinds").that(yes.isNotEmpty() && no.isNotEmpty()).isTrue()
			for (text in yes) assertWithMessage("$pattern matches $text").that(matches(text)).isTrue()
			for (text in no) assertWithMessage("$pattern matches $text").that(matches(text)).isFalse()
		}
	}

	/** The text of each `<code>` right after [tag]. */
	private fun codes(
		example: String,
		tag: String,
	) = example.split("$tag<code>").drop(1).map {
		it
			.substringBefore("</code>")
			.replace("&lt;", "<")
			.replace("&gt;", ">")
			.replace("&amp;", "&")
	}
}
