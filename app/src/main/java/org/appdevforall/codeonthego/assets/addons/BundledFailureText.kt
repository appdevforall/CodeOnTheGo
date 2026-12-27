package org.appdevforall.codeonthego.assets.addons

/** How many failures the error bar lists before it counts the rest. */
internal const val MAX_LISTED_FAILURES = 3

/** The most characters of one failure's line in the error bar, a safety cap; reasons are shorter. */
internal const val MAX_FAILURE_LINE_LENGTH = 300

private val WHITESPACE = Regex("""\s+""")

/**
 * [lines], one per failure, as the error bar lists them: the first [MAX_LISTED_FAILURES], each put on
 * one line with a class loader's path list dropped and cut to [MAX_FAILURE_LINE_LENGTH] characters,
 * then [more] with the count of the rest. The bar does not scroll, so with no bound a few class loader
 * messages, which list every path searched, make it taller than the screen at 2x font scale and push
 * its Dismiss button off it. The path list comes after the class name, so dropping it keeps the name.
 */
fun boundedFailureList(
	lines: List<String>,
	more: (Int) -> String,
): String {
	val shown =
		lines.take(MAX_LISTED_FAILURES).map { line ->
			val flat =
				line
					.replace(WHITESPACE, " ")
					.substringBefore(" on path:")
					.substringBefore("DexPathList")
					.trim()
			if (flat.length <= MAX_FAILURE_LINE_LENGTH) {
				flat
			} else {
				var end = MAX_FAILURE_LINE_LENGTH - 3
				// Don't split a surrogate pair.
				if (Character.isHighSurrogate(flat[end - 1])) end--
				flat.take(end) + "..."
			}
		}
	val rest = lines.size - shown.size
	return (if (rest > 0) shown + more(rest) else shown).joinToString("\n")
}
