package org.appdevforall.codeonthego.shortcuts

import android.view.KeyEvent
import com.google.common.truth.Truth.assertThat
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class KeymapStoreTest {
	@get:Rule
	val folder = TemporaryFolder()

	private lateinit var userFile: File

	private val none = KeyModifiers(ctrl = false, shift = false, alt = false, meta = false)
	private val ctrlOnly = KeyModifiers(ctrl = true, shift = false, alt = false, meta = false)
	private val saveStroke = Keystroke(KeyEvent.KEYCODE_S, ctrlOnly)
	private val eStroke = Keystroke(KeyEvent.KEYCODE_E, ctrlOnly)
	private val contexts = setOf(ShortcutContext.APP_GLOBAL)

	private val defaults =
		KeymapLayer(
			"defaults",
			listOf(
				KeymapEntry.Add(
					Keybinding(KeySequence(listOf(saveStroke)), "default.save", emptyMap(), contexts, true),
				),
			),
		)

	@Before
	fun setUp() {
		userFile = File(folder.root, "keybindings.json")
	}

	private fun newStore() = KeymapStore({ userFile }, defaults, KeymapFileParser { null })

	private fun writeFile(
		content: String,
		modified: Long,
	) {
		userFile.writeText(content)
		userFile.setLastModified(modified)
	}

	private fun targetsFor(
		store: KeymapStore,
		stroke: Keystroke,
	) = store.keymap.candidates(stroke, contexts, false).map { it.target }

	private fun bindingFile(
		key: String,
		command: String,
	) = """{"version":1,"bindings":[{"key":"$key","command":"$command"}]}"""

	@Test
	fun absentFileMeansDefaultsOnly() {
		val store = newStore()

		val report = store.reloadIfChanged()

		assertThat(report!!.problems).isEmpty()
		assertThat(targetsFor(store, saveStroke)).containsExactly("default.save")
	}

	@Test
	fun unknownHomeDefersLoading() {
		val store = KeymapStore({ null }, defaults, KeymapFileParser { null })

		assertThat(store.reloadIfChanged()).isNull()
		assertThat(targetsFor(store, saveStroke)).containsExactly("default.save")
	}

	@Test
	fun loadsOnceHomeBecomesKnown() {
		writeFile(bindingFile("ctrl+s", "user.save"), 1_000L)
		var file: File? = null
		val store = KeymapStore({ file }, defaults, KeymapFileParser { null })
		store.reloadIfChanged()

		file = userFile
		val report = store.reloadIfChanged()

		assertThat(report).isNotNull()
		assertThat(targetsFor(store, saveStroke)).containsExactly("user.save", "default.save").inOrder()
	}

	@Test
	fun userBindingOverridesDefault() {
		writeFile(bindingFile("ctrl+s", "user.save"), 1_000L)
		val store = newStore()

		store.reloadIfChanged()

		assertThat(targetsFor(store, saveStroke)).containsExactly("user.save", "default.save").inOrder()
	}

	@Test
	fun malformedFileKeepsDefaults() {
		writeFile("{", 1_000L)
		val store = newStore()

		val report = store.reloadIfChanged()

		assertThat(report!!.problems).hasSize(1)
		assertThat(targetsFor(store, saveStroke)).containsExactly("default.save")
	}

	@Test
	fun unchangedFileIsNotReloaded() {
		writeFile(bindingFile("ctrl+e", "user.e"), 1_000L)
		val store = newStore()
		store.reloadIfChanged()

		assertThat(store.reloadIfChanged()).isNull()
	}

	@Test
	fun changedFileIsReloaded() {
		writeFile(bindingFile("ctrl+e", "user.e"), 1_000L)
		val store = newStore()
		store.reloadIfChanged()

		writeFile(bindingFile("ctrl+e", "user.other"), 2_000L)
		val report = store.reloadIfChanged()

		assertThat(report).isNotNull()
		assertThat(targetsFor(store, eStroke)).containsExactly("user.other")
	}

	// Requirement: an edit is picked up even when it keeps the file's modified time and length.
	@Test
	fun sameTimeAndLengthEditIsReloaded() {
		writeFile(bindingFile("ctrl+e", "user.a"), 1_000L)
		val store = newStore()
		store.reloadIfChanged()

		writeFile(bindingFile("ctrl+e", "user.b"), 1_000L)
		val report = store.reloadIfChanged()

		assertThat(report).isNotNull()
		assertThat(targetsFor(store, eStroke)).containsExactly("user.b")
	}

	// Requirement: a failed read is not remembered as a load, so the next reload tries again.
	@Test
	fun failedReadIsRetried() {
		writeFile(bindingFile("ctrl+e", "user.e"), 1_000L)
		val store = newStore()
		check(userFile.setReadable(false)) { "cannot make the keymap file unreadable" }
		val failed = store.reloadIfChanged()
		check(userFile.setReadable(true))

		val retried = store.reloadIfChanged()

		assertThat(failed!!.problems).isNotEmpty()
		assertThat(retried).isNotNull()
		assertThat(targetsFor(store, eStroke)).containsExactly("user.e")
	}

	@Test
	fun fileDeletedRevertsToDefaults() {
		writeFile(bindingFile("ctrl+s", "user.save"), 1_000L)
		val store = newStore()
		store.reloadIfChanged()

		userFile.delete()
		val report = store.reloadIfChanged()

		assertThat(report!!.problems).isEmpty()
		assertThat(targetsFor(store, saveStroke)).containsExactly("default.save")
	}
}
