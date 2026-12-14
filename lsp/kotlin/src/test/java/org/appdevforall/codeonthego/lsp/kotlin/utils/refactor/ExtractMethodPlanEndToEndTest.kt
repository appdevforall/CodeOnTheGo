package org.appdevforall.codeonthego.lsp.kotlin.utils.refactor

import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.ScheduledCancelChecker
import org.appdevforall.codeonthego.lsp.kotlin.fixtures.KtLspTest
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.ExtractionRefusal.ReassignsOuterVar.Cause
import org.appdevforall.codeonthego.lsp.refactor.RewriteSpan
import org.appdevforall.codeonthego.progress.ICancelChecker
import org.jetbrains.kotlin.analysis.api.components.KaDiagnosticCheckerFilter
import org.jetbrains.kotlin.analysis.api.diagnostics.KaSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

/**
 * The parts of the plan that need real resolution: the parameter set, the return type and call-site
 * form, the modifiers, and one case per refusal reason.
 *
 * Where a rewrite is produced the assertion is on the resulting file text, which is the only
 * assertion that catches an indentation or off-by-one error.
 */
class ExtractMethodPlanEndToEndTest : KtLspTest() {
	private fun plan(
		content: String,
		start: Int,
		end: Int = start,
	): ExtractMethodPlan {
		createSourceFile("Main.kt", content)
		val path = env.sourceRoots.first().resolve("Main.kt")
		return buildExtractMethodPlan(env, path, start, end, documentVersion = 1, cancelChecker = noopCancelChecker())
	}

	private fun apply(
		text: String,
		rewrites: List<RewriteSpan>,
	): String =
		rewrites.fold(text) { current, rewrite ->
			current.substring(0, rewrite.span.start) + rewrite.newText + current.substring(rewrite.span.end)
		}

	/**
	 * The errors and warnings [text] carries once compiled on its own, as the editor would show them.
	 * Emitted code must have neither (ADR 0014); the package moves so it does not clash with Main.kt.
	 */
	private fun problemsIn(text: String): List<String> {
		val ktFile = createSourceFile("After.kt", text.replaceFirst("package p", "package after"))
		return analyzeMaybeDanglingForTest(ktFile) {
			ktFile
				.collectDiagnostics(KaDiagnosticCheckerFilter.EXTENDED_AND_COMMON_CHECKERS)
				.filter { it.severity != KaSeverity.INFO }
				.map { "${it.factoryName}: ${it.defaultMessage}" }
		}
	}

	private fun selection(
		content: String,
		from: String,
		to: String,
	): Pair<Int, Int> = content.indexOf(from) to (content.indexOf(to) + to.length)

	@Test
	fun `an expression region parameterises the locals it uses, in first-use order`() {
		val content =
			"""
			package p
			fun demo(a: Int, b: Int): Int {
				return b * a + a
			}
			""".trimIndent()

		val result = plan(content, content.indexOf("b * a") + 1)
		val candidate = result.candidates.first { it.label == "b * a" }

		// Types are emitted fully qualified so they resolve without an import the file may not have.
		assertEquals(listOf("b" to "kotlin.Int", "a" to "kotlin.Int"), candidate.parameters.map { it.name to it.typeText })
		assertEquals("kotlin.Int", candidate.returnTypeText)
		assertEquals(listOf("private"), candidate.modifiers)
	}

	@Test
	fun `a statement range with no output returns Unit and calls as a statement`() {
		val content =
			"""
			package p
			fun log(n: Int) {}
			fun demo(a: Int) {
				log(a)
				log(a + 1)
			}
			""".trimIndent()
		val (start, end) = selection(content, "log(a)", "log(a + 1)")

		val result = plan(content, start, end)
		val candidate = result.candidates.single()

		assertNull(candidate.returnTypeText)
		assertEquals(CallSiteForm.Call, candidate.callSite)
		assertEquals(listOf("a"), candidate.parameters.map { it.name })
		assertEquals("extracted", candidate.suggestedName)
	}

	@Test
	fun `a single output becomes the return value and a val at the call site`() {
		val content =
			"""
			package p
			fun demo(a: Int): Int {
				val doubled = a * 2
				return doubled + 1
			}
			""".trimIndent()
		val (start, end) = selection(content, "val doubled", "val doubled = a * 2")

		val result = plan(content, start, end)
		val candidate = result.candidates.single()

		assertEquals(CallSiteForm.AssignOutput("doubled"), candidate.callSite)
		assertEquals("kotlin.Int", candidate.returnTypeText)
	}

	@Test
	fun `two outputs are declined`() {
		val content =
			"""
			package p
			fun demo(a: Int): Int {
				val x = a * 2
				val y = a * 3
				return x + y
			}
			""".trimIndent()
		val (start, end) = selection(content, "val x", "val y = a * 3")

		val refusal = plan(content, start, end).refusal

		assertTrue(refusal is ExtractionRefusal.MultipleOutputs)
		assertEquals(listOf("x", "y"), (refusal as ExtractionRefusal.MultipleOutputs).names)
	}

	@Test
	fun `an accumulator loop hands its outer var in and back, with no warning in the emitted code`() {
		val content =
			"""
			package p
			fun demo(items: List<Int>): Int {
				var total = 0
				for (item in items) {
					total += item
				}
				return total
			}
			""".trimIndent()
		val (start, end) = selection(content, "for (item in items)", "\t}")

		val result = plan(content, start, end)
		val candidate = result.candidates.single()
		val rewritten = apply(content, buildExtractMethodRewrites(result.fileText, candidate, "extracted")!!)

		assertEquals(
			"""
			package p
			fun demo(items: List<Int>): Int {
				var total = 0
				total = extracted(items, total)
				return total
			}

			private fun extracted(items: kotlin.collections.List<kotlin.Int>, initialTotal: kotlin.Int): kotlin.Int {
				var total = initialTotal
				for (item in items) {
					total += item
				}
				return total
			}
			""".trimIndent(),
			rewritten,
		)
		assertEquals(emptyList<String>(), problemsIn(rewritten))
	}

	@Test
	fun `an outer var written inside an inline lambda is handed back`() {
		val content =
			"""
			package p
			fun demo(items: List<Int>): Int {
				var total = 0
				items.forEach { total += it }
				return total
			}
			""".trimIndent()
		val (start, end) = selection(content, "items.forEach", "total += it }")

		val result = plan(content, start, end)
		val candidate = result.candidates.single()
		val rewritten = apply(content, buildExtractMethodRewrites(result.fileText, candidate, "extracted")!!)

		assertEquals(CallSiteForm.ReassignOutput("total"), candidate.callSite)
		assertEquals(emptyList<String>(), problemsIn(rewritten))
	}

	@Test
	fun `the handed-in parameter avoids a name the region already uses`() {
		val content =
			"""
			package p
			fun demo(items: List<Int>, initialTotal: Int): Int {
				var total = 0
				for (item in items) {
					total += item + initialTotal
				}
				return total
			}
			""".trimIndent()
		val (start, end) = selection(content, "for (item in items)", "\t}")

		val result = plan(content, start, end)
		val candidate = result.candidates.single()
		val rewritten = apply(content, buildExtractMethodRewrites(result.fileText, candidate, "extracted")!!)

		assertEquals(listOf("items", "initialTotal1", "initialTotal"), candidate.parameters.map { it.name })
		assertEquals(listOf("items", "total", "initialTotal"), candidate.parameters.map { it.argument })
		assertEquals(emptyList<String>(), problemsIn(rewritten))
	}

	@Test
	fun `a var the region overwrites before reading it is declared in the body, not handed in`() {
		val content =
			"""
			package p
			fun demo(items: List<Int>): Int {
				var total = 0
				println(total)
				total = items.size
				println(total)
				return total
			}
			""".trimIndent()
		val start = content.indexOf("total = items.size")
		val end = content.lastIndexOf("println(total)") + "println(total)".length

		val result = plan(content, start, end)
		val candidate = result.candidates.single()
		val rewritten = apply(content, buildExtractMethodRewrites(result.fileText, candidate, "extracted")!!)

		assertEquals(
			"""
			package p
			fun demo(items: List<Int>): Int {
				var total = 0
				println(total)
				total = extracted(items)
				return total
			}

			private fun extracted(items: kotlin.collections.List<kotlin.Int>): kotlin.Int {
				val total: kotlin.Int
				total = items.size
				println(total)
				return total
			}
			""".trimIndent(),
			rewritten,
		)
		assertEquals(emptyList<String>(), problemsIn(rewritten))
	}

	@Test
	fun `two reassigned outer vars are declined as two outputs`() {
		val content =
			"""
			package p
			fun demo(items: List<Int>): Int {
				var sum = 0
				var count = 0
				for (item in items) {
					sum += item
					count++
				}
				return sum / count
			}
			""".trimIndent()
		val (start, end) = selection(content, "for (item in items)", "\t}")

		assertEquals(ExtractionRefusal.MultipleOutputs(listOf("sum", "count")), plan(content, start, end).refusal)
	}

	@Test
	fun `a reassigned outer var and a declared output are declined as two outputs`() {
		val content =
			"""
			package p
			fun demo(items: List<Int>): Int {
				var total = 0
				total += items.size
				val last = items.last()
				return total + last
			}
			""".trimIndent()
		val (start, end) = selection(content, "total += items.size", "val last = items.last()")

		assertEquals(ExtractionRefusal.MultipleOutputs(listOf("total", "last")), plan(content, start, end).refusal)
	}

	@Test
	fun `a reassigned outer var and a tail return are declined`() {
		val content =
			"""
			package p
			fun demo(items: List<Int>): Int {
				var total = 0
				total += items.size
				return total
			}
			""".trimIndent()
		val (start, end) = selection(content, "total += items.size", "return total")

		assertEquals(ExtractionRefusal.ExitsRegion, plan(content, start, end).refusal)
	}

	@Test
	fun `an expression that reassigns an outer var is declined and names it`() {
		val content =
			"""
			package p
			fun demo(): Int {
				var total = 0
				println(total++)
				return total
			}
			""".trimIndent()

		val result = plan(content, content.indexOf("++") + 1)

		assertTrue(result.candidates.isEmpty())
		assertEquals(ExtractionRefusal.ReassignsOuterVar("total", Cause.VALUE_USED), result.refusal)
	}

	@Test
	fun `an outer var declared without a value is declined, since there is nothing to hand in`() {
		val content =
			"""
			package p
			fun demo(flag: Boolean): String {
				var label: String
				if (flag) label = "on" else label = "off"
				return label
			}
			""".trimIndent()
		val (start, end) = selection(content, "if (flag)", "label = \"off\"")

		assertEquals(ExtractionRefusal.ReassignsOuterVar("label", Cause.OTHER), plan(content, start, end).refusal)
	}

	@Test
	fun `an outer var written in a lambda that may run later is declined`() {
		val content =
			"""
			package p
			fun later(block: () -> Unit) {}
			fun demo(): Int {
				var clicks = 0
				later { clicks++ }
				return clicks
			}
			""".trimIndent()
		val (start, end) = selection(content, "later {", "clicks++ }")

		assertEquals(ExtractionRefusal.ReassignsOuterVar("clicks", Cause.SHARED_WITH_CLOSURE), plan(content, start, end).refusal)
	}

	@Test
	fun `an outer var a lambda outside the region also reads is declined`() {
		val content =
			"""
			package p
			fun demo(): Int {
				var total = 0
				val show = { println(total) }
				total += 1
				show()
				return total
			}
			""".trimIndent()
		val (start, end) = selection(content, "total += 1", "show()")

		assertEquals(ExtractionRefusal.ReassignsOuterVar("total", Cause.SHARED_WITH_CLOSURE), plan(content, start, end).refusal)
	}

	@Test
	fun `an outer var the code after the region reads through a smart cast the region made is declined`() {
		val content =
			"""
			package p
			fun demo(seed: String?): Int {
				var text: String? = seed
				println(text)
				text = "hello"
				println(text)
				return text.length
			}
			""".trimIndent()
		val start = content.indexOf("text = \"hello\"")
		val end = content.lastIndexOf("println(text)") + "println(text)".length

		assertEquals(ExtractionRefusal.ReassignsOuterVar("text", Cause.SMART_CAST), plan(content, start, end).refusal)
	}

	@Test
	fun `an outer var the code after the region null-checks itself is still handed back`() {
		val content =
			"""
			package p
			fun demo(items: List<String>): Int {
				var found: String? = null
				for (item in items) {
					if (item.isNotEmpty()) found = item
				}
				if (found != null) return found.length
				return 0
			}
			""".trimIndent()
		val (start, end) = selection(content, "for (item in items)", "\t}")

		val result = plan(content, start, end)
		val candidate = result.candidates.single()
		val rewritten = apply(content, buildExtractMethodRewrites(result.fileText, candidate, "extracted")!!)

		assertEquals(CallSiteForm.ReassignOutput("found"), candidate.callSite)
		assertEquals(emptyList<String>(), problemsIn(rewritten))
	}

	@Test
	fun `an outer var written inside a try is declined, since a catch would see writes the copy never hands back`() {
		val content =
			"""
			package p
			fun risky() {}
			fun demo(): Int {
				var total = 0
				try {
					total += 1
					risky()
				} catch (e: Exception) {
					println(e)
				}
				return total
			}
			""".trimIndent()
		val (start, end) = selection(content, "total += 1", "\t\trisky()")

		assertEquals(ExtractionRefusal.ReassignsOuterVar("total", Cause.INSIDE_TRY), plan(content, start, end).refusal)
	}

	@Test
	fun `an outer var written inside runCatching is declined, since it catches before the copy is handed back`() {
		val content =
			"""
			package p
			fun risky() {}
			fun demo(): Int {
				var total = 0
				runCatching {
					total += 1
					risky()
				}
				return total
			}
			""".trimIndent()
		val (start, end) = selection(content, "total += 1", "\t\trisky()")

		assertEquals(ExtractionRefusal.ReassignsOuterVar("total", Cause.INSIDE_CATCHING_CALL), plan(content, start, end).refusal)
	}

	@Test
	fun `an outer var written inside a lambda of an inline function outside the standard library is declined, since it may catch`() {
		val content =
			"""
			package p
			inline fun attempt(block: () -> Unit) {
				try {
					block()
				} catch (e: Exception) {
					println(e)
				}
			}
			fun risky() {}
			fun demo(): Int {
				var total = 0
				attempt {
					total += 1
					risky()
				}
				return total
			}
			""".trimIndent()
		val (start, end) = selection(content, "total += 1", "\t\trisky()")

		assertEquals(ExtractionRefusal.ReassignsOuterVar("total", Cause.INSIDE_CATCHING_CALL), plan(content, start, end).refusal)
	}

	@Test
	fun `an outer var whose name needs backticks is declined`() {
		val content =
			"""
			package p
			fun demo(items: List<Int>): Int {
				var `when` = 0
				for (item in items) {
					`when` += item
				}
				return `when`
			}
			""".trimIndent()
		val (start, end) = selection(content, "for (item in items)", "\t}")

		assertEquals(ExtractionRefusal.ReassignsOuterVar("when", Cause.OTHER), plan(content, start, end).refusal)
	}

	@Test
	fun `an outer var the region also declares a namesake of is declined`() {
		val content =
			"""
			package p
			fun demo(flag: Boolean): Int {
				var total = 0
				if (flag) {
					total += 1
					val total = 10
					println(total)
				}
				return total
			}
			""".trimIndent()
		val (start, end) = selection(content, "total += 1", "println(total)")

		assertEquals(ExtractionRefusal.ReassignsOuterVar("total", Cause.OTHER), plan(content, start, end).refusal)
	}

	@Test
	fun `an outer var the region reads through a smart cast made before it is declined, since the copy starts at the declared type`() {
		val content =
			"""
			package p
			fun demo(seed: String?, flag: Boolean) {
				var name: String? = seed
				if (name == null) return
				if (flag) name = "x"
				println(name.length)
			}
			""".trimIndent()
		val (start, end) = selection(content, "if (flag)", "println(name.length)")

		assertEquals(ExtractionRefusal.ReassignsOuterVar("name", Cause.SMART_CAST), plan(content, start, end).refusal)
	}

	@Test
	fun `an outer var the region null-checks itself is still handed back after a smart cast made before it`() {
		val content =
			"""
			package p
			fun demo(seed: String?, flag: Boolean): Int {
				var name: String? = seed
				if (name == null) return 0
				if (flag) name = null
				if (name != null) println(name.length)
				return name?.length ?: 0
			}
			""".trimIndent()
		val (start, end) = selection(content, "if (flag)", "println(name.length)")

		val result = plan(content, start, end)
		val candidate = result.candidates.single()
		val rewritten = apply(content, buildExtractMethodRewrites(result.fileText, candidate, "extracted")!!)

		assertEquals(CallSiteForm.ReassignOutput("name"), candidate.callSite)
		assertEquals(emptyList<String>(), problemsIn(rewritten))
	}

	@Test
	fun `an outer var the code after the region reads through the region's smart cast on one path only is declined`() {
		val content =
			"""
			package p
			fun other(): String? = null
			fun demo(seed: String?, c: Boolean): Int {
				var t: String? = seed
				println(t)
				t = "x"
				if (c) {
					t = other()
					println(t)
					return 0
				}
				return t.length
			}
			""".trimIndent()
		val start = content.indexOf("t = \"x\"")

		assertEquals(ExtractionRefusal.ReassignsOuterVar("t", Cause.SMART_CAST), plan(content, start, start + "t = \"x\"".length).refusal)
	}

	@Test
	fun `an outer var the code after the region increments through the region's smart cast is declined`() {
		val content =
			"""
			package p
			fun demo(seed: Int?): Int {
				var n: Int? = seed
				println(n)
				n = 5
				println(n)
				n++
				return 0
			}
			""".trimIndent()
		val start = content.indexOf("n = 5")
		val end = content.lastIndexOf("println(n)") + "println(n)".length

		assertEquals(ExtractionRefusal.ReassignsOuterVar("n", Cause.SMART_CAST), plan(content, start, end).refusal)
	}

	@Test
	fun `an outer var the code after the region adds to through the region's smart cast is declined`() {
		val content =
			"""
			package p
			fun demo(seed: Int?): Int {
				var n: Int? = seed
				println(n)
				n = 5
				println(n)
				n += 1
				return 0
			}
			""".trimIndent()
		val start = content.indexOf("n = 5")
		val end = content.lastIndexOf("println(n)") + "println(n)".length

		assertEquals(ExtractionRefusal.ReassignsOuterVar("n", Cause.SMART_CAST), plan(content, start, end).refusal)
	}

	@Test
	fun `an outer var written in a lambda that contains the region and is called inside a try is declined`() {
		val content =
			"""
			package p
			fun risky() {}
			fun demo(): Int {
				var total = 0
				val step = { total += 1; risky() }
				try { step() } catch (e: Exception) { println(total) }
				return total
			}
			""".trimIndent()
		val start = content.indexOf("total += 1")
		val end = content.indexOf("risky() }") + "risky()".length

		assertEquals(ExtractionRefusal.ReassignsOuterVar("total", Cause.SHARED_WITH_CLOSURE), plan(content, start, end).refusal)
	}

	@Test
	fun `an outer var written in a lambda that contains the region and can call itself is declined`() {
		val content =
			"""
			package p
			fun demo(): Int {
				var total = 0
				lateinit var step: (Boolean) -> Unit
				step = { again ->
					total += 1
					if (again) step(false)
				}
				step(true)
				return total
			}
			""".trimIndent()
		val (start, end) = selection(content, "total += 1", "if (again) step(false)")

		assertEquals(ExtractionRefusal.ReassignsOuterVar("total", Cause.SHARED_WITH_CLOSURE), plan(content, start, end).refusal)
	}

	@Test
	fun `an outer var whose region ends a lambda that produces a value is declined, since the write-back would replace that value`() {
		val content =
			"""
			package p
			fun demo(items: List<Int>): List<Int> {
				var total = 0
				val doubled = items.map { total += it; total * 2 }
				println(total)
				return doubled
			}
			""".trimIndent()
		val (start, end) = selection(content, "total += it", "total * 2")

		assertEquals(ExtractionRefusal.ReassignsOuterVar("total", Cause.VALUE_USED), plan(content, start, end).refusal)
	}

	@Test
	fun `an outer var written in an inline lambda that ends with a Unit call is still handed back`() {
		val content =
			"""
			package p
			fun demo(items: List<Int>): Int {
				var total = 0
				items.forEach {
					total += it
					println(total)
				}
				return total
			}
			""".trimIndent()
		val (start, end) = selection(content, "total += it", "println(total)")

		val result = plan(content, start, end)
		val candidate = result.candidates.single()
		val rewritten = apply(content, buildExtractMethodRewrites(result.fileText, candidate, "extracted")!!)

		assertEquals(CallSiteForm.ReassignOutput("total"), candidate.callSite)
		assertEquals(emptyList<String>(), problemsIn(rewritten))
	}

	@Test
	fun `an outer var written in a lambda an inline function stores rather than calls is declined`() {
		val content =
			"""
			package p
			val handlers = mutableListOf<() -> Int>()
			fun register(blocks: Array<() -> Int>) { handlers += blocks }
			fun demo(): Int {
				var clicks = 0
				clicks += 1
				register(arrayOf({ clicks++ }))
				handlers.forEach { it() }
				return clicks
			}
			""".trimIndent()
		val (start, end) = selection(content, "clicks += 1", "register(arrayOf({ clicks++ }))")

		assertEquals(ExtractionRefusal.ReassignsOuterVar("clicks", Cause.SHARED_WITH_CLOSURE), plan(content, start, end).refusal)
	}

	@Test
	fun `an outer var written inside a labelled inline lambda is handed back`() {
		val content =
			"""
			package p
			fun demo(items: List<Int>): Int {
				var total = 0
				items.forEach loop@{
					if (it < 0) return@loop
					total += it
				}
				return total
			}
			""".trimIndent()
		val (start, end) = selection(content, "items.forEach", "\t}")

		val result = plan(content, start, end)
		val candidate = result.candidates.single()
		val rewritten = apply(content, buildExtractMethodRewrites(result.fileText, candidate, "extracted")!!)

		assertEquals(CallSiteForm.ReassignOutput("total"), candidate.callSite)
		assertEquals(emptyList<String>(), problemsIn(rewritten))
	}

	@Test
	fun `an outer var written inside a parenthesized inline lambda is handed back`() {
		val content =
			"""
			package p
			fun demo(): Int {
				var total = 0
				run(({
					total += 1
					println("selected")
				}))
				return total
			}
			""".trimIndent()
		val (start, end) = selection(content, "total += 1", "println(\"selected\")")

		val result = plan(content, start, end)
		val candidate = result.candidates.single()
		val rewritten = apply(content, buildExtractMethodRewrites(result.fileText, candidate, "extracted")!!)

		assertEquals(CallSiteForm.ReassignOutput("total"), candidate.callSite)
		assertEquals(emptyList<String>(), problemsIn(rewritten))
	}

	@Test
	fun `a write through parentheses counts toward the body's var`() {
		val content =
			"""
			package p
			fun demo(): Int {
				var total = 0
				println(total)
				total = 1
				println(total)
				(total) = 2
				println(total + 1)
				return total
			}
			""".trimIndent()
		val (start, end) = selection(content, "total = 1", "println(total + 1)")

		val result = plan(content, start, end)
		val candidate = result.candidates.single()
		val rewritten = apply(content, buildExtractMethodRewrites(result.fileText, candidate, "extracted")!!)

		assertEquals(CallSiteForm.ReassignOutput("total"), candidate.callSite)
		assertEquals(emptyList<String>(), problemsIn(rewritten).filterNot { it.startsWith("WRAPPED_LHS_IN_ASSIGNMENT") })
	}

	@Test
	fun `a compound assignment through a member extension operator keeps the var's type`() {
		createSourceFile("Counter.kt", "package model\nclass Counter(val n: Int)\n")
		val content =
			"""
			package p
			import model.Counter
			class Host {
				operator fun Counter.plus(step: Int): Counter = Counter(n + step)

				fun demo(start: Counter): Int {
					var c = start
					c += 1
					println(c.n)
					return c.n
				}
			}
			""".trimIndent()
		val (start, end) = selection(content, "c += 1", "println(c.n)")

		val result = plan(content, start, end)
		val candidate = result.candidates.single()
		val rewritten = apply(content, buildExtractMethodRewrites(result.fileText, candidate, "extracted")!!)

		assertEquals(CallSiteForm.ReassignOutput("c"), candidate.callSite)
		assertEquals(emptyList<String>(), problemsIn(rewritten))
	}

	@Test
	fun `a tail return keeps the return and returns the call`() {
		val content =
			"""
			package p
			fun demo(a: Int): Int {
				val doubled = a * 2
				return doubled + 1
			}
			""".trimIndent()
		val (start, end) = selection(content, "return doubled", "return doubled + 1")

		val result = plan(content, start, end)
		val candidate = result.candidates.single()

		assertEquals(CallSiteForm.Return, candidate.callSite)
		assertEquals("kotlin.Int", candidate.returnTypeText)
		assertEquals(
			"""
			package p
			fun demo(a: Int): Int {
				val doubled = a * 2
				return finish(doubled)
			}

			private fun finish(doubled: kotlin.Int): kotlin.Int {
				return doubled + 1
			}
			""".trimIndent(),
			apply(content, buildExtractMethodRewrites(result.fileText, candidate, "finish")!!),
		)
	}

	@Test
	fun `a return in the middle of the range is declined`() {
		val content =
			"""
			package p
			fun demo(a: Int): Int {
				if (a > 0) return a
				val b = a * 2
				return b
			}
			""".trimIndent()
		val (start, end) = selection(content, "if (a > 0) return a", "val b = a * 2")

		assertEquals(ExtractionRefusal.ExitsRegion, plan(content, start, end).refusal)
	}

	@Test
	fun `a break targeting an outer loop is declined`() {
		val content =
			"""
			package p
			fun demo(items: List<Int>) {
				for (item in items) {
					if (item < 0) break
					println(item)
				}
			}
			""".trimIndent()
		val (start, end) = selection(content, "if (item < 0) break", "println(item)")

		assertEquals(ExtractionRefusal.ExitsRegion, plan(content, start, end).refusal)
	}

	@Test
	fun `an extension receiver is copied onto the new function`() {
		val content =
			"""
			package p
			class Foo(val n: Int)
			fun Foo.bar(): Int {
				return n * 2
			}
			""".trimIndent()

		val result = plan(content, content.indexOf("n * 2") + 1)
		val candidate = result.candidates.first { it.label == "n * 2" }

		assertEquals("Foo", candidate.receiverTypeText)
		// `this` is a Foo at the call site, so nothing is passed and nothing is captured.
		assertEquals(emptyList<MethodParameter>(), candidate.parameters)
	}

	@Test
	fun `an inner with receiver is declined and names the construct`() {
		val content =
			"""
			package p
			class Foo { val n: Int = 1 }
			fun demo(f: Foo): Int {
				with(f) {
					return n * 2
				}
			}
			""".trimIndent()

		val refusal = plan(content, content.indexOf("n * 2") + 1).refusal

		assertEquals(ExtractionRefusal.InnerImplicitReceiver("with"), refusal)
	}

	@Test
	fun `a suspend call adds the suspend modifier`() {
		val content =
			"""
			package p
			suspend fun load(): Int = 1
			suspend fun demo(): Int {
				return load() + 1
			}
			""".trimIndent()

		val result = plan(content, content.indexOf("load() + 1") + 1)
		val candidate = result.candidates.first { it.label == "load() + 1" }

		assertEquals(listOf("private", "suspend"), candidate.modifiers)
	}

	@Test
	fun `a Composable call adds the Composable annotation`() {
		createSourceFile(
			"Composable.kt",
			"""
			package androidx.compose.runtime
			annotation class Composable
			""".trimIndent(),
		)
		val content =
			"""
			package p
			import androidx.compose.runtime.Composable
			@Composable fun Label(text: String) {}
			@Composable fun Demo(name: String) {
				Label(name)
			}
			""".trimIndent()
		val (start, end) = selection(content, "Label(name)", "Label(name)")

		val candidate = plan(content, start, end).candidates.single()

		assertEquals(listOf("@Composable"), candidate.annotations)
	}

	@Test
	fun `a function-level type parameter is declined and names it`() {
		val content =
			"""
			package p
			fun <T> demo(value: T): String {
				val held: T = value
				return held.toString()
			}
			""".trimIndent()
		val (start, end) = selection(content, "val held", "val held: T = value")

		assertEquals(ExtractionRefusal.UsesTypeParameter("T"), plan(content, start, end).refusal)
	}

	@Test
	fun `taken names include inherited members`() {
		val content =
			"""
			package p
			open class Base { fun helper(): Int = 1 }
			class Child : Base() {
				fun demo(a: Int): Int {
					return a * 2
				}
			}
			""".trimIndent()

		val candidate = plan(content, content.indexOf("a * 2") + 1).candidates.first { it.label == "a * 2" }

		// A private member matching an inherited name is an accidental-override compile error.
		assertTrue("helper" in candidate.takenNames)
		assertTrue("demo" in candidate.takenNames)
	}

	@Test
	fun `a selection spanning two blocks is declined as not a single region`() {
		val content =
			"""
			package p
			fun log(n: Int) {}
			fun demo(c: Boolean, a: Int) {
				if (c) {
					log(a)
				}
				log(a + 1)
			}
			""".trimIndent()
		val (start, end) = selection(content, "log(a)", "log(a + 1)")

		assertEquals(ExtractionRefusal.NotASingleRegion, plan(content, start, end).refusal)
	}

	@Test
	fun `an expression extraction rewrites the call site and adds a member function`() {
		val content =
			"""
			package p
			class C {
				fun demo(a: Int, b: Int): Int {
					return a + b
				}
			}
			""".trimIndent()

		val result = plan(content, content.indexOf("a + b") + 1)
		val candidate = result.candidates.first { it.label == "a + b" }

		assertEquals(
			"""
			package p
			class C {
				fun demo(a: Int, b: Int): Int {
					return total(a, b)
				}

				private fun total(a: kotlin.Int, b: kotlin.Int): kotlin.Int {
					return a + b
				}
			}
			""".trimIndent(),
			apply(content, buildExtractMethodRewrites(result.fileText, candidate, "total")!!),
		)
	}

	@Test
	fun `an it bound by a lambda inside the region is not turned into a parameter`() {
		val content =
			"""
			package p
			fun log(n: Int) {}
			fun demo(names: List<Int>, extra: Int) {
				names.forEach { log(it + extra) }
			}
			""".trimIndent()
		val (start, end) = selection(content, "names.forEach", "names.forEach { log(it + extra) }")

		val candidate = plan(content, start, end).candidates.single()

		// `it` belongs to a lambda the region carries with it, so it is not captured from outside.
		assertEquals(listOf("names", "extra"), candidate.parameters.map { it.name })
	}

	@Test
	fun `a destructuring declaration read after the region is declined`() {
		val content =
			"""
			package p
			data class Point(val a: Int, val b: Int)
			fun demo(p: Point): Int {
				val (x, y) = p
				return x + y
			}
			""".trimIndent()
		val (start, end) = selection(content, "val (x, y)", "val (x, y) = p")

		val refusal = plan(content, start, end).refusal

		assertTrue(refusal is ExtractionRefusal.MultipleOutputs)
		assertEquals(listOf("x", "y"), (refusal as ExtractionRefusal.MultipleOutputs).names)
	}

	@Test
	fun `an output reassigned after the region is declined`() {
		val content =
			"""
			package p
			fun compute(): Int = 1
			fun demo(flag: Boolean): Int {
				var result = compute()
				if (flag) result = 0
				return result
			}
			""".trimIndent()
		val (start, end) = selection(content, "var result", "var result = compute()")

		// A `val` at the call site cannot carry an output the following code assigns to -- which is one
		// value the call site cannot receive, not "more than one value".
		assertEquals(ExtractionRefusal.OutputNotReturnable("result"), plan(content, start, end).refusal)
	}

	@Test
	fun `an inferred type parameter is declined even though the region names no type`() {
		val content =
			"""
			package p
			fun <T> pick(a: T, b: T): T = a
			fun <T> demo(a: T, b: T): T {
				return pick(a, b)
			}
			""".trimIndent()

		assertEquals(
			ExtractionRefusal.UsesTypeParameter("T"),
			plan(content, content.indexOf("pick(a, b)") + 1).refusal,
		)
	}

	@Test
	fun `a labelled return targeting an outer lambda is declined`() {
		val content =
			"""
			package p
			fun demo(items: List<Int>) {
				items.forEach outer@{ item ->
					listOf(item).forEach {
						if (it < 0) return@outer
						println(it)
					}
				}
			}
			""".trimIndent()
		val (start, end) = selection(content, "listOf(item).forEach {", "\t\t}")

		// The nearest lambda is in the region, but `outer@` is not.
		assertEquals(ExtractionRefusal.ExitsRegion, plan(content, start, end).refusal)
	}

	@Test
	fun `an inherited member used inside a with block is not mistaken for the receiver`() {
		val content =
			"""
			package p
			open class Base { fun helper(): Int = 1 }
			class Child : Base() {
				fun demo(n: Int): Int =
					with(n) {
						helper() + 1
					}
			}
			""".trimIndent()

		val result = plan(content, content.indexOf("helper() + 1") + 1)

		// `helper()` comes from the supertype, not from `with`'s receiver.
		assertNull(result.refusal)
		assertEquals("kotlin.Int", result.candidates.first { it.label == "helper() + 1" }.returnTypeText)
	}

	@Test
	fun `a scope receiver outside the stdlib scoping names is still declined`() {
		val content =
			"""
			package p
			class Scope { fun item(n: Int) {} }
			fun column(body: Scope.() -> Unit) {}
			fun demo() {
				column {
					item(1)
				}
			}
			""".trimIndent()
		val (start, end) = selection(content, "item(1)", "item(1)")

		assertEquals(ExtractionRefusal.InnerImplicitReceiver("column"), plan(content, start, end).refusal)
	}

	@Test
	fun `extracting from a getter inserts the new function after the whole property`() {
		val content =
			"""
			package p
			class C {
				var backing: Int = 0
				var total: Int
					get() {
						return backing + 1
					}
					set(value) {
						backing = value
					}
			}
			""".trimIndent()

		val result = plan(content, content.indexOf("backing + 1") + 1)
		val candidate = result.candidates.first { it.label == "backing + 1" }

		assertEquals(
			"""
			package p
			class C {
				var backing: Int = 0
				var total: Int
					get() {
						return next()
					}
					set(value) {
						backing = value
					}

				private fun next(): kotlin.Int {
					return backing + 1
				}
			}
			""".trimIndent(),
			apply(content, buildExtractMethodRewrites(result.fileText, candidate, "next")!!),
		)
	}

	@Test
	fun `a region using the backing field is declined`() {
		val content =
			"""
			package p
			class C {
				var n: Int = 0
					get() {
						return field + 1
					}
			}
			""".trimIndent()

		assertEquals(
			ExtractionRefusal.UsesBackingField,
			plan(content, content.indexOf("field + 1") + 1).refusal,
		)
	}

	@Test
	fun `a compound assignment through a receiver lambda is declined`() {
		val content =
			"""
			package p
			class Counter { var n = 0 }
			fun demo(c: Counter) {
				c.apply {
					n += 1
				}
			}
			""".trimIndent()
		val (start, end) = selection(content, "n += 1", "n += 1")

		// The assignment resolves to a compound access, not a member call, and used to slip through.
		assertEquals(ExtractionRefusal.InnerImplicitReceiver("apply"), plan(content, start, end).refusal)
	}

	@Test
	fun `an increment through a receiver lambda is declined`() {
		val content =
			"""
			package p
			class Counter { var n = 0 }
			fun demo(c: Counter) {
				c.apply {
					n++
				}
			}
			""".trimIndent()
		val (start, end) = selection(content, "n++", "n++")

		assertEquals(ExtractionRefusal.InnerImplicitReceiver("apply"), plan(content, start, end).refusal)
	}

	@Test
	fun `a bare this inside a receiver lambda is declined`() {
		val content =
			"""
			package p
			class Foo(val n: Int)
			fun log(f: Foo) {}
			fun demo(f: Foo) {
				f.apply {
					log(this)
				}
			}
			""".trimIndent()
		val (start, end) = selection(content, "log(this)", "log(this)")

		assertEquals(ExtractionRefusal.InnerImplicitReceiver("apply"), plan(content, start, end).refusal)
	}

	@Test
	fun `a this inside a lambda that does not rebind it is not declined`() {
		val content =
			"""
			package p
			class Foo {
				fun log(f: Foo) {}
				fun demo(items: List<Int>) {
					items.forEach {
						log(this)
					}
				}
			}
			""".trimIndent()
		val (start, end) = selection(content, "log(this)", "log(this)")

		// `forEach` binds `it`, not `this`, so `this` still means the Foo instance after the move.
		assertNull(plan(content, start, end).refusal)
	}

	@Test
	fun `a type parameter reaching only the receiver is declined`() {
		val content =
			"""
			package p
			fun log(s: String) {}
			fun <T> List<T>.summarize() {
				log("size=" + size)
			}
			""".trimIndent()
		val (start, end) = selection(content, "log(\"size=\" + size)", "log(\"size=\" + size)")

		// Nothing in the region names `T`; only the copied receiver does.
		assertEquals(ExtractionRefusal.UsesTypeParameter("T"), plan(content, start, end).refusal)
	}

	@Test
	fun `a labelled break targeting an outer loop is declined`() {
		val content =
			"""
			package p
			fun demo(rows: List<List<Int>>) {
				outer@ for (row in rows) {
					for (cell in row) {
						if (cell < 0) break@outer
						println(cell)
					}
				}
			}
			""".trimIndent()
		val (start, end) = selection(content, "for (cell in row)", "\t\t}")

		assertEquals(ExtractionRefusal.ExitsRegion, plan(content, start, end).refusal)
	}

	@Test
	fun `a labelled continue targeting an outer loop is declined`() {
		val content =
			"""
			package p
			fun demo(rows: List<List<Int>>) {
				outer@ for (row in rows) {
					for (cell in row) {
						if (cell < 0) continue@outer
						println(cell)
					}
				}
			}
			""".trimIndent()
		val (start, end) = selection(content, "for (cell in row)", "\t\t}")

		assertEquals(ExtractionRefusal.ExitsRegion, plan(content, start, end).refusal)
	}

	@Test
	fun `a local function target gets no visibility modifier`() {
		val content =
			"""
			package p
			fun demo(a: Int): Int {
				fun inner(b: Int): Int {
					return b * 2
				}
				return inner(a)
			}
			""".trimIndent()

		val result = plan(content, content.indexOf("b * 2") + 1)
		val candidate = result.candidates.first { it.label == "b * 2" }

		// `private fun` inside a block does not compile, and a local function is only visible from its
		// declaration onward -- so it must land *before* the function that calls it.
		assertEquals(emptyList<String>(), candidate.modifiers)
		assertEquals(
			"""
			package p
			fun demo(a: Int): Int {
				fun doubled(b: kotlin.Int): kotlin.Int {
					return b * 2
				}

				fun inner(b: Int): Int {
					return doubled(b)
				}
				return inner(a)
			}
			""".trimIndent(),
			apply(content, buildExtractMethodRewrites(result.fileText, candidate, "doubled")!!),
		)
	}

	@Test
	fun `a local target inserts the new function before the call site`() {
		val content =
			"""
			package p
			fun demo(a: Int): Int {
				fun inner(b: Int): Int {
					return b * 2
				}
				return inner(a)
			}
			""".trimIndent()

		val result = plan(content, content.indexOf("b * 2") + 1)
		val candidate = result.candidates.first { it.label == "b * 2" }

		assertTrue(candidate.insertOffset < candidate.span.start)
	}

	@Test
	fun `a type parameter on an extension property is declined`() {
		val content =
			"""
			package p
			val <T> List<T>.doubled: Int
				get() {
					return size * 2
				}
			""".trimIndent()
		val (start, end) = selection(content, "return size * 2", "return size * 2")

		// The accessor's type parameters live on its property, the same place its receiver does.
		assertEquals(ExtractionRefusal.UsesTypeParameter("T"), plan(content, start, end).refusal)
	}

	@Test
	fun `a smart cast to an intersection type is declined`() {
		val content =
			"""
			package p
			interface A { fun a(): Int }
			interface B { fun b(): Int }
			fun demo(x: Any): Int {
				if (x is A && x is B) {
					return x.a() + x.b()
				}
				return 0
			}
			""".trimIndent()
		val (start, end) = selection(content, "return x.a() + x.b()", "return x.a() + x.b()")

		// The narrowed type cannot be written out at all, which is not the same as not knowing it.
		assertEquals(ExtractionRefusal.SmartCastParameter("x"), plan(content, start, end).refusal)
	}

	@Test
	fun `a captured local function is declined`() {
		val content =
			"""
			package p
			fun demo(a: Int): Int {
				fun helper(): Int = 1
				return helper() + a
			}
			""".trimIndent()
		val (start, end) = selection(content, "return helper() + a", "return helper() + a")

		assertEquals(
			ExtractionRefusal.CapturedLocalDeclaration("helper"),
			plan(content, start, end).refusal,
		)
	}

	@Test
	fun `a captured local class is declined`() {
		val content =
			"""
			package p
			fun demo(a: Int): Int {
				class Holder(val n: Int)
				return Holder(a).n
			}
			""".trimIndent()
		val (start, end) = selection(content, "return Holder(a).n", "return Holder(a).n")

		assertEquals(
			ExtractionRefusal.CapturedLocalDeclaration("Holder"),
			plan(content, start, end).refusal,
		)
	}

	@Test
	fun `an inline function's lambda parameter is declined, since only an inline function can receive it`() {
		val content =
			"""
			package p
			private inline fun demo(block: () -> Unit) {
				println("start")
				block()
			}
			fun use() = demo {}
			""".trimIndent()
		val (start, end) = selection(content, "println(\"start\")", "block()")

		assertEquals(ExtractionRefusal.InlinedLambdaParameter("block"), plan(content, start, end).refusal)
	}

	@Test
	fun `a noinline lambda parameter of an inline function is passed like any other value`() {
		val content =
			"""
			package p
			private inline fun demo(noinline block: () -> Unit, each: () -> Unit) {
				each()
				println("start")
				block()
			}
			fun use() = demo({}, {})
			""".trimIndent()
		val (start, end) = selection(content, "println(\"start\")", "block()")

		val result = plan(content, start, end)
		val rewritten = apply(content, buildExtractMethodRewrites(result.fileText, result.candidates.single(), "extracted")!!)

		assertEquals(emptyList<String>(), problemsIn(rewritten))
	}

	@Test
	fun `a region in a public inline function is declined, since it cannot call the new private function`() {
		val content =
			"""
			package p
			inline fun demo(each: () -> Unit) {
				each()
				println("start")
				println("end")
			}
			""".trimIndent()
		val (start, end) = selection(content, "println(\"start\")", "println(\"end\")")

		assertEquals(ExtractionRefusal.PublicInlineFunction, plan(content, start, end).refusal)
	}

	@Test
	fun `a region in a public inline property accessor is declined`() {
		val content =
			"""
			package p
			val total: Int
				inline get() {
					println("start")
					println("end")
					return 1
				}
			""".trimIndent()
		val (start, end) = selection(content, "println(\"start\")", "println(\"end\")")

		assertEquals(ExtractionRefusal.PublicInlineFunction, plan(content, start, end).refusal)
	}

	@Test
	fun `a region in an internal inline function is extracted, since it may call a private function`() {
		val content =
			"""
			package p
			internal inline fun demo(each: () -> Unit) {
				each()
				println("start")
				println("end")
			}
			""".trimIndent()
		val (start, end) = selection(content, "println(\"start\")", "println(\"end\")")

		val result = plan(content, start, end)
		val rewritten = apply(content, buildExtractMethodRewrites(result.fileText, result.candidates.single(), "extracted")!!)

		assertEquals(emptyList<String>(), problemsIn(rewritten))
	}

	@Test
	fun `a region in a public inline function of a private class is extracted, since the function is not public API`() {
		val content =
			"""
			package p
			private class Box {
				inline fun demo(each: () -> Unit) {
					each()
					println("start")
					println("end")
				}
			}
			""".trimIndent()
		val (start, end) = selection(content, "println(\"start\")", "println(\"end\")")

		val result = plan(content, start, end)
		val rewritten = apply(content, buildExtractMethodRewrites(result.fileText, result.candidates.single(), "extracted")!!)

		assertEquals(emptyList<String>(), problemsIn(rewritten))
	}

	@Test
	fun `a smart cast the region makes on a value the code after it reads is declined`() {
		val content =
			"""
			package p
			fun demo(text: String?): Int {
				var n = 0
				n += 1
				check(text != null)
				return n + text.length
			}
			""".trimIndent()
		val (start, end) = selection(content, "n += 1", "check(text != null)")

		assertEquals(ExtractionRefusal.SmartCastLost("text"), plan(content, start, end).refusal)
	}

	@Test
	fun `a smart cast a contract call in the region makes is declined`() {
		val content =
			"""
			package p
			fun demo(text: String?): Int {
				println("start")
				requireNotNull(text)
				return text.length
			}
			""".trimIndent()
		val (start, end) = selection(content, "println(\"start\")", "requireNotNull(text)")

		assertEquals(ExtractionRefusal.SmartCastLost("text"), plan(content, start, end).refusal)
	}

	@Test
	fun `a smart cast the code after the region makes itself is not declined`() {
		val content =
			"""
			package p
			fun demo(text: String?): Int {
				println("start")
				println(text)
				if (text == null) return 0
				return text.length
			}
			""".trimIndent()
		val (start, end) = selection(content, "println(\"start\")", "println(text)")

		val result = plan(content, start, end)
		val rewritten = apply(content, buildExtractMethodRewrites(result.fileText, result.candidates.single(), "extracted")!!)

		assertEquals(emptyList<String>(), problemsIn(rewritten))
	}

	@Test
	fun `a smart cast made before the region on a value it also reads is not declined`() {
		val content =
			"""
			package p
			class Box(val text: String?) {
				fun demo(): Int {
					if (text == null) return 0
					println("start")
					println(text)
					return text.length
				}
			}
			""".trimIndent()
		val (start, end) = selection(content, "println(\"start\")", "println(text)")

		val result = plan(content, start, end)
		val rewritten = apply(content, buildExtractMethodRewrites(result.fileText, result.candidates.single(), "extracted")!!)

		assertEquals(emptyList<String>(), problemsIn(rewritten))
	}

	@Test
	fun `an extension property accessor keeps its receiver`() {
		val content =
			"""
			package p
			class Foo(val n: Int)
			fun Foo.bar(): Int = n * 2
			val Foo.doubled: Int
				get() {
					return bar() + 1
				}
			""".trimIndent()

		val result = plan(content, content.indexOf("bar() + 1") + 1)
		val candidate = result.candidates.first { it.label == "bar() + 1" }

		assertEquals("Foo", candidate.receiverTypeText)
	}

	@Test
	fun `a smart-cast parameter is declined`() {
		val content =
			"""
			package p
			fun demo(value: Any): Int {
				if (value is String) {
					return value.length + 1
				}
				return 0
			}
			""".trimIndent()

		// `value: Any` breaks the moved body; `value: String` breaks the call site.
		assertEquals(
			ExtractionRefusal.SmartCastParameter("value"),
			plan(content, content.indexOf("value.length + 1") + 1).refusal,
		)
	}

	@Test
	fun `a file the analysis cannot reach is declined as not analysable, not as a bad selection`() {
		createSourceFile("Main.kt", "package p\n")
		val missing = env.sourceRoots.first().resolve("Absent.kt")

		// "Select an expression, or whole statements inside one block" would blame a selection that
		// never got looked at.
		assertEquals(
			ExtractionRefusal.CouldNotAnalyse,
			buildExtractMethodPlan(env, missing, 0, 0, documentVersion = 1, cancelChecker = noopCancelChecker()).refusal,
		)
	}

	@Test
	fun `cancellation propagates instead of being reported as a refusal`() {
		val content =
			"""
			package p
			fun demo(a: Int): Int {
				return a * 2
			}
			""".trimIndent()
		createSourceFile("Main.kt", content)
		val path = env.sourceRoots.first().resolve("Main.kt")
		val cancelled = ScheduledCancelChecker(ICancelChecker.CANCELLED)

		// A cancelled action has no result to report; swallowing this would flash a message at a user
		// who already moved on.
		assertThrows(CancellationException::class.java) {
			buildExtractMethodPlan(
				env,
				path,
				content.indexOf("a * 2"),
				content.indexOf("a * 2") + 5,
				documentVersion = 1,
				cancelChecker = cancelled,
			)
		}
	}

	@Test
	fun `a type the file does not import is emitted fully qualified`() {
		val content =
			"""
			package p
			fun demo() {
				val d = java.util.Date()
				println(d.time)
			}
			""".trimIndent()
		val (start, end) = selection(content, "println(d.time)", "println(d.time)")

		val result = plan(content, start, end)
		val candidate = result.candidates.single()

		// `Date` came from inference, so the file names it nowhere and a short name would not resolve.
		assertEquals(listOf("d" to "java.util.Date"), candidate.parameters.map { it.name to it.typeText })
		assertEquals(
			"""
			package p
			fun demo() {
				val d = java.util.Date()
				extracted(d)
			}

			private fun extracted(d: java.util.Date) {
				println(d.time)
			}
			""".trimIndent(),
			apply(content, buildExtractMethodRewrites(result.fileText, candidate, "extracted")!!),
		)
	}

	@Test
	fun `a platform type is emitted as its lower bound rather than as String bang`() {
		val content =
			"""
			package p
			fun demo() {
				val v = System.getProperty("k")
				println(v.length)
			}
			""".trimIndent()
		val (start, end) = selection(content, "println(v.length)", "println(v.length)")

		val candidate = plan(content, start, end).candidates.single()

		// `String!` is not Kotlin syntax; the lower bound is what the moved body already assumes.
		assertEquals(listOf("v" to "kotlin.String"), candidate.parameters.map { it.name to it.typeText })
	}

	@Test
	fun `a suspend call inside a nested suspend lambda does not add the suspend modifier`() {
		val content =
			"""
			package p
			suspend fun work() {}
			fun launchIt(block: suspend () -> Unit) {}
			fun demo() {
				launchIt { work() }
				println("x")
			}
			""".trimIndent()
		val (start, end) = selection(content, "launchIt { work() }", "launchIt { work() }")

		val candidate = plan(content, start, end).candidates.single()

		// `demo` is not a suspend context, so a `suspend fun` here would not compile at the call site.
		assertEquals(listOf("private"), candidate.modifiers)
	}

	@Test
	fun `a suspend call inside an ordinary inline lambda still adds the suspend modifier`() {
		val content =
			"""
			package p
			suspend fun work(n: Int) {}
			suspend fun demo(items: List<Int>) {
				items.forEach { work(it) }
				println("x")
			}
			""".trimIndent()
		val (start, end) = selection(content, "items.forEach", "items.forEach { work(it) }")

		val candidate = plan(content, start, end).candidates.single()

		// `forEach`'s lambda runs in the caller's context, so the suspension is the new function's.
		assertEquals(listOf("private", "suspend"), candidate.modifiers)
	}

	@Test
	fun `statements inside a suspend lambda still add the suspend modifier`() {
		val content =
			"""
			package p
			suspend fun work() {}
			fun launchIt(block: suspend () -> Unit) {}
			fun demo() {
				launchIt {
					work()
				}
			}
			""".trimIndent()
		val start = content.indexOf("work()", content.indexOf("launchIt {"))

		val candidate = plan(content, start, start + "work()".length).candidates.single()

		// The region is *inside* the suspend lambda, so its own call site is a suspend context.
		assertEquals(listOf("private", "suspend"), candidate.modifiers)
	}

	@Test
	fun `a local extension member reached through a qualified call is declined`() {
		val content =
			"""
			package p
			class Holder(val n: Int)
			fun demo(h: Holder): Int {
				fun Holder.twice(): Int = n * 2
				return h.twice() + 1
			}
			""".trimIndent()
		val (start, end) = selection(content, "return h.twice() + 1", "return h.twice() + 1")

		// A qualified selector is NOT skipped: `twice` is local, so it goes out of scope with the move.
		assertEquals(
			ExtractionRefusal.CapturedLocalDeclaration("twice"),
			plan(content, start, end).refusal,
		)
	}

	@Test
	fun `a member extension invoked on a with receiver is declined`() {
		val content =
			"""
			package p
			class Holder(val n: Int)
			class Scope { fun Holder.doubled(): Int = n * 2 }
			fun demo(h: Holder): Int = with(Scope()) { h.doubled() + 1 }
			""".trimIndent()
		val (start, end) = selection(content, "h.doubled() + 1", "h.doubled() + 1")

		// `h.doubled()` reads as fully qualified but its *dispatch* receiver is `with`'s. This is the
		// pervasive Compose shape (`with(density) { size.toPx() }`), so the selector guard in
		// `innerImplicitReceiver` must stay shallow enough not to skip a call selector.
		assertEquals(ExtractionRefusal.InnerImplicitReceiver("with"), plan(content, start, end).refusal)
	}

	@Test
	fun `a value typed by a local class is declined rather than emitted`() {
		val content =
			"""
			package p
			fun demo(): Int {
				class Holder(val n: Int)
				val h = Holder(1)
				return h.n + 1
			}
			""".trimIndent()
		val (start, end) = selection(content, "return h.n + 1", "return h.n + 1")

		// `Holder` is out of scope at the insertion point, so no parameter for `h` can be written.
		assertEquals(
			ExtractionRefusal.CapturedLocalDeclaration("Holder"),
			plan(content, start, end).refusal,
		)
	}

	@Test
	fun `a local object used as a qualifier is declined rather than dropped`() {
		val content =
			"""
			package p
			fun demo(): Int {
				object Cfg { val n = 1 }
				return Cfg.n + 1
			}
			""".trimIndent()
		val (start, end) = selection(content, "return Cfg.n + 1", "return Cfg.n + 1")

		// A class symbol is not callable, so it used to fail the capture cast and vanish silently.
		assertEquals(
			ExtractionRefusal.CapturedLocalDeclaration("Cfg"),
			plan(content, start, end).refusal,
		)
	}

	@Test
	fun `a tail return in a secondary constructor extracts a Unit function`() {
		val content =
			"""
			package p
			class Foo {
				constructor(x: Int) {
					println(x)
					return
				}
			}
			""".trimIndent()
		val (start, end) = selection(content, "println(x)", "return")

		val result = plan(content, start, end)
		val candidate = result.candidates.single()

		// A constructor's symbol returns the constructed class, but its `return` carries no value.
		assertNull(candidate.returnTypeText)
		assertEquals(
			"""
			package p
			class Foo {
				constructor(x: Int) {
					return tail(x)
				}

				private fun tail(x: kotlin.Int) {
					println(x)
					return
				}
			}
			""".trimIndent(),
			apply(content, buildExtractMethodRewrites(result.fileText, candidate, "tail")!!),
		)
	}

	@Test
	fun `a single destructuring entry read after the region is not reported as more than one value`() {
		val content =
			"""
			package p
			data class Point(val a: Int, val b: Int)
			fun demo(p: Point): Int {
				val (x, y) = p
				return x + 1
			}
			""".trimIndent()
		val (start, end) = selection(content, "val (x, y)", "val (x, y) = p")

		// One value, in a form the call site cannot receive -- not "more than one value".
		assertEquals(ExtractionRefusal.OutputNotReturnable("x"), plan(content, start, end).refusal)
	}

	@Test
	fun `a local fun target validates its name against the enclosing block, not the class`() {
		val content =
			"""
			package p
			class C {
				fun demo(a: Int): Int {
					fun inner(b: Int): Int {
						return b * 2
					}
					return inner(a)
				}
			}
			""".trimIndent()

		val candidate = plan(content, content.indexOf("b * 2") + 1).candidates.first { it.label == "b * 2" }

		// A sibling local named `inner` is what the new local `fun` would redeclare; `demo` is not.
		assertTrue("inner" in candidate.takenNames)
		assertTrue("demo" !in candidate.takenNames)
	}

	@Test
	fun `a parameter whose type cannot be written out is declined`() {
		val content =
			"""
			package p
			fun demo(): Int {
				val helper = object {
					fun value(): Int = 1
				}
				return helper.value()
			}
			""".trimIndent()

		assertEquals(
			ExtractionRefusal.UnrenderableType,
			plan(content, content.indexOf("helper.value()") + 1).refusal,
		)
	}

	@Test
	fun `a region inside an anonymous function argument anchors on the enclosing member`() {
		val content =
			"""
			package p
			class C {
				fun demo() {
					register(fun(v: Int) {
						work(v)
					})
				}
				fun register(h: (Int) -> Unit) {}
				fun work(n: Int) {}
			}
			""".trimIndent()

		val candidate = plan(content, content.indexOf("work(v)") + 1).candidates.first { it.label == "work(v)" }

		// The anonymous function is a value, not a declaration a sibling can follow: the new member must
		// anchor on the enclosing `fun demo`, not one character early inside `register(...)`.
		val demoEnd = content.indexOf("\t}\n\tfun register") + 2
		assertEquals(demoEnd, candidate.insertOffset)
		assertEquals("\t", candidate.insertIndent)
		assertEquals(listOf("private"), candidate.modifiers)
		assertEquals(listOf("v" to "kotlin.Int"), candidate.parameters.map { it.name to it.typeText })
	}

	@Test
	fun `a region inside an anonymous function initializer anchors on the enclosing function`() {
		val content =
			"""
			package p
			fun demo() {
				val f = fun(): Int {
					return compute()
				}
				f()
			}
			fun compute(): Int = 1
			""".trimIndent()

		val candidate = plan(content, content.indexOf("compute()") + 1).candidates.first { it.label == "compute()" }

		assertEquals("", candidate.insertIndent)
		val demoEnd = content.indexOf("}\nfun compute") + 1
		assertEquals(demoEnd, candidate.insertOffset)
		assertEquals(listOf("private"), candidate.modifiers)
	}

	@Test
	fun `a region inside an anonymous extension function is declined`() {
		val content =
			"""
			package p
			fun demo(): Int {
				val f = fun String.(): Int {
					return length + 1
				}
				return f("ab")
			}
			""".trimIndent()

		val refusal = plan(content, content.indexOf("length + 1") + 1).refusal

		assertEquals(ExtractionRefusal.AnonymousExtensionFunction, refusal)
	}

	@Test
	fun `reading a Composable property getter adds the Composable annotation`() {
		createSourceFile(
			"Composable.kt",
			"""
			package androidx.compose.runtime
			annotation class Composable
			""".trimIndent(),
		)
		val content =
			"""
			package p
			import androidx.compose.runtime.Composable
			object Palette {
				val accent: Int
					@Composable get() = 1
			}
			fun use(n: Int) {}
			@Composable fun Demo() {
				use(Palette.accent)
			}
			""".trimIndent()

		val candidate = plan(content, content.indexOf("Palette.accent") + 1).candidates.first { it.label == "Palette.accent" }

		assertEquals(listOf("@Composable"), candidate.annotations)
	}

	@Test
	fun `reading a plain property getter adds no annotation`() {
		createSourceFile(
			"Composable.kt",
			"""
			package androidx.compose.runtime
			annotation class Composable
			""".trimIndent(),
		)
		val content =
			"""
			package p
			import androidx.compose.runtime.Composable
			object Palette {
				val accent: Int
					get() = 1
			}
			fun use(n: Int) {}
			@Composable fun Demo() {
				use(Palette.accent)
			}
			""".trimIndent()

		val candidate = plan(content, content.indexOf("Palette.accent") + 1).candidates.first { it.label == "Palette.accent" }

		assertEquals(emptyList<String>(), candidate.annotations)
	}

	@Test
	fun `a return inside a local function declared in the region is not an exit`() {
		val content =
			"""
			package p
			fun demo(a: Int): Int {
				fun helper(): Int {
					return a * 2
				}
				val x = helper()
				return x
			}
			""".trimIndent()
		val (start, end) = selection(content, "fun helper", "val x = helper()")

		val result = plan(content, start, end)

		assertNull(result.refusal)
		val candidate = result.candidates.single()
		assertEquals(CallSiteForm.AssignOutput("x"), candidate.callSite)
		assertEquals(listOf("a"), candidate.parameters.map { it.name })
	}

	@Test
	fun `a return inside an anonymous object override in the region is not an exit`() {
		val content =
			"""
			package p
			interface Runner { fun run() }
			fun work() {}
			fun use(r: Runner) {}
			fun demo(flag: Boolean) {
				val r = object : Runner {
					override fun run() {
						if (flag) return
						work()
					}
				}
				use(r)
			}
			""".trimIndent()
		val (start, end) = selection(content, "val r = object", "use(r)")

		val result = plan(content, start, end)

		assertNull(result.refusal)
		val candidate = result.candidates.single()
		assertEquals(listOf("flag"), candidate.parameters.map { it.name })
		assertEquals(CallSiteForm.Call, candidate.callSite)
	}

	@Test
	fun `a return inside an anonymous function declared in the region is not an exit`() {
		val content =
			"""
			package p
			fun compute(): Int = 1
			fun accept(g: () -> Int) {}
			fun demo() {
				val f = fun(): Int {
					return compute()
				}
				accept(f)
			}
			""".trimIndent()
		val (start, end) = selection(content, "val f = fun", "accept(f)")

		val result = plan(content, start, end)

		assertNull(result.refusal)
		val candidate = result.candidates.single()
		assertEquals(CallSiteForm.Call, candidate.callSite)
		assertNull(candidate.returnTypeText)
	}

	@Test
	fun `a tail return is recognised when a nested function in the region also returns`() {
		val content =
			"""
			package p
			fun demo(a: Int): Int {
				fun helper(): Int {
					return a * 2
				}
				return helper()
			}
			""".trimIndent()
		val (start, end) = selection(content, "fun helper", "return helper()")

		val candidate = plan(content, start, end).candidates.single()

		assertEquals(CallSiteForm.Return, candidate.callSite)
		assertEquals("kotlin.Int", candidate.returnTypeText)
	}

	@Test
	fun `a non-local return from a lambda in the region is still an exit`() {
		// A lambda is transparent to an unlabelled `return`, so this one really does leave the region.
		val content =
			"""
			package p
			fun demo(items: List<Int>): Int {
				items.forEach { item ->
					if (item > 0) return item
				}
				return 0
			}
			""".trimIndent()
		val (start, end) = selection(content, "items.forEach", "\t}")

		assertEquals(ExtractionRefusal.ExitsRegion, plan(content, start, end).refusal)
	}

	@Test
	fun `a tail return belonging to an anonymous function wrapped around the region is an exit`() {
		val content =
			"""
			package p
			fun compute(): Int = 1
			fun demo() {
				val f = fun(): Int {
					val a = compute()
					return a
				}
				println(f())
			}
			""".trimIndent()
		val (start, end) = selection(content, "val a = compute()", "return a")

		assertEquals(ExtractionRefusal.ExitsRegion, plan(content, start, end).refusal)
	}

	@Test
	fun `a labelled tail return is an exit`() {
		val content =
			"""
			package p
			fun f(n: Int): Int = n
			fun demo(items: List<Int>) {
				items.forEach {
					val a = f(it)
					return@forEach
				}
			}
			""".trimIndent()
		val (start, end) = selection(content, "val a = f(it)", "return@forEach")

		assertEquals(ExtractionRefusal.ExitsRegion, plan(content, start, end).refusal)
	}

	@Test
	fun `a multi-line string in the region is recorded and emitted verbatim`() {
		val quotes = "\"\"\""
		val content =
			"package p\n" +
				"fun send(s: String) {}\n" +
				"fun demo() {\n" +
				"\tif (true) {\n" +
				"\t\tsend($quotes\n" +
				"line one\n" +
				"$quotes)\n" +
				"\t}\n" +
				"}\n"
		val (start, end) = selection(content, "send($quotes", "$quotes)")

		val candidate = plan(content, start, end).candidates.single()

		assertEquals(1, candidate.rawStringSpans.size)
		assertEquals(content.indexOf(quotes), candidate.rawStringSpans.single().start)
		assertEquals(content.indexOf("$quotes)") + quotes.length, candidate.rawStringSpans.single().end)

		val text = apply(content, buildExtractMethodRewrites(content, candidate, "emit")!!)
		assertTrue("the literal must not gain an indent level", text.contains("\nline one\n"))
	}

	@Test
	fun `a plan preempted once by another edit is retried rather than dropped`() {
		val content =
			"""
			package p
			fun demo(a: Int, b: Int): Int {
				return b * a + a
			}
			""".trimIndent()
		createSourceFile("Main.kt", content)
		val path = env.sourceRoots.first().resolve("Main.kt")
		val offset = content.indexOf("b * a") + 1

		val result = buildExtractMethodPlan(env, path, offset, offset, 1, preemptedOnceCancelChecker())

		assertTrue(result.candidates.any { it.label == "b * a" })
	}
}
