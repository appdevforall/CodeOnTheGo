package org.appdevforall.codeonthego.plugins.manager.services

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.plugins.PluginPermission
import org.appdevforall.codeonthego.plugins.services.KeymapBinding
import org.appdevforall.codeonthego.plugins.services.KeymapTarget
import org.appdevforall.codeonthego.plugins.services.KeymapUserEntry
import org.appdevforall.codeonthego.plugins.services.KeymapWriteResult
import org.appdevforall.codeonthego.plugins.services.UserKeymap
import org.junit.Assert.assertThrows
import org.junit.Test

class IdeKeymapServiceImplTest {
	private class RecordingSource : KeymapSource {
		var written: List<KeymapUserEntry>? = null

		override fun bindableTargets() = listOf(KeymapTarget("t", "T", KeymapTarget.Kind.ACTION, emptyList()))

		override fun defaultBindings() = listOf(KeymapBinding("ctrl+s", "t"))

		override fun userKeymap() = UserKeymap(emptyList(), emptyList())

		override fun writeUserEntries(entries: List<KeymapUserEntry>): KeymapWriteResult {
			written = entries
			return KeymapWriteResult(true, emptyList())
		}
	}

	private val source = RecordingSource()
	private val entries = listOf(KeymapUserEntry.Add(KeymapBinding("ctrl+e", "t")))

	private fun service(
		permissions: Set<PluginPermission>,
		source: KeymapSource? = this.source,
		mainThread: Boolean = false,
	) = IdeKeymapServiceImpl("test.plugin", permissions, { source }, { mainThread })

	@Test
	fun readsNeedNoPermission() {
		val service = service(emptySet())

		assertThat(service.getBindableTargets().single().id).isEqualTo("t")
		assertThat(service.getDefaultBindings().single().key).isEqualTo("ctrl+s")
		assertThat(service.getUserKeymap().entries).isEmpty()
	}

	@Test
	fun writeWithoutPermissionIsRefusedBeforeReachingTheSource() {
		val error = assertThrows(SecurityException::class.java) { service(emptySet()).writeUserEntries(entries) }

		assertThat(error).hasMessageThat().contains("KEYMAP_WRITE")
		assertThat(source.written).isNull()
	}

	@Test
	fun otherPermissionsDoNotGrantWrite() {
		val service = service(setOf(PluginPermission.IDE_ENVIRONMENT_WRITE, PluginPermission.IDE_SETTINGS))

		assertThrows(SecurityException::class.java) { service.writeUserEntries(entries) }
	}

	@Test
	fun writeWithPermissionReachesTheSource() {
		val result = service(setOf(PluginPermission.KEYMAP_WRITE)).writeUserEntries(entries)

		assertThat(result.saved).isTrue()
		assertThat(source.written).isEqualTo(entries)
	}

	@Test
	fun permissionsAreCopiedWhenTheServiceIsBuilt() {
		val granted = mutableSetOf<PluginPermission>()
		val service = IdeKeymapServiceImpl("test.plugin", granted, { source }, { false })

		granted += PluginPermission.KEYMAP_WRITE

		assertThrows(SecurityException::class.java) { service.writeUserEntries(entries) }
	}

	@Test
	fun mainThreadCallsFail() {
		val service = service(setOf(PluginPermission.KEYMAP_WRITE), mainThread = true)

		assertThrows(IllegalStateException::class.java) { service.getUserKeymap() }
		assertThrows(IllegalStateException::class.java) { service.writeUserEntries(entries) }
		assertThat(source.written).isNull()
	}

	@Test
	fun missingSourceFailsInsteadOfReportingAnEmptyKeymap() {
		val error = assertThrows(IllegalStateException::class.java) { service(emptySet(), source = null).getDefaultBindings() }

		assertThat(error).hasMessageThat().contains("unavailable")
	}
}
