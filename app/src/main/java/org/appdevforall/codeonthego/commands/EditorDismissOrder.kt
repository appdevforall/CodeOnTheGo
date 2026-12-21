package org.appdevforall.codeonthego.commands

/**
 * The editor screen's [Dismissible]s in the order Esc closes them, innermost first.
 *
 * The start drawer covers the editor, so while it is open its entries come before the
 * editor's; otherwise Esc would close a find bar hidden behind the drawer.
 *
 * @property editorEntries Things inside the editor, such as popups and the find bar.
 * @property drawerEntries Things in the start drawer, ending with the drawer itself.
 * @property screenEntries Things outside both, such as the bottom panel; always last.
 */
internal class EditorDismissOrder(
	private val editorEntries: List<Dismissible>,
	private val drawerEntries: List<Dismissible>,
	private val screenEntries: List<Dismissible>,
) {
	/** Returns the order to use while the start drawer is open. */
	fun whileDrawerOpen(): List<Dismissible> = drawerEntries + editorEntries + screenEntries

	/** Returns the order to use while the start drawer is closed. */
	fun whileDrawerClosed(): List<Dismissible> = editorEntries + drawerEntries + screenEntries
}
