package org.appdevforall.codeonthego.shortcuts

import android.view.KeyEvent

/** The modifier keys held during a key press. */
data class KeyModifiers(
	val ctrl: Boolean,
	val shift: Boolean,
	val alt: Boolean,
	val meta: Boolean,
) {
	companion object {
		/** No modifier held. */
		val NONE = KeyModifiers(ctrl = false, shift = false, alt = false, meta = false)

		/**
		 * Decodes a [KeyEvent] meta state.
		 *
		 * Uses bit masks rather than `KeyEvent` methods so it also runs in plain JVM tests,
		 * where the android.jar methods are stubs.
		 */
		fun fromMetaState(metaState: Int) =
			KeyModifiers(
				ctrl = metaState and KeyEvent.META_CTRL_ON != 0,
				shift = metaState and KeyEvent.META_SHIFT_ON != 0,
				// Android sets META_ALT_ON for AltGr too, which types characters on many layouts.
				alt = metaState and KeyEvent.META_ALT_LEFT_ON != 0,
				meta = metaState and KeyEvent.META_META_ON != 0,
			)
	}
}

/** A single key press: a key code together with the modifiers held. */
data class Keystroke(
	val keyCode: Int,
	val modifiers: KeyModifiers,
) {
	companion object {
		/** Builds the keystroke that [event] represents. */
		fun from(event: KeyEvent) = Keystroke(event.keyCode, KeyModifiers.fromMetaState(event.metaState))
	}
}

/** An ordered, non-empty series of [Keystroke]s that triggers a binding. */
data class KeySequence(
	val strokes: List<Keystroke>,
) {
	init {
		require(strokes.isNotEmpty()) { "A key sequence needs at least one keystroke" }
	}
}
