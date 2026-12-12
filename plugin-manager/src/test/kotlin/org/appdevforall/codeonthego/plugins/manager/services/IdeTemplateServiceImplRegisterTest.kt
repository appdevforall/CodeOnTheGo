package org.appdevforall.codeonthego.plugins.manager.services

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.appdevforall.codeonthego.plugins.PluginPermission
import org.appdevforall.codeonthego.utils.Environment
import org.junit.After
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Plugins register their templates on every activation (ADFA-7287). Registering an unchanged
 * template must leave the registered copy alone and report no change.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IdeTemplateServiceImplRegisterTest {
	private val previous = Environment.TEMPLATES_DIR
	private lateinit var templates: File
	private lateinit var pluginDir: File
	private var reloads = 0

	@Before
	fun pointTemplatesAtATempFolder() {
		val files = RuntimeEnvironment.getApplication().filesDir
		templates = File(files, "templates").apply { mkdirs() }
		pluginDir = File(files, "plugin").apply { mkdirs() }
		Environment.TEMPLATES_DIR = templates
	}

	@After
	fun restoreTemplatesFolder() {
		Environment.TEMPLATES_DIR = previous
	}

	@Test
	fun registeringAnUnchangedTemplateLeavesTheCopyAlone() {
		val cgt = File(pluginDir, "Starter.cgt").apply { writeText("v1") }
		val service = service()
		assertThat(service.registerTemplate(cgt)).isTrue()
		val copy = File(templates, "plugin_com.example.my_Starter.cgt")
		val old = 1_000_000_000_000L
		assertThat(copy.setLastModified(old)).isTrue()

		assertThat(service.registerTemplate(cgt)).isTrue()

		assertWithMessage("the identical copy was written again").that(copy.lastModified()).isEqualTo(old)
		assertWithMessage("change reports").that(reloads).isEqualTo(1)
	}

	@Test
	fun registeringAChangedTemplateReplacesTheCopy() {
		val cgt = File(pluginDir, "Starter.cgt").apply { writeText("v1") }
		val service = service()
		service.registerTemplate(cgt)

		cgt.writeText("v2")
		assertThat(service.registerTemplate(cgt)).isTrue()

		assertThat(File(templates, "plugin_com.example.my_Starter.cgt").readText()).isEqualTo("v2")
		assertWithMessage("change reports").that(reloads).isEqualTo(2)
	}

	@Test
	fun registeringATemplateChangedOnlyInItsLastByteReplacesTheCopy() {
		// Longer than one comparison chunk, so the difference is in a later chunk.
		val bytes = ByteArray(20_000) { it.toByte() }
		val cgt = File(pluginDir, "Starter.cgt").apply { writeBytes(bytes) }
		val service = service()
		service.registerTemplate(cgt)

		bytes[bytes.lastIndex] = (bytes.last() + 1).toByte()
		cgt.writeBytes(bytes)
		assertThat(service.registerTemplate(cgt)).isTrue()

		assertThat(File(templates, "plugin_com.example.my_Starter.cgt").readBytes()).isEqualTo(bytes)
	}

	@Test
	fun registeringOverAnUnreadableCopyReplacesIt() {
		val cgt = File(pluginDir, "Starter.cgt").apply { writeText("v1") }
		val service = service()
		service.registerTemplate(cgt)
		val copy = File(templates, "plugin_com.example.my_Starter.cgt")
		assertThat(copy.setReadable(false)).isTrue()
		assumeFalse("root can read any file", copy.canRead())

		cgt.writeText("v2")
		assertThat(service.registerTemplate(cgt)).isTrue()

		assertThat(copy.readText()).isEqualTo("v2")
	}

	@Test
	fun registeringADeletedCopyAgainRestoresIt() {
		val cgt = File(pluginDir, "Starter.cgt").apply { writeText("v1") }
		val service = service()
		service.registerTemplate(cgt)
		service.cleanupAllTemplates()

		assertThat(service.registerTemplate(cgt)).isTrue()

		assertThat(File(templates, "plugin_com.example.my_Starter.cgt").readText()).isEqualTo("v1")
	}

	private fun service() =
		IdeTemplateServiceImpl(
			"com.example.my",
			setOf(PluginPermission.FILESYSTEM_WRITE),
			{ reloads++ },
			{ listOf("com.example.my") },
		)
}
