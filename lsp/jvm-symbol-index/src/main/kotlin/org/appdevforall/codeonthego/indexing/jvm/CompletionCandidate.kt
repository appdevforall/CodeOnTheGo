package org.appdevforall.codeonthego.indexing.jvm

/**
 * How unimported-symbol completion may offer a symbol by its bare name, stored with each row so its
 * queries read only candidates (ADFA-7439).
 *
 * The kind sets are part of the stored format: changing either needs a
 * [FORMAT_VERSION][JvmSymbolIndex.FORMAT_VERSION] bump, so every index is rebuilt with the new flags.
 */
enum class CompletionCandidate {
	/** A kind offered wherever it is declared: a classifier or an extension. */
	ANYWHERE,

	/** A function or property, offered only when declared at the top level. */
	TOP_LEVEL,
	;

	companion object {
		/**
		 * Kinds offered wherever they are declared. A file facade is not a classifier, and Kotlin cannot
		 * name one. A companion object is reached through its class, so offering every `Companion` by that
		 * bare name only adds noise.
		 */
		val ANYWHERE_KINDS: Set<JvmSymbolKind> =
			(JvmSymbolKind.CLASSIFIER_KINDS - JvmSymbolKind.COMPANION_OBJECT) +
				JvmSymbolKind.EXTENSION_FUNCTION +
				JvmSymbolKind.EXTENSION_PROPERTY

		/**
		 * Kinds offered only at the top level. A member is reached through its receiver, never imported by
		 * name. Constructors and Java fields are always members, so they are not here at all.
		 */
		val TOP_LEVEL_KINDS: Set<JvmSymbolKind> = setOf(JvmSymbolKind.FUNCTION, JvmSymbolKind.PROPERTY)

		/** How [symbol] may be offered, or null when completion never offers it by its bare name. */
		fun of(symbol: JvmSymbol): CompletionCandidate? =
			when {
				symbol.kind in ANYWHERE_KINDS -> ANYWHERE
				symbol.kind in TOP_LEVEL_KINDS && symbol.isTopLevel -> TOP_LEVEL
				else -> null
			}
	}
}
