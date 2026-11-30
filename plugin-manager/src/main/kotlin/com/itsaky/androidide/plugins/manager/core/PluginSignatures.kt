package com.itsaky.androidide.plugins.manager.core

/** How an incoming plugin file's signature compares with the installed copy's. */
internal enum class SignatureComparison(
	/** Whether the incoming file may replace the installed one. */
	val allowsReplace: Boolean,
) {
	SAME(true),

	/** Neither file is signed: a locally built plugin over a locally built copy (ADFA-7217). */
	BOTH_UNSIGNED(true),

	/** One file is signed and the other is not, so they can't be shown to come from the same author. */
	ONE_UNSIGNED(false),

	DIFFERENT(false),
}

/** Compares two hashes from `PluginLoader.getSignatureHash`, which is null for an unsigned file (or one whose signature it can't read). */
internal fun compareSignatures(
	incoming: ByteArray?,
	existing: ByteArray?,
): SignatureComparison =
	when {
		incoming == null && existing == null -> SignatureComparison.BOTH_UNSIGNED
		incoming == null || existing == null -> SignatureComparison.ONE_UNSIGNED
		incoming.contentEquals(existing) -> SignatureComparison.SAME
		else -> SignatureComparison.DIFFERENT
	}
