package org.appdevforall.codeonthego.plugins.manager.services.sqltemplate

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.appdevforall.codeonthego.plugins.services.RoomSchema
import org.appdevforall.codeonthego.plugins.services.SqlTemplateException
import org.appdevforall.codeonthego.plugins.services.SqlTemplateFunction
import org.junit.Assert.assertThrows
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.math.BigDecimal
import java.math.BigInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier

class SqlTemplateRendererTest {
	private fun render(
		text: String,
		variables: Map<String, Any?> = emptyMap(),
		functions: Map<String, SqlTemplateFunction> = emptyMap(),
		timeoutMillis: Long = 5_000,
	) = SqlTemplateRenderer.render("t.sql.peb", text, variables, functions, timeoutMillis)

	private fun failure(
		text: String,
		variables: Map<String, Any?> = emptyMap(),
		functions: Map<String, SqlTemplateFunction> = emptyMap(),
		timeoutMillis: Long = 5_000,
	): String = assertThrows(SqlTemplateException::class.java) { render(text, variables, functions, timeoutMillis) }.message!!

	@Test
	fun `uses the project templates' delimiters and newline trimming`() {
		val text = "SELECT\${% if wide %}\n *\${% else %}\n id\${% endif %}\nFROM t \${# a comment #}\n;"
		// A closing %} or #} eats the line break after it, as in a project template.
		assertThat(render(text, mapOf("wide" to true))).isEqualTo("SELECT *FROM t ;")
		assertThat(render("\${{ a }} \${{ b }}", mapOf("a" to 1L, "b" to "x"))).isEqualTo("1 x")
	}

	@Test
	fun `autoescaping is off`() {
		assertThat(render("\${{ s }}", mapOf("s" to "a < b && c > 'd'"))).isEqualTo("a < b && c > 'd'")
	}

	@Test
	fun `sql_ident quotes a name and doubles its quotes`() {
		assertThat(render("SELECT * FROM \${{ t | sql_ident }}", mapOf("t" to "we\"ird table")))
			.isEqualTo("SELECT * FROM \"we\"\"ird table\"")
		assertThat(failure("\${{ n | sql_ident }}", mapOf("n" to 3L))).contains("sql_ident at line 1 needs a string, not a Long")
		assertThat(failure("\${{ n | sql_ident }}", mapOf("n" to null))).contains("needs a string, not null")
		assertThat(failure("\${{ n | sql_ident }}", mapOf("n" to "a\u0000b"))).contains("NUL")
	}

	@Test
	fun `sql_literal writes literals that read back the same`() {
		val variables =
			mapOf(
				"s" to "it's",
				"n" to null,
				"l" to -42L,
				"d" to 2.5,
				"whole" to 2.0,
				"big" to 1e300,
				"yes" to true,
				"no" to false,
			)
		val text =
			"\${{ s | sql_literal }} \${{ n | sql_literal }} \${{ l | sql_literal }} \${{ d | sql_literal }} " +
				"\${{ whole | sql_literal }} \${{ big | sql_literal }} \${{ yes | sql_literal }} \${{ no | sql_literal }}"
		assertThat(render(text, variables)).isEqualTo("'it''s' NULL (-42) 2.5 2.0 1.0E300 1 0")
		assertThat(failure("\${{ x | sql_literal }}", mapOf("x" to Double.NaN))).contains("NaN has no SQL literal")
		assertThat(failure("\${{ x | sql_literal }}", mapOf("x" to "a\u0000"))).contains("NUL")
		assertThat(failure("\${{ x | sql_literal }}", mapOf("x" to listOf(1L)))).contains("cannot quote")
	}

	@Test
	fun `an unknown variable is an error naming it and its line`() {
		assertThat(failure("SELECT 1\n\${{ missing }}")).contains("missing")
		assertThat(failure("SELECT 1\n\${{ missing }}")).contains("line 2")
	}

	@Test
	fun `a supplier is called only when the template reads it, and once`() {
		val calls = AtomicInteger()
		val counted = Supplier { calls.incrementAndGet() * 10L }
		assertThat(render("\${% if false %}\${{ lazy }}\${% endif %}x", mapOf("lazy" to counted))).isEqualTo("x")
		assertThat(calls.get()).isEqualTo(0)
		assertThat(render("\${{ lazy }} \${{ lazy }}", mapOf("lazy" to counted))).isEqualTo("10 10")
		assertThat(calls.get()).isEqualTo(1)
		// in a map and a list too, and still once when read twice through them
		val nestedCalls = AtomicInteger()
		val nested =
			mapOf(
				"db" to
					mapOf(
						"tables" to
							listOf(
								Supplier {
									nestedCalls.incrementAndGet()
									"users"
								},
							),
					),
			)
		assertThat(render("\${{ db.tables[0] | sql_ident }} \${{ db.tables[0] }}", nested)).isEqualTo("\"users\" users")
		assertThat(nestedCalls.get()).isEqualTo(1)
		// reading one element of a list, even twice, reads none of the others
		val other = AtomicInteger()
		val list =
			mapOf(
				"l" to
					listOf(
						Supplier { "a" },
						Supplier {
							other.incrementAndGet()
							"b"
						},
					),
			)
		assertThat(render("\${{ l[0] }}\${{ l[0] }}", list)).isEqualTo("aa")
		assertThat(other.get()).isEqualTo(0)
	}

	@Test
	fun `a function runs only when called, with its arguments in order`() {
		val seen = mutableListOf<List<Any?>>()
		val rowCount =
			SqlTemplateFunction { args ->
				// A copy: the arguments are valid only during the call.
				seen += args.toList()
				7L
			}
		val functions = mapOf("row_count" to rowCount)
		assertThat(render("\${% if false %}\${{ row_count('a', 't') }}\${% endif %}none", functions = functions)).isEqualTo("none")
		assertThat(seen).isEmpty()
		assertThat(render("\${{ row_count('a.db', 'users') + 1 }}", functions = functions)).isEqualTo("8")
		assertThat(seen).containsExactly(listOf("a.db", "users"))
	}

	@Test
	fun `a function's value can be a list of maps the template loops over`() {
		val sample = SqlTemplateFunction { listOf(mapOf("id" to 1L), mapOf("id" to 2L)) }
		val text = "\${% for r in sample_rows() %}\${{ r.id }},\${% endfor %}"
		assertThat(render(text, functions = mapOf("sample_rows" to sample))).isEqualTo("1,2,")
	}

	@Test
	fun `a failing function stops the render with its name and error`() {
		val fails = SqlTemplateFunction { throw IllegalStateException("no such table: t") }
		val message = failure("SELECT\n\${{ row_count('a', 't') }}", functions = mapOf("row_count" to fails))
		assertThat(message).contains("row_count(...) at line 2 failed: no such table: t")
	}

	@Test
	fun `the time limit covers the whole render and interrupts a function`() {
		val entered = CountDownLatch(1)
		val interrupted = CountDownLatch(1)
		val slow =
			SqlTemplateFunction {
				entered.countDown()
				try {
					Thread.sleep(10_000)
				} catch (e: InterruptedException) {
					interrupted.countDown()
					throw e
				}
				1L
			}
		val started = System.nanoTime()
		val message = failure("\${{ slow() }}", functions = mapOf("slow" to slow), timeoutMillis = 200)
		// The message does not depend on when the render thread ran: before the function, or inside it.
		assertThat(message).contains("did not finish within 200 ms")
		assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(5_000L)
		// A render thread scheduled late never calls the function; one that did must have been interrupted in it.
		if (entered.count == 0L) assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue()
	}

	@Test(timeout = 20_000)
	fun `a stopped render interrupts the function in progress`() {
		// Deterministic: the render is stopped only once the function has started (by interrupting the caller, which
		// cancels the render as the time limit does).
		val entered = CountDownLatch(1)
		val interrupted = CountDownLatch(1)
		val slow =
			SqlTemplateFunction {
				entered.countDown()
				try {
					Thread.sleep(60_000)
				} catch (e: InterruptedException) {
					interrupted.countDown()
					throw e
				}
				1L
			}
		var thrown: Throwable? = null
		val caller =
			Thread {
				try {
					render("\${{ slow() }}", functions = mapOf("slow" to slow), timeoutMillis = 60_000)
				} catch (t: Throwable) {
					thrown = t
				}
			}
		caller.start()
		assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue()
		caller.interrupt()
		caller.join(10_000)
		assertThat(thrown).isInstanceOf(InterruptedException::class.java)
		assertThat(interrupted.await(10, TimeUnit.SECONDS)).isTrue()
	}

	@Test
	fun `bad names, values and limits are refused before rendering`() {
		val fn = SqlTemplateFunction { null }
		assertThrows(IllegalArgumentException::class.java) { render("x", functions = mapOf("row-count" to fn)) }
		assertThrows(IllegalArgumentException::class.java) { render("x", functions = mapOf("range" to fn)) }
		assertThrows(IllegalArgumentException::class.java) { render("x", functions = mapOf("sql_literal" to fn)) }
		// U6: the names of the filters this engine replaces are reserved too, as the API says.
		for (filter in listOf("replace", "join", "split")) {
			assertThrows(IllegalArgumentException::class.java) { render("x", functions = mapOf(filter to fn)) }
		}
		// F1093: Pebble reads these as literals, so a function of that name could never be called.
		for (literal in listOf("true", "TRUE", "false", "FALSE", "null", "NULL", "none", "NONE")) {
			assertThrows(IllegalArgumentException::class.java) { render("x", functions = mapOf(literal to fn)) }
		}
		// F1114: Pebble's lexer reads these words as operators before names, so `not(x)` is never a call.
		for (operator in listOf("and", "or", "not", "is", "contains", "equals")) {
			assertThrows(IllegalArgumentException::class.java) { render("x", functions = mapOf(operator to fn)) }
		}
		// F1102: other spellings are not Pebble literals, so they are ordinary function names.
		val named = SqlTemplateFunction { "called" }
		assertThat(render("\${{ None() }} \${{ True() }}", functions = mapOf("None" to named, "True" to named))).isEqualTo("called called")
		assertThrows(IllegalArgumentException::class.java) { render("x", mapOf("when" to java.util.Date())) }
		assertThrows(IllegalArgumentException::class.java) { render("x", mapOf("m" to mapOf(1 to "a"))) }
		assertThrows(IllegalArgumentException::class.java) { render("x", timeoutMillis = 0) }
	}

	@Test
	fun `a supplier or function that returns another type fails the render`() {
		assertThat(failure("\${{ v }}", mapOf("v" to Supplier { Any() }))).contains("cannot be a template value")
		assertThat(failure("\${{ f() }}", functions = mapOf("f" to SqlTemplateFunction { Any() }))).contains("cannot be a template value")
	}

	@Test
	fun `a render past the size limit fails`() {
		val text = "\${% for i in range(1, 5000) %}\${{ chunk }}\${% endfor %}"
		assertThat(failure(text, mapOf("chunk" to "x".repeat(1024)))).contains("Tried to write more than")
	}

	private fun renderThreads() = Thread.getAllStackTraces().keys.filter { it.name == "sql-template-render" && it.isAlive }

	private fun awaitNoRenderThread(): Boolean {
		val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
		while (System.nanoTime() < until) {
			if (renderThreads().isEmpty()) return true
			Thread.sleep(20)
		}
		return false
	}

	@Test
	fun `a busy loop that writes nothing is stopped by the time limit and its thread ends`() {
		val message =
			failure("\${% for i in range(1, 100000) %}\${% for j in range(1, 100000) %}\${% endfor %}\${% endfor %}", timeoutMillis = 200)
		assertThat(message).contains("did not finish within 200 ms")
		assertThat(awaitNoRenderThread()).isTrue()
	}

	// About 2^40 calls that write nothing, so neither the output cap nor the stack ends it.
	@Test
	fun `a recursive macro is stopped by the time limit and its thread ends`() {
		val text =
			"\${% macro f(n) %}\${% if n > 0 %}\${{ f(n - 1) }}\${{ f(n - 1) }}\${% endif %}\${% endmacro %}\${{ f(40) }}"
		assertThat(failure(text, timeoutMillis = 200)).contains("did not finish within 200 ms")
		assertThat(awaitNoRenderThread()).isTrue()
	}

	// A template is its own text (StringLoader), so a template can include itself; the same 2^40 shape as the macro.
	@Test
	fun `a template that includes itself is stopped by the time limit and its thread ends`() {
		val self = "\${% if n > 0 %}\${% include s with {\"n\": n - 1} %}\${% include s with {\"n\": n - 1} %}\${% endif %}"
		val text = "\${% include s with {\"n\": 40} %}"
		assertThat(failure(text, mapOf("s" to self), timeoutMillis = 200)).contains("did not finish within 200 ms")
		assertThat(awaitNoRenderThread()).isTrue()
	}

	@Test
	fun `a macro and an include still render`() {
		val text = "\${% macro twice(x) %}\${{ x }}\${{ x }}\${% endmacro %}\${{ twice(\"ab\") }}-\${% include s with {\"v\": 3} %}"
		assertThat(render(text, mapOf("s" to "[\${{ v }}]"))).isEqualTo("abab-[3]")
	}

	@Test
	fun `a loop over a map or list still works, with its loop variables`() {
		val text = "\${% for k in m %}\${{ k.key }}=\${{ k.value }}:\${{ loop.index }}/\${{ loop.length }},\${% endfor %}"
		assertThat(render(text, mapOf("m" to mapOf("a" to 1L, "b" to 2L)))).isEqualTo("a=1:0/2,b=2:1/2,")
		assertThat(render("\${% for x in l %}\${{ x }}\${% else %}none\${% endfor %}", mapOf("l" to emptyList<Any>()))).isEqualTo("none")
	}

	@Test
	fun `range past the cap fails with a clear error, and a normal range is unchanged`() {
		val message = failure("\${% for i in range(1, 9999999999) %}\${% endfor %}")
		assertThat(message).contains("the most is 100000")
		assertThat(failure("\${% for i in range(0, 100000) %}\${% endfor %}")).contains("the most is 100000")
		assertThat(render("\${% for i in range(1, 100000) %}\${% endfor %}ok")).isEqualTo("ok")
		assertThat(render("\${% for i in range(1, 5) %}\${{ i }}\${% endfor %}")).isEqualTo("12345")
		assertThat(render("\${% for i in range(10, 1, -3) %}\${{ i }},\${% endfor %}")).isEqualTo("10,7,4,1,")
		assertThat(render("\${% for i in range(5, 1) %}\${{ i }}\${% endfor %}none")).isEqualTo("none")
		assertThat(render("\${% for c in range('a', 'e', 2) %}\${{ c }}\${% endfor %}")).isEqualTo("ace")
		assertThat(render("\${% for i in range(1, 9, increment=4) %}\${{ i }},\${% endfor %}")).isEqualTo("1,5,9,")
		assertThat(failure("\${% for i in range(1, 5, 0) %}\${% endfor %}")).contains("different than 0")
		assertThat(failure("\${% for i in range(1, 'z') %}\${% endfor %}")).contains("Number or String")
		assertThat(failure("\${% for i in range(-9223372036854775807, 9223372036854775807) %}\${% endfor %}")).contains("the most is")
	}

	// F01: strings a template builds without printing them must not exhaust memory.
	@Test
	fun `doubling a string by concatenation fails promptly with the limit message`() {
		val started = System.nanoTime()
		val message = failure("\${% set s = \"x\" %}\${% for i in range(1, 40) %}\${% set s = s ~ s %}\${% endfor %}")
		assertThat(message).contains("is too long: the most is 4194304")
		assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(3_000)
		assertThat(failure("\${% set s = \"x\" %}\${% for i in range(1, 40) %}\${% set s = s + s %}\${% endfor %}"))
			.contains("is too long")
		// Not stored by set: passed on to an include.
		val big = mapOf("s" to "x".repeat(3_000_000), "t" to "")
		assertThat(failure("\${% include t with {\"s\": s ~ s} %}", big)).contains("is too long")
		assertThat(failure("\${{ f(s ~ s) }}", big, mapOf("f" to SqlTemplateFunction { "" }))).contains("is too long")
	}

	@Test
	fun `doubling a list or growing a string by replace or join fails with a limit message`() {
		assertThat(failure("\${% set l = [1] %}\${% for i in range(1, 40) %}\${% set l = l | merge(l) %}\${% endfor %}"))
			.contains("is too long")
		val grow = "\${% set s = s | replace({\"x\": s}) %}"
		assertThat(failure("\${% set s = \"xxxxxxxx\" %}\${% for i in range(1, 40) %}$grow\${% endfor %}")).contains("the most is 4194304")
		assertThat(failure("\${{ s | replace({\"x\": s}) }}", mapOf("s" to "x".repeat(3_000)))).contains("replace would make a string")
		assertThat(failure("\${{ l | join(s) }}", mapOf("l" to List(100) { "a" }, "s" to "x".repeat(100_000)))).contains("join would make")
	}

	// set checks only a call's result (addAll's Boolean), so a method call must not grow a value past the caps.
	@Test
	fun `a template cannot call a method with arguments or one that changes a value`() {
		val doubling = "\${% set l = [1] %}\${% for i in range(1, 25) %}\${% set ok = l.addAll(l) %}\${% endfor %}\${{ l.size() }}"
		assertThat(failure(doubling)).contains("addAll(java.util.Collection) method is denied")
		assertThat(failure("\${{ s.concat(s) }}", mapOf("s" to "x"))).contains("String.concat(java.lang.String) method is denied")
		assertThat(failure("\${% set l = [1] %}\${{ l.clear() }}")).contains("is denied")
		assertThat(failure("\${% set l = [1] %}\${{ l.clear }}")).contains("is denied")
		// The engine's own `template` global.
		assertThat(failure("\${{ template.name }}")).contains("is denied")
		assertThat(failure("\${{ template.evaluate(null) }}")).contains("is denied")
	}

	@Test
	fun `a template still reads getters, sizes and entries`() {
		val schema = RoomSchema("com.example.AppDb", 3, "h", "schemas/AppDb/3.json", listOf(mapOf("tableName" to "users")), emptyList())
		val text =
			"\${{ s.version }} \${{ s.className }} \${{ s.entities[0].tableName }} \${{ l.size }} \${{ l.size() }} " +
				"\${{ l.empty }} \${{ n.length }} \${% for e in m %}\${{ e.key }}=\${{ e.getValue() }}\${% endfor %} \${{ project.name }}"
		val variables =
			mapOf("s" to schema, "l" to listOf(1L, 2L), "n" to "abc", "m" to mapOf("a" to 1L), "project" to mapOf("name" to "p"))
		assertThat(render(text, variables)).isEqualTo("3 com.example.AppDb users 2 2 false 3 a=1 p")
	}

	// F09: the last item and its separator count toward the limit too.
	@Test
	fun `join fails when the last item and separator take it one past the limit`() {
		val most = SqlLimits.MAX_STRING_CHARS
		val items = listOf("x".repeat(most - 1), "y")
		assertThat(failure("\${{ (l | join(\"z\")) | length }}", mapOf("l" to items))).contains("join would make")
		assertThat(render("\${{ (l | join(\"\")) | length }}", mapOf("l" to items))).isEqualTo(most.toString())
	}

	// An array is a list too: Pebble's split returns one.
	@Test
	fun `a set of a split into more than the entry limit fails, and a normal split works`() {
		val big = "x".repeat(2 * 1024 * 1024)
		assertThat(failure("\${% set p = s | split('') %}", mapOf("s" to big))).contains("split would make a list of more than 1000000")
		val text = "\${% set p = s | split(',') %}\${{ p | length }}\${{ p | join('-') }}"
		assertThat(render(text, mapOf("s" to "a,b,c"))).isEqualTo("3a-b-c")
	}

	@Test
	fun `split refuses too many pieces before building them, and keeps Pebble's regex and limit behaviour`() {
		val big = "x".repeat(4 * 1024 * 1024)
		// Not stored by set, so only the filter's own check can fail it.
		assertThat(failure("\${{ (s | split('')) | length }}", mapOf("s" to big))).contains("split would make a list of more than 1000000")
		assertThat(failure("\${{ (s | split('x')) | length }}", mapOf("s" to big))).contains("split would make a list of more than 1000000")
		assertThat(failure("\${{ (s | split('x', -1)) | length }}", mapOf("s" to big))).contains("split would make")
		// A limit within the cap is Pebble's own: at most that many pieces.
		assertThat(render("\${{ (s | split('', 3)) | length }}", mapOf("s" to big))).isEqualTo("3")
		assertThat(render("\${{ (s | split('[,;] *')) | join('|') }}", mapOf("s" to "a, b;c,d"))).isEqualTo("a|b|c|d")
		assertThat(render("\${{ (s | split(',')) | join('|') }}", mapOf("s" to "a,b,,"))).isEqualTo("a|b")
		assertThat(render("\${{ (s | split(',', -1)) | length }}", mapOf("s" to "a,b,,"))).isEqualTo("4")
		assertThat(render("\${{ (s | split('')) | join('-') }}", mapOf("s" to "abc"))).isEqualTo("a-b-c")
		assertThat(render("\${{ (s | split(',')) | length }}", mapOf("s" to ""))).isEqualTo("1")
	}

	@Test
	fun `normal concatenation, set, replace and join still work`() {
		assertThat(render("\${% set s = \"a\" ~ \"b\" ~ 1 ~ null %}\${{ s }}")).isEqualTo("ab1")
		assertThat(render("\${{ 1 + 2 }},\${{ \"a\" + \"b\" }}")).isEqualTo("3,ab")
		assertThat(render("\${% set s = \"x\" %}\${% for i in range(1, 20) %}\${% set s = s ~ s %}\${% endfor %}\${{ s | length }}"))
			.isEqualTo("1048576")
		assertThat(render("\${{ \"a-b-c\" | replace({\"-\": \"+\", \"c\": \"dd\"}) }}")).isEqualTo("a+b+dd")
		assertThat(render("\${{ \"abc\" | replace({\"\": \".\"}) }}")).isEqualTo(".a.b.c.")
		assertThat(render("\${{ l | join(\", \") }}|\${{ l | join }}", mapOf("l" to listOf("a", 2L, null)))).isEqualTo("a, 2, null|a2null")
		assertThat(render("\${{ l | join(\";\") }}", mapOf("l" to listOf(listOf(1L, 2L), mapOf("k" to "v"))))).isEqualTo("[1, 2];{k=v}")
	}

	@Test
	fun `a negative number is in parentheses, so a minus before it cannot make a comment`() {
		assertThat(render("1-\${{ x | sql_literal }}", mapOf("x" to -5L))).isEqualTo("1-(-5)")
		assertThat(render("1-\${{ x | sql_literal }}", mapOf("x" to -2.5))).isEqualTo("1-(-2.5)")
		assertThat(render("1-\${{ x | sql_literal }}", mapOf("x" to java.math.BigDecimal("-0.50")))).isEqualTo("1-(-0.50)")
		assertThat(
			render("1-\${{ x | sql_literal }}", mapOf("x" to java.math.BigInteger("-7000000000000000000"))),
		).isEqualTo("1-(-7000000000000000000)")
		assertThat(render("\${{ x | sql_literal }}", mapOf("x" to 5L))).isEqualTo("5")
	}

	@Test
	fun `a function called with a named argument fails the render instead of getting null`() {
		val calls = AtomicInteger()
		val fn =
			SqlTemplateFunction {
				calls.incrementAndGet()
				1L
			}
		val message = failure("\${{ f(a=1) }}", functions = mapOf("f" to fn))
		assertThat(message).contains("f(...) at line 1: named arguments (a) are not supported")
		assertThat(failure("\${{ f(1, b=2) }}", functions = mapOf("f" to fn))).contains("named arguments (b)")
		assertThat(calls.get()).isEqualTo(0)
		assertThat(render("\${{ f(1, 2) }}", functions = mapOf("f" to fn))).isEqualTo("1")
	}

	// F1115: a supplier's value that is itself a supplier would print as the lambda's toString().
	@Test
	fun `a supplier whose value is a supplier fails the render`() {
		val nested = Supplier { Supplier { 1L } }
		assertThat(failure("\${{ v }}", mapOf("v" to nested))).contains("v: a supplier's value cannot be a supplier")
		assertThat(failure("\${{ f() }}", functions = mapOf("f" to SqlTemplateFunction { nested })))
			.contains("f(...): a supplier's value cannot be a supplier")
		// R3: the message names the value's whole path, not only its last key or index.
		assertThat(failure("\${{ m.k }}", mapOf("m" to mapOf("k" to nested)))).contains("m.k: a supplier's value cannot be a supplier")
		assertThat(failure("\${{ l[1] }}", mapOf("l" to listOf(1L, nested)))).contains("l[1]: a supplier's value cannot be a supplier")
		assertThat(failure("\${{ m.l[0].k }}", mapOf("m" to mapOf("l" to listOf(mapOf("k" to nested))))))
			.contains("m.l[0].k: a supplier's value cannot be a supplier")
		assertThat(failure("\${{ f().k }}", functions = mapOf("f" to SqlTemplateFunction { mapOf("k" to nested) })))
			.contains("f(...).k: a supplier's value cannot be a supplier")
	}

	@Test
	fun `a supplier a function returns is read once, alone or inside a list or map`() {
		val calls = AtomicInteger()
		val functions =
			mapOf(
				"one" to SqlTemplateFunction { Supplier { "x" + calls.incrementAndGet() } },
				"many" to SqlTemplateFunction { listOf(Supplier { "a" }, Supplier { "b" }) },
				"keyed" to SqlTemplateFunction { mapOf("k" to Supplier { 7L }) },
			)
		assertThat(render("\${{ one() }}", functions = functions)).isEqualTo("x1")
		assertThat(render("\${% for v in many() %}\${{ v }}\${% endfor %}", functions = functions)).isEqualTo("ab")
		assertThat(render("\${{ keyed().k }}", functions = functions)).isEqualTo("7")
		val bad = mapOf("f" to SqlTemplateFunction { Supplier { Any() } })
		assertThat(failure("\${{ f() }}", functions = bad)).contains("cannot be a template value")
	}

	/** An Iterable that gives its values once, as a stream's iterator does; a second walk finds none. */
	private fun once(vararg values: Any?): Iterable<Any?> {
		val it = values.iterator()
		return Iterable { it }
	}

	@Test
	fun `an Iterable that can be walked once reaches the template whole`() {
		val loop = "\${% for t in ts %}\${{ t }}\${% endfor %}"
		assertThat(render(loop, mapOf("ts" to once("a", "b")))).isEqualTo("ab")
		assertThat(render(loop, mapOf("ts" to Supplier { once("a", "b") }))).isEqualTo("ab")
		assertThat(render("\${% for t in f() %}\${{ t }}\${% endfor %}", functions = mapOf("f" to SqlTemplateFunction { once("a", "b") })))
			.isEqualTo("ab")
		assertThat(render("\${{ m.ts[1] }}", mapOf("m" to mapOf("ts" to once("a", "b"))))).isEqualTo("b")
	}

	@Test(timeout = 20_000)
	fun `a value that holds itself is refused as a bad value`() {
		val m = HashMap<String, Any?>()
		m["self"] = m
		assertThat(assertThrows(IllegalArgumentException::class.java) { render("x", mapOf("m" to m)) }.message).contains("holds itself")
		val l = ArrayList<Any?>()
		l.add(l)
		assertThat(assertThrows(IllegalArgumentException::class.java) { render("x", mapOf("l" to l)) }.message).contains("holds itself")
		// The same list twice, side by side, is not a cycle.
		val shared = listOf(1L)
		assertThat(render("\${{ p[0][0] }}\${{ p[1][0] }}", mapOf("p" to listOf(shared, shared)))).isEqualTo("11")
		assertThat(failure("\${{ f() }}", functions = mapOf("f" to SqlTemplateFunction { m }))).contains("holds itself")
	}

	@Test(timeout = 20_000)
	fun `values nested too deep or too many are refused as bad values`() {
		var deep: Any? = 1L
		repeat(100_000) { deep = listOf(deep) }
		assertThat(assertThrows(IllegalArgumentException::class.java) { render("x", mapOf("d" to deep)) }.message).contains("deep")
		val endless = Iterable { generateSequence(0L) { it + 1 }.iterator() }
		assertThat(assertThrows(IllegalArgumentException::class.java) { render("x", mapOf("e" to endless)) }.message).contains("entries")
	}

	@Test(timeout = 20_000)
	fun `an Iterable that never ends its walk is stopped by the time limit`() {
		val stuck = CountDownLatch(1)
		val waiting = CountDownLatch(1)
		val interrupted = CountDownLatch(1)
		val blocking =
			Iterable {
				object : Iterator<Any?> {
					override fun hasNext(): Boolean {
						waiting.countDown()
						try {
							stuck.await()
						} catch (e: InterruptedException) {
							interrupted.countDown()
							throw e
						}
						return false
					}

					override fun next(): Any? = throw NoSuchElementException()
				}
			}
		try {
			assertThat(failure("x", mapOf("b" to blocking), timeoutMillis = 3_000)).contains("did not finish within 3000 ms")
			// U15: the render thread reaches the walk well within the limit, and the time limit interrupts it there. The limit
			// is 3 s, not less, so that a busy machine still starts the thread before it (F1084).
			assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue()
			assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue()
		} finally {
			stuck.countDown()
		}
	}

	// F1091: an exception whose cause chain loops is reported once, not followed forever.
	@Test(timeout = 20_000)
	fun `an error whose causes loop still fails the render with its message`() {
		val a = IllegalStateException("broken iterator")
		val b = RuntimeException("cause", a)
		a.initCause(b)
		val bad = Iterable<Any?> { throw a }
		assertThat(failure("x", mapOf("b" to bad))).contains("broken iterator")
	}

	// F1092: once the render is stopped, no more of a caller's entries are taken, even from an iterator that ignores it.
	@Test(timeout = 20_000)
	fun `a stopped render copies no more entries`() {
		val pulled = AtomicInteger()
		val endless =
			Iterable {
				object : Iterator<Any?> {
					override fun hasNext() = true

					override fun next(): Any? {
						// The stop arrives during the walk (as the time limit's interrupt would), and is ignored here.
						if (pulled.incrementAndGet() == 1) Thread.currentThread().interrupt()
						return 1L
					}
				}
			}
		assertThrows(SqlTemplateException::class.java) { render("x", mapOf("e" to endless)) }
		assertThat(pulled.get()).isEqualTo(1)
	}

	// F1106: a nested walk that ends as the stop arrives (an iterator that returns false when interrupted, say) leaves the
	// render stopped; the walk around it then calls neither hasNext() nor next() on the caller's map or list again.
	@Test(timeout = 20_000)
	fun `a stopped render calls no more of a caller's iterator`() {
		val stoppingWalk =
			Iterable {
				object : Iterator<Any?> {
					override fun hasNext(): Boolean {
						Thread.currentThread().interrupt()
						return false
					}

					override fun next(): Any? = throw NoSuchElementException()
				}
			}
		val callsAfterStop = AtomicInteger()

		fun <T> recording(inner: Iterator<T>) =
			object : MutableIterator<T> {
				override fun hasNext(): Boolean {
					if (Thread.currentThread().isInterrupted) callsAfterStop.incrementAndGet()
					return inner.hasNext()
				}

				override fun next(): T {
					if (Thread.currentThread().isInterrupted) callsAfterStop.incrementAndGet()
					return inner.next()
				}

				override fun remove() = throw UnsupportedOperationException()
			}
		val list = Iterable { recording(listOf<Any?>(stoppingWalk, 1L).iterator()) }
		val map =
			object : java.util.AbstractMap<String, Any?>() {
				override val entries: MutableSet<MutableMap.MutableEntry<String, Any?>>
					get() =
						object : java.util.AbstractSet<MutableMap.MutableEntry<String, Any?>>() {
							private val source = linkedMapOf<String, Any?>("a" to stoppingWalk, "b" to 1L)

							override val size get() = source.size

							override fun iterator() = recording(source.entries.iterator())
						}
			}
		for (value in listOf<Any>(list, map)) {
			callsAfterStop.set(0)
			assertThrows(SqlTemplateException::class.java) { render("x", mapOf("v" to value)) }
			assertThat(callsAfterStop.get()).isEqualTo(0)
		}
	}

	// F1108: a lazy value a function kept is read only on its render's thread while the render runs; any other read fails
	// and calls no supplier, so a supplier still runs at most once.
	@Test(timeout = 20_000)
	fun `a lazy value a function kept cannot be read from another thread or after its render`() {
		val calls = AtomicInteger()
		val counted = { Supplier { calls.incrementAndGet().toLong() } }
		val variables = mapOf("m" to mapOf("read" to counted(), "unread" to counted()))
		val kept = AtomicReference<Map<*, *>>()
		val offThread = AtomicReference<Throwable>()
		val keep =
			SqlTemplateFunction { args ->
				val m = args[0] as Map<*, *>
				kept.set(m)
				val other = Thread { offThread.set(runCatching { m["unread"] }.exceptionOrNull()) }
				other.start()
				other.join()
				null
			}
		assertThat(render("\${{ m.read }}\${{ keep(m) }}", variables, mapOf("keep" to keep))).isEqualTo("1")
		assertThat(offThread.get()).isInstanceOf(IllegalStateException::class.java)
		for (key in listOf("read", "unread")) {
			assertThrows(IllegalStateException::class.java) { kept.get()[key] }
		}
		assertThat(calls.get()).isEqualTo(1)
	}

	@Test(timeout = 20_000)
	fun `a lazy value a function kept cannot be read once its render timed out`() {
		val calls = AtomicInteger()
		val variables = mapOf("m" to mapOf("s" to Supplier { calls.incrementAndGet().toLong() }))
		val kept = AtomicReference<Map<*, *>>()
		val entered = CountDownLatch(1)
		val release = CountDownLatch(1)
		val readAfterEnd = AtomicReference<Throwable>()
		val done = CountDownLatch(1)
		val keep =
			SqlTemplateFunction { args ->
				val m = args[0] as Map<*, *>
				kept.set(m)
				entered.countDown()
				// Ignores the time limit's interrupt, then reads the value on the render's thread after the render ended.
				while (true) {
					try {
						release.await()
						break
					} catch (e: InterruptedException) {
						continue
					}
				}
				readAfterEnd.set(runCatching { m["s"] }.exceptionOrNull())
				done.countDown()
				null
			}
		try {
			assertThat(failure("\${{ keep(m) }}", variables, mapOf("keep" to keep), timeoutMillis = 3_000))
				.contains("did not finish within 3000 ms")
			assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue()
			assertThrows(IllegalStateException::class.java) { kept.get()["s"] }
		} finally {
			release.countDown()
		}
		assertThat(done.await(10, TimeUnit.SECONDS)).isTrue()
		assertThat(readAfterEnd.get()).isInstanceOf(IllegalStateException::class.java)
		assertThat(calls.get()).isEqualTo(0)
	}

	// R2: the stop is checked before next() and before an entry's value too, not only before hasNext().
	@Test(timeout = 20_000)
	fun `a stopped render calls neither next nor an entry's value after the stop`() {
		val calledAfterStop = AtomicInteger()
		val stopsInHasNext =
			Iterable {
				object : Iterator<Any?> {
					override fun hasNext(): Boolean {
						Thread.currentThread().interrupt()
						return true
					}

					override fun next(): Any? {
						calledAfterStop.incrementAndGet()
						return 1L
					}
				}
			}
		val stopsInKey =
			object : java.util.AbstractMap<String, Any?>() {
				override val entries: MutableSet<MutableMap.MutableEntry<String, Any?>>
					get() =
						mutableSetOf(
							object : MutableMap.MutableEntry<String, Any?> {
								override val key: String
									get() {
										Thread.currentThread().interrupt()
										return "k"
									}
								override val value: Any?
									get() {
										calledAfterStop.incrementAndGet()
										return 1L
									}

								override fun setValue(newValue: Any?): Any? = throw UnsupportedOperationException()
							},
						)
			}
		for (value in listOf<Any>(stopsInHasNext, stopsInKey)) {
			assertThrows(SqlTemplateException::class.java) { render("x", mapOf("v" to value)) }
		}
		assertThat(calledAfterStop.get()).isEqualTo(0)
	}

	// R1: the render ends before its thread is interrupted, so a function that catches the time limit's interrupt cannot
	// read a value it was given. Deterministic with the fix (Thread.interrupt happens-before the interrupt is seen).
	@Test(timeout = 20_000)
	fun `a function that catches the time limit's interrupt cannot read its arguments' lazy values`() {
		val calls = AtomicInteger()
		val variables = mapOf("m" to mapOf("s" to Supplier { calls.incrementAndGet().toLong() }))
		val readAfterInterrupt = AtomicReference<Throwable>()
		val done = CountDownLatch(1)
		val keep =
			SqlTemplateFunction { args ->
				val m = args[0] as Map<*, *>
				try {
					Thread.sleep(60_000)
				} catch (e: InterruptedException) {
					readAfterInterrupt.set(runCatching { m["s"] }.exceptionOrNull())
					done.countDown()
				}
				null
			}
		assertThat(failure("\${{ keep(m) }}", variables, mapOf("keep" to keep), timeoutMillis = 3_000))
			.contains("did not finish within 3000 ms")
		assertThat(done.await(10, TimeUnit.SECONDS)).isTrue()
		assertThat(readAfterInterrupt.get()).isInstanceOf(IllegalStateException::class.java)
		assertThat(calls.get()).isEqualTo(0)
	}

	// U10: once the render is stopped, a lazy value not read yet is not read (its supplier is not called).
	@Test
	fun `a stopped render calls no more suppliers`() {
		val calls = AtomicInteger()
		val stop =
			SqlTemplateFunction {
				Thread.currentThread().interrupt()
				null
			}
		failure(
			"\${{ stop() }}\${{ s }}",
			mapOf("s" to Supplier { calls.incrementAndGet().toLong() }),
			mapOf("stop" to stop),
		)
		assertThat(calls.get()).isEqualTo(0)
	}

	// T29: SQLite reads an integer literal past 64 bits as a REAL, so it would come back rounded.
	@Test
	fun `sql_literal refuses an integer past SQLite's 64-bit range`() {
		val top = BigInteger.valueOf(Long.MAX_VALUE)
		val bottom = BigInteger.valueOf(Long.MIN_VALUE)
		assertThat(render("\${{ a | sql_literal }} \${{ b | sql_literal }}", mapOf("a" to top, "b" to bottom)))
			.isEqualTo("9223372036854775807 (-9223372036854775808)")
		assertThat(failure("\${{ x | sql_literal }}", mapOf("x" to top + BigInteger.ONE))).contains("64-bit")
		assertThat(failure("\${{ x | sql_literal }}", mapOf("x" to bottom - BigInteger.ONE))).contains("64-bit")
		// A whole BigDecimal (scale 0) is written as bare digits too; one with a fraction or an exponent reads as a REAL.
		assertThat(failure("\${{ x | sql_literal }}", mapOf("x" to BigDecimal("70000000000000000000")))).contains("64-bit")
		assertThat(failure("\${{ x | sql_literal }}", mapOf("x" to BigDecimal("-9223372036854775809")))).contains("64-bit")
		val fine = mapOf("a" to BigDecimal("-9223372036854775808"), "b" to BigDecimal("7E+19"), "c" to BigDecimal("70000000000000000000.5"))
		assertThat(render("\${{ a | sql_literal }} \${{ b | sql_literal }} \${{ c | sql_literal }}", fine))
			.isEqualTo("(-9223372036854775808) 7E+19 70000000000000000000.5")
	}

	// T31: Pebble's set writes to the scope that holds the name, which for a caller's variable is the variables' map.
	@Test
	fun `set replaces a caller's variable without reading its old value`() {
		val calls = AtomicInteger()
		val text = "\${% set x = 2 %}\${{ x }} \${% set m = 'new' %}\${{ m }}"
		assertThat(render(text, mapOf("x" to Supplier { calls.incrementAndGet() }, "m" to mapOf("k" to 1L)))).isEqualTo("2 new")
		assertThat(calls.get()).isEqualTo(0)
	}

	/** Tries to change [value] through Java's List or Map interface, as a Java function would. */
	private fun change(value: Any?): String =
		try {
			when (value) {
				is List<*> -> MutableList::class.java.getMethod("add", Any::class.java).invoke(value, 3L)
				is Map<*, *> -> MutableMap::class.java.getMethod("put", Any::class.java, Any::class.java).invoke(value, "b", 2L)
				else -> error("not a list or map: $value")
			}
			"changed"
		} catch (e: InvocationTargetException) {
			if (e.cause !is UnsupportedOperationException) throw e
			"read-only"
		}

	// T30: what a function gets is read-only, the lists and maps the template built too.
	@Test
	fun `a list or map the template built reaches a function read-only`() {
		val tried = ArrayList<String>()
		val fn =
			SqlTemplateFunction { args ->
				for (arg in args) tried += change(arg)
				tried += change((args[2] as List<*>)[0])
				null
			}
		render("\${{ f([1, 2], {'a': 1}, [[1]], m) }}", mapOf("m" to mapOf("k" to 1L)), mapOf("f" to fn))
		assertThat(tried).containsExactly("read-only", "read-only", "read-only", "read-only", "read-only").inOrder()
	}

	// F1116: a map or list the template built is read under the same rule as a caller's lazy values: only during the render,
	// on its thread. Its size, keys and a key it does not hold still answer.
	@Test(timeout = 20_000)
	fun `a list or map the template built cannot be read after its render or from another thread`() {
		val kept = AtomicReference<List<Any?>>()
		val fromOtherThread = AtomicReference<Throwable>()
		val fn =
			SqlTemplateFunction { args ->
				kept.set(args)
				val other = Thread { fromOtherThread.set(runCatching { (args[0] as Map<*, *>)["id"] }.exceptionOrNull()) }
				other.start()
				other.join()
				// On the render's thread while it runs, the values read as usual.
				"${(args[0] as Map<*, *>)["id"]} ${(args[1] as List<*>)[0]} ${(args[2] as List<*>)[0]}"
			}
		assertThat(render("\${{ f({'id': 7}, [8], [[9]]) }}", functions = mapOf("f" to fn))).isEqualTo("7 8 [9]")
		assertThat(fromOtherThread.get()).isInstanceOf(IllegalStateException::class.java)
		val map = kept.get()[0] as Map<*, *>
		val list = kept.get()[1] as List<*>
		val nested = kept.get()[2] as List<*>
		assertThrows(IllegalStateException::class.java) { map["id"] }
		assertThrows(IllegalStateException::class.java) { map.entries.single().value }
		assertThrows(IllegalStateException::class.java) { list[0] }
		assertThrows(IllegalStateException::class.java) { nested[0] }
		assertThat(map.size).isEqualTo(1)
		assertThat(map.keys).containsExactly("id")
		assertThat(map.containsKey("id")).isTrue()
		assertThat(map["absent"]).isNull()
		assertThat(list.size).isEqualTo(1)
	}

	// F1113: catching the time limit's interrupt clears the flag, but the render has ended, so the result the function then
	// returns is not walked (an endless one would be copied up to the entry limit otherwise).
	@Test(timeout = 20_000)
	fun `a function that swallows the time limit's interrupt gets none of its result copied`() {
		val pulled = AtomicInteger()
		val renderThread = AtomicReference<Thread>()
		val entered = CountDownLatch(1)
		val endless =
			Iterable {
				object : Iterator<Any?> {
					override fun hasNext() = true

					override fun next(): Any? {
						pulled.incrementAndGet()
						return 1L
					}
				}
			}
		val swallow =
			SqlTemplateFunction {
				renderThread.set(Thread.currentThread())
				entered.countDown()
				try {
					Thread.sleep(60_000)
				} catch (e: InterruptedException) {
					// Swallowed: the interrupt flag is clear again.
				}
				endless
			}
		assertThat(failure("\${{ f() }}", functions = mapOf("f" to swallow), timeoutMillis = 3_000))
			.contains("did not finish within 3000 ms")
		assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue()
		renderThread.get().join(10_000)
		assertThat(renderThread.get().isAlive).isFalse()
		assertThat(pulled.get()).isEqualTo(0)
	}

	// F1121: after the render ends, the copy does not even ask the caller's map for its entries or a list for an iterator.
	@Test
	fun `a function that swallows the time limit's interrupt has no iterator of its result asked for`() {
		val asked = AtomicInteger()
		val map =
			object : AbstractMap<String, Any?>() {
				override val entries: Set<Map.Entry<String, Any?>>
					get() {
						asked.incrementAndGet()
						return emptySet()
					}
			}
		val list =
			Iterable<Any?> {
				asked.incrementAndGet()
				emptyList<Any?>().iterator()
			}
		for ((name, result) in listOf("map" to map, "list" to list)) {
			val renderThread = AtomicReference<Thread>()
			val entered = CountDownLatch(1)
			val swallow =
				SqlTemplateFunction {
					renderThread.set(Thread.currentThread())
					entered.countDown()
					try {
						Thread.sleep(60_000)
					} catch (e: InterruptedException) {
						// Swallowed: the interrupt flag is clear again.
					}
					result
				}
			assertThat(failure("\${{ f() }}", functions = mapOf("f" to swallow), timeoutMillis = 3_000))
				.contains("did not finish within 3000 ms")
			assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue()
			renderThread.get().join(10_000)
			assertThat(renderThread.get().isAlive).isFalse()
			assertWithMessage(name).that(asked.get()).isEqualTo(0)
		}
	}

	// T28: a map entry the template or a function sees keeps Map.Entry's contract, and is read only when asked.
	@Test
	fun `a caller's map has entries that compare by key and value`() {
		val calls = AtomicInteger()
		var same = false
		var hashes = false
		val fn =
			SqlTemplateFunction { args ->
				val m = args[0] as Map<*, *>
				val entries = m.entries
				// Building the entry set reads nothing.
				check(calls.get() == 0)
				same = entries.contains(java.util.AbstractMap.SimpleImmutableEntry("a", 1L))
				hashes = m.hashCode() == mapOf("a" to 1L, "s" to 7L).hashCode()
				null
			}
		render("\${{ f(m) }}", mapOf("m" to mapOf("a" to 1L, "s" to Supplier { calls.incrementAndGet().toLong() + 6 })), mapOf("f" to fn))
		assertThat(same).isTrue()
		assertThat(hashes).isTrue()
	}

	// T24: a replace with many pairs checks for a stopped render between them.
	@Test
	fun `replace stops at an interrupt`() {
		val pairs = (0 until 1000).associate { "k$it" to "v" }
		Thread.currentThread().interrupt()
		try {
			assertThrows(RenderStopped::class.java) { BoundedReplaceFilter.apply("k1 k2", mapOf("replace_pairs" to pairs), null, null, 1) }
		} finally {
			Thread.interrupted()
		}
	}
}
