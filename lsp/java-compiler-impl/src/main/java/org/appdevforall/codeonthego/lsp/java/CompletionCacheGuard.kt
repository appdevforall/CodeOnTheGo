/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.appdevforall.codeonthego.lsp.java

import org.appdevforall.codeonthego.lsp.internal.model.CachedCompletion
import java.util.concurrent.atomic.AtomicLong

/**
 * A completion cache guarded by a generation counter, so a reset that happens while a completion
 * is in flight cannot be clobbered by that completion's own (now-stale) result.
 *
 * [reset] bumps the generation before clearing the cache. [store] only takes effect if the
 * generation captured by [currentGeneration] at the start of that completion is still current;
 * [reset] and [store] are mutually exclusive, so there is no window in which a [store] can read
 * the pre-reset generation and still land after [reset] has cleared the cache.
 */
internal class CompletionCacheGuard {
	private val generation = AtomicLong(0)
	private val lock = Any()

	@Volatile
	var cachedCompletion: CachedCompletion = CachedCompletion.EMPTY
		private set

	/** The generation to capture at the start of a completion, for a later [store] call. */
	fun currentGeneration(): Long = generation.get()

	/** Caches [candidate], unless a [reset] has run since [capturedGeneration] was captured. */
	fun store(
		candidate: CachedCompletion,
		capturedGeneration: Long,
	) {
		synchronized(lock) {
			if (generation.get() == capturedGeneration) {
				cachedCompletion = candidate
			}
		}
	}

	/** Bumps the generation and drops the cache, so no in-flight [store] can land after this. */
	fun reset() {
		synchronized(lock) {
			generation.incrementAndGet()
			cachedCompletion = CachedCompletion.EMPTY
		}
	}
}
