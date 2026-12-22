package org.appdevforall.codeonthego.lsp.kotlin.utils

import org.appdevforall.codeonthego.lsp.models.TextEdit

/** The distinct null-safety rewrites offered for one unsafe `receiver.selector` access. */
enum class NullSafetyKind {
	/** `receiver.selector` -> `receiver!!.selector` (assert the receiver is non-null). */
	ASSERT_NON_NULL,

	/** `receiver.selector` -> `receiver?.selector` (skip the call when the receiver is null). */
	SAFE_CALL,

	/** `receiver.selector` -> `(receiver ?: TODO()).selector` (fall back to a default receiver). */
	ELVIS,
}

data class NullSafetyVariant(
	val kind: NullSafetyKind,
	val edits: List<TextEdit>,
)
