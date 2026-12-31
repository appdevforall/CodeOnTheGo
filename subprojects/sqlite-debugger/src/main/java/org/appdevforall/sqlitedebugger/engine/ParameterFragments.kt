package org.appdevforall.sqlitedebugger.engine

import java.util.Locale

/**
 * The piece of SQL around a bound parameter, such as `LIMIT ?` or `lower(bar) = ?` (ADFA-7872): what tells the user what a
 * parameter is for when it goes with no column. It reads only the text, so it needs no database.
 */
internal object ParameterFragments {
	/** The most characters shown on either side of the parameter; a longer piece is cut there, with `...`. */
	private const val MAX_SIDE = 60

	/** The most tokens looked at on either side, as an IN list can have thousands of parameters. */
	private const val MAX_STEPS = 100

	/** Each ends the piece it stands beside. */
	private val CLAUSES =
		(
			"SELECT DISTINCT ALL FROM WHERE GROUP ORDER BY HAVING LIMIT OFFSET VALUES SET ON USING JOIN LEFT RIGHT FULL INNER CROSS " +
				"NATURAL UNION INTERSECT EXCEPT RETURNING AND OR WHEN THEN ELSE WINDOW INTO DO WITH"
		).split(" ").toSet()

	/** These say what the parameter is, so they are part of its piece. */
	private val SHOWN = setOf("LIMIT", "OFFSET", "BY")

	private class Token(
		val start: Int,
		val end: Int,
		/** A keyword or a name in upper case; one character for an operator; empty for a literal or a quoted name. */
		val text: String,
		/** Of a parameter, its number from 1; else 0. */
		val parameter: Int = 0,
	) {
		/** Of a bracket, or the CASE and END that work as one: the other one, or -1. */
		var match = -1

		/** The bracket it is in, or -1. */
		var parent = -1

		/** The AND of a BETWEEN, which does not separate two conditions. */
		var ofBetween = false
	}

	/** The pieces for those [parameters] (numbers from 1) that [sql], one statement, has. */
	fun of(
		sql: String,
		parameters: Set<Int>,
	): Map<Int, String> {
		if (parameters.isEmpty()) return emptyMap()
		val tokens = tokens(sql)
		nest(tokens)
		val pieces = HashMap<Int, String>()
		tokens.forEachIndexed { i, token ->
			// One used twice is shown where it is first used.
			if (token.parameter in parameters && token.parameter !in pieces) pieces[token.parameter] = piece(sql, tokens, i)
		}
		return pieces
	}

	/** Where [sql] has parameters, in order, named and numbered ones alike. */
	fun places(sql: String): List<IntRange> =
		tokens(sql).filter { sql[it.start] in "?:@$#" && it.text.isEmpty() }.map { it.start until it.end }

	/** The keywords and unquoted names in [sql], in upper case, with each operator's characters one by one. */
	fun words(sql: String): Set<String> = tokens(sql).mapTo(HashSet()) { it.text }

	private fun piece(
		sql: String,
		tokens: List<Token>,
		at: Int,
	): String {
		var first = at
		var last = at
		while (true) {
			val before = walk(tokens, first, -1)
			val after = walk(tokens, last, 1)
			first = before.last
			last = after.last
			val bracket = tokens[first].parent
			if (before.atClause || after.atClause || bracket < 0 || tokens[bracket].match < 0) break
			if (tokens[bracket].text != "(" || holdsRow(tokens, bracket) || tokens[bracket + 1].text in CLAUSES) break
			first = bracket
			last = tokens[bracket].match
		}
		// Only the parameter: where it stands in its list or clause says more.
		if (first == last) {
			first = clauseStart(tokens, at)
			val bracket = tokens[at].parent
			if (bracket >= first && tokens[bracket].match > 0) last = tokens[bracket].match
		}
		return text(sql, tokens, first, at, last)
	}

	private class Walk(
		/** The last token of the piece in this direction. */
		val last: Int,
		/** Whether a word such as WHERE or AND ended it, or the walk got too long: then the piece is whole. */
		val atClause: Boolean,
	)

	/** Goes from token [from] in direction [step] to the end of the expression it is part of, inside the same brackets. */
	private fun walk(
		tokens: List<Token>,
		from: Int,
		step: Int,
	): Walk {
		var last = from
		repeat(MAX_STEPS) {
			val i = last + step
			val token = tokens.getOrNull(i) ?: return Walk(last, atClause = false)
			val opens = token.match >= 0 && (token.match > i) == (step > 0)
			when {
				opens -> last = token.match
				token.match >= 0 || token.text == "," || token.text == ";" -> return Walk(last, atClause = false)
				token.text in CLAUSES && !token.ofBetween -> return Walk(if (step < 0 && token.text in SHOWN) i else last, atClause = true)
				else -> last = i
			}
		}
		return Walk(last, atClause = true)
	}

	/** Where the list or clause that token [at] stands in begins. */
	private fun clauseStart(
		tokens: List<Token>,
		at: Int,
	): Int {
		var i = at - 1
		repeat(MAX_STEPS) {
			val token = tokens.getOrNull(i) ?: return i + 1
			when {
				token.match > i -> return if (tokens.getOrNull(i - 1)?.text == "VALUES") i - 1 else i
				token.match >= 0 -> i = token.match - 1
				token.text in CLAUSES -> return i
				else -> i--
			}
		}
		return i + 1
	}

	/** Whether the bracket holds a row of a VALUES. */
	private fun holdsRow(
		tokens: List<Token>,
		bracket: Int,
	): Boolean {
		var i = bracket
		// Past the rows before it
		repeat(MAX_STEPS) {
			if (tokens.getOrNull(i - 1)?.text != "," || tokens.getOrNull(i - 2)?.text != ")") {
				return tokens.getOrNull(i - 1)?.text == "VALUES"
			}
			i = tokens[i - 2].match.also { if (it < 0) return false }
		}
		// Only a VALUES has so many brackets in a row
		return true
	}

	/** Tokens [first] to [last], with one space where the statement has any space or a comment. */
	private fun text(
		sql: String,
		tokens: List<Token>,
		first: Int,
		at: Int,
		last: Int,
	): String {
		var from = at
		var length = 0
		while (from > first && length < MAX_SIDE) {
			from--
			length += tokens[from].end - tokens[from].start + 1
		}
		var to = at
		length = 0
		while (to < last && length < MAX_SIDE) {
			to++
			length += tokens[to].end - tokens[to].start + 1
		}
		// Among several question marks, only a number says which one is meant.
		val numbered = (from..to).any { it != at && sql.startsWith("?", tokens[it].start) }
		val out = StringBuilder()
		if (from > first) out.append("...")
		for (i in from..to) {
			val token = tokens[i]
			if (i > from && token.start > tokens[i - 1].end) out.append(' ')
			val source = sql.substring(token.start, token.end)
			when {
				i == at && numbered && source == "?" -> out.append('?').append(token.parameter)
				source.length > MAX_SIDE -> out.append(source, 0, MAX_SIDE).append("...")
				else -> out.append(source)
			}
		}
		if (to < last) out.append("...")
		return out.toString()
	}

	/** Sets [Token.match], [Token.parent] and [Token.ofBetween]. */
	private fun nest(tokens: List<Token>) {
		val open = ArrayDeque<Int>()
		// How many BETWEENs still wait for their AND, for each bracket in [open] and first for none.
		val betweens = ArrayDeque(listOf(0))
		tokens.forEachIndexed { i, token ->
			val opener = open.lastOrNull()
			val closes =
				(token.text == ")" && opener != null && tokens[opener].text == "(") ||
					(token.text == "END" && opener != null && tokens[opener].text == "CASE")
			if (closes) {
				token.match = opener!!
				tokens[opener].match = i
				open.removeLast()
				betweens.removeLast()
			}
			token.parent = open.lastOrNull() ?: -1
			when (token.text) {
				"(", "CASE" -> {
					open.addLast(i)
					betweens.addLast(0)
				}

				"BETWEEN" -> {
					betweens.addLast(betweens.removeLast() + 1)
				}

				"AND" -> {
					if (betweens.last() > 0) {
						token.ofBetween = true
						betweens.addLast(betweens.removeLast() - 1)
					}
				}
			}
		}
	}

	/** As SQLite splits a statement (`sqlite3GetToken`), but with each character of an operator by itself. */
	private fun tokens(sql: String): List<Token> {
		val tokens = mutableListOf<Token>()
		val names = HashMap<String, Int>()
		var parameters = 0
		var i = 0
		while (i < sql.length) {
			val start = i
			val c = sql[i]
			when {
				c.isWhitespace() -> {
					i++
				}

				sql.startsWith("--", i) -> {
					i = sql.indexOf('\n', i).let { if (it < 0) sql.length else it }
				}

				sql.startsWith("/*", i) -> {
					i = sql.indexOf("*/", i + 2).let { if (it < 0) sql.length else it + 2 }
				}

				c == '\'' || c == '"' || c == '`' || c == '[' -> {
					i = quotedEnd(sql, i)
					tokens += Token(start, i, "")
				}

				c == '?' -> {
					i++
					while (i < sql.length && sql[i] in '0'..'9') i++
					val number = if (i == start + 1) parameters + 1 else sql.substring(start + 1, i).toIntOrNull() ?: 0
					parameters = maxOf(parameters, number)
					tokens += Token(start, i, "", number)
				}

				(c == ':' || c == '@' || c == '$' || c == '#') && i + 1 < sql.length && isNamePart(sql[i + 1]) -> {
					i = parameterEnd(sql, i + 1)
					val number = names.getOrPut(sql.substring(start, i)) { ++parameters }
					tokens += Token(start, i, "", number)
				}

				isNamePart(c) -> {
					while (i < sql.length && (isNamePart(sql[i]) || (sql[i] == '.' && c in '0'..'9'))) i++
					tokens += Token(start, i, sql.substring(start, i).uppercase(Locale.ROOT))
				}

				else -> {
					i++
					tokens += Token(start, i, c.toString())
				}
			}
		}
		return tokens
	}

	/** The end of a parameter's name, which can go on as in Tcl: `$a::b(1)`. */
	private fun parameterEnd(
		sql: String,
		from: Int,
	): Int {
		var i = from
		while (i < sql.length) {
			when {
				isNamePart(sql[i]) -> {
					i++
				}

				sql.startsWith("::", i) -> {
					i += 2
				}

				sql[i] == '(' -> {
					while (i < sql.length && sql[i] != ')' && !sql[i].isWhitespace()) i++
					return if (i < sql.length && sql[i] == ')') i + 1 else i
				}

				else -> {
					return i
				}
			}
		}
		return i
	}

	private fun isNamePart(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '$' || c >= '\u0080'

	private fun quotedEnd(
		sql: String,
		start: Int,
	): Int {
		val quote = if (sql[start] == '[') ']' else sql[start]
		var i = start + 1
		while (i < sql.length) {
			if (sql[i++] != quote) continue
			// Two of them stand for one, except in [].
			if (quote == ']' || i == sql.length || sql[i] != quote) return i
			i++
		}
		return i
	}
}
