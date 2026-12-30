package org.appdevforall.codeonthego.launchershortcuts

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The opaque recent-project shortcut ids (ADFA-3010, ADFA-7375 D3). */
class ShortcutIdsTest {
	@get:Rule
	val tmp = TemporaryFolder()

	private fun keyFile() = File(tmp.root, ShortcutIds.KEY_FILE_NAME)

	private val location = "/storage/emulated/0/CodeOnTheGoProjects/MySecretApp"

	@Test
	fun `an id is the prefix and 16 hex characters, with no trace of the path`() {
		val id = ShortcutIds(keyFile()).idOf(location)

		assertThat(id).matches("quote:[0-9a-f]{16}")
		assertThat(id).doesNotContain("MySecretApp")
		assertThat(id).doesNotContain("CodeOnTheGoProjects")
	}

	@Test
	fun `the key is made once, saved, and gives the same ids after a restart`() {
		val first = ShortcutIds(keyFile()).idOf(location)

		assertThat(keyFile().length()).isEqualTo(32L)
		assertThat(ShortcutIds(keyFile()).idOf(location)).isEqualTo(first)
	}

	@Test
	fun `different paths get different ids`() {
		val ids = ShortcutIds(keyFile())

		assertThat(ids.idOf("/p/a")).isNotEqualTo(ids.idOf("/p/b"))
	}

	@Test
	fun `another install's key gives other ids, so an id cannot be looked up from the path alone`() {
		val here = ShortcutIds(keyFile()).idOf(location)
		val elsewhere = ShortcutIds(File(tmp.newFolder("other"), ShortcutIds.KEY_FILE_NAME)).idOf(location)

		assertThat(elsewhere).isNotEqualTo(here)
	}

	@Test
	fun `a deleted key is replaced and the ids change`() {
		val before = ShortcutIds(keyFile()).idOf(location)
		keyFile().delete()

		val after = ShortcutIds(keyFile()).idOf(location)

		assertThat(after).isNotEqualTo(before)
		assertThat(keyFile().length()).isEqualTo(32L)
	}

	@Test
	fun `a short key file is replaced rather than used`() {
		keyFile().writeBytes(ByteArray(5))

		ShortcutIds(keyFile()).idOf(location)

		assertThat(keyFile().length()).isEqualTo(32L)
		assertThat(tmp.root.list()!!.toList()).containsExactly(ShortcutIds.KEY_FILE_NAME)
	}

	@Test
	fun `a known key gives the HMAC-SHA256 of the path, first 8 bytes in lowercase hex`() {
		// Computed independently: hmac.new(bytes(range(32)), b"/p/a", hashlib.sha256).hexdigest()[:16]
		keyFile().writeBytes(ByteArray(32) { it.toByte() })

		assertThat(ShortcutIds(keyFile()).idOf("/p/a")).isEqualTo("quote:4ece4d01d7a1c3ac")
	}
}
