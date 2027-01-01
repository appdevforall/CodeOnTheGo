package org.appdevforall.sqlitedebugger

import com.google.common.truth.Truth.assertThat
import org.appdevforall.sqlitedebugger.engine.Breakpoint
import org.appdevforall.sqlitedebugger.engine.JavaScriptCondition
import org.appdevforall.sqlitedebugger.engine.StatementExpression
import org.appdevforall.sqlitedebugger.engine.TableCondition
import org.appdevforall.sqlitedebugger.engine.TableVerb
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class BreakpointFileTest {
	@get:Rule
	val folder = TemporaryFolder()

	private val path by lazy { File(folder.root, BreakpointFile.NAME) }
	private val file by lazy { BreakpointFile(path) }

	private fun regex(text: String) = Regex(text, RegexOption.IGNORE_CASE)

	/** Two Regex of the same pattern are not equal. */
	private fun parts(b: Breakpoint) =
		listOf(
			b.id,
			b.sqlPattern?.pattern,
			b.sqlPattern?.options,
			b.table?.name?.pattern,
			b.table?.verbs,
			b.table?.column?.pattern,
			b.autoResumeMs,
			b.includeLibraryDatabases,
			b.recordIfWriteLocked,
			b.slowerThanMs,
			b.onlyIfFailed,
			b.rows,
			b.atCommit,
			b.expression?.text,
			b.javaScript?.text,
			b.conditionLimitMs,
			b.expression?.sql,
			b.expression?.values,
			b.enabled,
			b.offReason,
			b.restored,
		)

	@Test
	fun everyPartOfABreakpointComesBack() {
		val all =
			listOf(
				Breakpoint(2, regex("\\blimit [12]\"\u00e9"), null, null, false),
				Breakpoint(5, null, TableCondition(regex("user.*"), setOf(TableVerb.READ), regex("e?mail")), 30_000, true, enabled = false),
				Breakpoint(
					7,
					regex("a"),
					TableCondition(null, setOf(TableVerb.DROP, TableVerb.ALTER)),
					null,
					false,
					recordIfWriteLocked = true,
				),
				Breakpoint(8, null, null, null, false, slowerThanMs = 10_000),
				Breakpoint(9, null, null, null, false, onlyIfFailed = true),
				Breakpoint(10, null, null, null, false, rows = 0L..0L),
				Breakpoint(11, null, null, null, false, rows = 1_000..Long.MAX_VALUE),
				Breakpoint(12, regex("a"), null, null, false, atCommit = true),
				Breakpoint(14, null, null, null, false, javaScript = JavaScriptCondition("args[0] > \"\u00e9\" // x")),
				Breakpoint(16, null, null, null, false, javaScript = JavaScriptCondition("1"), conditionLimitMs = 0),
				Breakpoint(
					15,
					null,
					null,
					null,
					false,
					enabled = false,
					offReason = "too slow",
					javaScript = JavaScriptCondition("1"),
					conditionLimitMs = 70,
				),
				Breakpoint(13, null, null, null, false, expression = StatementExpression.parse(":a > ?2 -- \"\u00e9\"")),
			)
		file.save(all)

		assertThat(BreakpointFile(path).load().map(::parts)).isEqualTo(all.map(::parts))
	}

	@Test
	fun oneThatIsOffForThisProcessIsSavedAsOn() {
		file.save(listOf(Breakpoint(1, regex("a"), null, null, false, offReason = "gone", restored = true)))

		assertThat(file.load().single().active).isTrue()
	}

	@Test
	fun withoutABreakpointThereIsNoFile() {
		assertThat(file.load()).isEmpty()
		file.save(listOf(Breakpoint(1, regex("a"), null, null, false)))
		file.save(emptyList())

		assertThat(folder.root.list()).isEmpty()
		assertThat(file.load()).isEmpty()
	}

	@Test
	fun aFileThatCannotBeReadIsMovedAside() {
		val good = """{"id":1,"sql_pattern":"a","enabled":true}"""
		for (text in listOf(
			"{",
			"""{"version":2,"breakpoints":[$good]}""",
			"""{"version":1,"breakpoints":[$good,{"id":2,"sql_pattern":"(","enabled":true}]}""",
		)) {
			path.writeText(text)
			assertThat(file.load()).isEmpty()
			assertThat(path.exists()).isFalse()
			assertThat(File(path.path + ".bad").readText()).isEqualTo(text)
		}
	}

	@Test
	fun aFileThatCannotBeWrittenThrows() {
		val missing = BreakpointFile(File(folder.newFile(), "x.json"))

		assertThrows(IOException::class.java) { missing.save(listOf(Breakpoint(1, regex("a"), null, null, false))) }
	}
}
