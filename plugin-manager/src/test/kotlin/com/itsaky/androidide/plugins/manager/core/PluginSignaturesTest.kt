package com.itsaky.androidide.plugins.manager.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * A plugin file may replace the installed copy only when both come from the same signer. A
 * locally built plugin is unsigned, and was refused over its own unsigned copy (ADFA-7217).
 */
class PluginSignaturesTest {
	private val signerA = byteArrayOf(1, 2, 3)
	private val signerB = byteArrayOf(4, 5, 6)

	@Test
	fun anUnsignedFileMayReplaceAnUnsignedCopy() {
		assertThat(compareSignatures(null, null)).isEqualTo(SignatureComparison.BOTH_UNSIGNED)
		assertThat(compareSignatures(null, null).allowsReplace).isTrue()
	}

	@Test
	fun anUnsignedFileMayNotReplaceASignedCopy() {
		assertThat(compareSignatures(null, signerA)).isEqualTo(SignatureComparison.ONE_UNSIGNED)
		assertThat(compareSignatures(null, signerA).allowsReplace).isFalse()
	}

	@Test
	fun aSignedFileMayNotReplaceAnUnsignedCopy() {
		assertThat(compareSignatures(signerA, null)).isEqualTo(SignatureComparison.ONE_UNSIGNED)
		assertThat(compareSignatures(signerA, null).allowsReplace).isFalse()
	}

	@Test
	fun aFileFromAnotherSignerMayNotReplaceTheCopy() {
		assertThat(compareSignatures(signerA, signerB)).isEqualTo(SignatureComparison.DIFFERENT)
		assertThat(compareSignatures(signerA, signerB).allowsReplace).isFalse()
	}

	@Test
	fun aFileFromTheSameSignerMayReplaceTheCopy() {
		// Equal content in distinct arrays: the hashes are compared by content, not identity.
		assertThat(compareSignatures(signerA, signerA.copyOf())).isEqualTo(SignatureComparison.SAME)
		assertThat(compareSignatures(signerA, signerA.copyOf()).allowsReplace).isTrue()
	}
}
