package org.appdevforall.codeonthego.editor.utils

import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.text.ContentLockAccessor

private const val FNV_OFFSET_BASIS = -3750763034362895579L
private const val FNV_PRIME = 1099511628211L

/** Identifies the text a [Content] held at one moment, without keeping a copy of it. */
class ContentSnapshot internal constructor(
	internal val version: Long,
	private val length: Int,
	private val hash: Long,
) {
	/** The length is compared before the hash, which has to read the whole text. */
	internal fun matches(content: Content): Boolean = content.length == length && content.contentHash() == hash
}

/** Reads the whole text, so call it off the main thread when the text can be large. */
fun Content.snapshot(): ContentSnapshot {
	ContentLockAccessor.lock(this, false)
	try {
		return ContentSnapshot(documentVersion, length, contentHash())
	} finally {
		ContentLockAccessor.unlock(this, false)
	}
}

/** 64-bit FNV-1a. By line, because [Content.get] looks up the line for every character. */
private fun Content.contentHash(): Long {
	var hash = FNV_OFFSET_BASIS
	for (index in 0 until lineCount) {
		val line = getLine(index)
		val chars = line.backingCharArray
		for (i in 0 until line.length) hash = (hash xor chars[i].code.toLong()) * FNV_PRIME
		for (char in line.lineSeparator.chars) hash = (hash xor char.code.toLong()) * FNV_PRIME
	}
	return hash
}
