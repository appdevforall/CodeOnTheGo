package org.appdevforall.codeonthego.lsp.kotlin.utils.refactor

/**
 * Kotlin's hard keywords -- the ones that are never valid identifiers. Soft and modifier keywords
 * (`by`, `data`, `it`, ...) are legal names and are deliberately absent.
 */
internal val HARD_KEYWORDS =
	setOf(
		"as",
		"break",
		"class",
		"continue",
		"do",
		"else",
		"false",
		"for",
		"fun",
		"if",
		"in",
		"interface",
		"is",
		"null",
		"object",
		"package",
		"return",
		"super",
		"this",
		"throw",
		"true",
		"try",
		"typealias",
		"typeof",
		"val",
		"var",
		"when",
		"while",
	)
