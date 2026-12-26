package org.appdevforall.codeonthego.shortcuts

/** One instruction in a [KeymapLayer]. */
sealed interface KeymapEntry {
	/** Adds [binding] to the keymap. */
	data class Add(
		val binding: Keybinding,
	) : KeymapEntry

	/**
	 * Removes bindings of [target] on [sequence] that come from lower layers.
	 *
	 * @property contexts The contexts to strip from the matching bindings, or null for every context.
	 */
	data class Remove(
		val sequence: KeySequence,
		val target: String,
		val contexts: Set<ShortcutContext>?,
	) : KeymapEntry
}

/** A named, ordered list of [KeymapEntry]s, such as the defaults or the user's overrides. */
data class KeymapLayer(
	val name: String,
	val entries: List<KeymapEntry>,
)

/** The bindings of all layers after removals, ready to be ranked for a key press. */
class Keymap private constructor(
	private val bindings: List<PlacedKeybinding>,
) {
	private class PlacedKeybinding(
		val layerIndex: Int,
		val entryIndex: Int,
		val binding: Keybinding,
	)

	/**
	 * Returns the bindings that match [stroke], best match first.
	 *
	 * Only single-stroke sequences are matched. Bindings rank by layer (later first), then by the
	 * most specific active context they cover, then by entry order (later first).
	 */
	fun candidates(
		stroke: Keystroke,
		activeContexts: Set<ShortcutContext>,
		inTextInput: Boolean,
	): List<Keybinding> =
		bindings
			.filter { it.matches(stroke, activeContexts, inTextInput) }
			.sortedWith(
				compareByDescending<PlacedKeybinding> { it.layerIndex }
					.thenByDescending { it.bestContextPriority(activeContexts) }
					.thenByDescending { it.entryIndex },
			).map { it.binding }

	private fun PlacedKeybinding.matches(
		stroke: Keystroke,
		activeContexts: Set<ShortcutContext>,
		inTextInput: Boolean,
	): Boolean {
		val strokes = binding.sequence.strokes
		return strokes.size == 1 &&
			strokes[0] == stroke &&
			binding.contexts.any { it in activeContexts } &&
			(!inTextInput || binding.firesInTextInput)
	}

	private fun PlacedKeybinding.bestContextPriority(activeContexts: Set<ShortcutContext>): Int =
		binding.contexts.filter { it in activeContexts }.maxOf { it.priority() }

	private fun ShortcutContext.priority(): Int =
		when (this) {
			ShortcutContext.APP_GLOBAL -> 0
			ShortcutContext.MAIN -> 1
			ShortcutContext.EDITOR -> 2
			ShortcutContext.MODAL -> 3
		}

	companion object {
		/**
		 * Merges [layers], lowest first, into one keymap.
		 *
		 * A [KeymapEntry.Remove] affects only bindings added in layers below its own. A binding
		 * left with no contexts after a removal disappears.
		 */
		fun compose(layers: List<KeymapLayer>): Keymap {
			val placed =
				layers.flatMapIndexed { layerIndex, layer ->
					layer.entries.mapIndexedNotNull { entryIndex, entry ->
						(entry as? KeymapEntry.Add)?.let { PlacedKeybinding(layerIndex, entryIndex, it.binding) }
					}
				}
			val surviving =
				layers.foldIndexed(placed) { removerIndex, remaining, layer ->
					layer.entries
						.filterIsInstance<KeymapEntry.Remove>()
						.fold(remaining) { acc, remove -> applyRemoval(acc, removerIndex, remove) }
				}
			return Keymap(surviving)
		}

		private fun applyRemoval(
			bindings: List<PlacedKeybinding>,
			removerLayerIndex: Int,
			remove: KeymapEntry.Remove,
		): List<PlacedKeybinding> =
			bindings.mapNotNull { placed ->
				val binding = placed.binding
				val affected =
					placed.layerIndex < removerLayerIndex &&
						binding.sequence == remove.sequence &&
						binding.target == remove.target
				if (!affected) return@mapNotNull placed
				val remaining = if (remove.contexts == null) emptySet() else binding.contexts - remove.contexts
				if (remaining == binding.contexts) {
					placed
				} else if (remaining.isEmpty()) {
					null
				} else {
					PlacedKeybinding(placed.layerIndex, placed.entryIndex, binding.copy(contexts = remaining))
				}
			}
	}
}
