package org.appdevforall.codeonthego.shortcuts

/** The built-in key bindings, as the lowest [KeymapLayer]. */
object DefaultKeymap {
	/** Name of the layer [layer] returns. */
	const val LAYER_NAME = "defaults"

	/** Returns the built-in bindings from every [ShortcutGroupProvider] group. */
	fun layer(): KeymapLayer =
		KeymapLayer(
			LAYER_NAME,
			ShortcutGroupProvider().all().flatMap { it.shortcuts() }.map { KeymapEntry.Add(it) },
		)
}
