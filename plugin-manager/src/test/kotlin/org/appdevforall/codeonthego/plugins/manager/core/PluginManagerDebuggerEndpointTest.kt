package org.appdevforall.codeonthego.plugins.manager.core

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.plugins.IPlugin
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.PluginLogger
import org.appdevforall.codeonthego.plugins.ServiceRegistry
import org.appdevforall.codeonthego.plugins.manager.services.DebuggerEndpointSource
import org.appdevforall.codeonthego.plugins.manager.services.IdeEditorServiceImpl
import org.appdevforall.codeonthego.plugins.services.DebuggerEndpoint
import org.appdevforall.codeonthego.plugins.services.DebuggerEndpointService
import org.appdevforall.codeonthego.plugins.services.IdeTerminalService
import org.appdevforall.codeonthego.plugins.services.SqlTemplateService
import org.appdevforall.codeonthego.preferences.internal.GeneralPreferences
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.utils.Environment
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/**
 * The [DebuggerEndpointService] a plugin gets when [PluginManager] loads it, through the registration
 * the app runs (createPluginContextWithResources). BaseApplication backs GeneralPreferences, which
 * remembers the last opened project.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = BaseApplication::class)
class PluginManagerDebuggerEndpointTest {
	private lateinit var project: File
	private val endpoint = DebuggerEndpoint("com.example.demo", 4321, "tok", 99L)
	private val asked = CopyOnWriteArrayList<String>()

	/** The app's source, which setUp installs. */
	private val source =
		object : DebuggerEndpointSource {
			override fun endpointsFor(projectLocation: String): List<DebuggerEndpoint> {
				asked += projectLocation
				return if (projectLocation == project.canonicalPath) listOf(endpoint) else emptyList()
			}

			override fun letGoOfApps() {
				letGo += 1
				onLetGo()
			}
		}
	private var letGo = 0
	private var onLetGo: () -> Unit = {}

	private val templatesDir = Environment.TEMPLATES_DIR

	@Before
	fun setUp() {
		project = Files.createTempDirectory("proj").toFile()
		// Disabling and unloading clean up the plugin's templates there.
		Environment.TEMPLATES_DIR = File(RuntimeEnvironment.getApplication().filesDir, "templates").apply { mkdirs() }
		pluginManager().installDebuggerEndpointSource(source)
	}

	@After
	fun tearDown() {
		QuietLogger.failOn = null
		forgetPluginManager()
		Environment.TEMPLATES_DIR = templatesDir
		ProjectManagerImpl.getInstance().projectPath = ""
		GeneralPreferences.lastOpenedProject = GeneralPreferences.NO_OPENED_PROJECT
		project.deleteRecursively()
	}

	@Test
	fun `the endpoints of the project open in the editor are returned`() {
		val service = load("reader", "debugger.endpoints")
		openInEditor(project)

		assertThat(offMainThread { service.getEndpoints() }).containsExactly(endpoint)
	}

	@Test
	fun `a closed project's endpoints are not returned, though it is still the last opened project`() {
		val service = load("reader", "debugger.endpoints")
		openInEditor(project)
		pluginManager().setEditorProvider(null)

		assertThat(offMainThread { service.getEndpoints() }).isEmpty()
		assertThat(asked).isEmpty()
	}

	@Test
	fun `closing the project lets go of the apps, once no call can find it any more`() {
		val service = load("reader", "debugger.endpoints")
		openInEditor(project)
		assertThat(letGo).isEqualTo(0)
		var found: List<DebuggerEndpoint>? = null
		onLetGo = {
			onLetGo = {}
			found = offMainThread { service.getEndpoints() }
		}

		pluginManager().setEditorProvider(null)

		assertThat(letGo).isAtLeast(1)
		assertThat(found).isEmpty()
	}

	@Test
	fun `disabling or unloading a plugin lets go of the apps, and not for a plugin without the permission`() {
		load("reader", "debugger.endpoints")
		load("other", "filesystem.read")
		openInEditor(project)

		assertThat(pluginManager().disablePlugin("other")).isTrue()
		assertThat(pluginManager().unloadPlugin("other")).isTrue()
		assertThat(letGo).isEqualTo(0)

		assertThat(pluginManager().disablePlugin("reader")).isTrue()
		assertThat(letGo).isEqualTo(1)

		assertThat(pluginManager().enablePlugin("reader")).isTrue()
		assertThat(pluginManager().unloadPlugin("reader")).isTrue()
		assertThat(letGo).isEqualTo(2)
	}

	@Test
	fun `each loaded plugin gets a service bound to its own permissions and the project now open`() {
		val reader = load("reader", "debugger.endpoints")
		val other = load("other", "filesystem.read,network.access")
		val elsewhere = Files.createTempDirectory("other").toFile()
		try {
			openInEditor(project)

			assertThat(offMainThread { reader.getEndpoints() }).containsExactly(endpoint)
			assertThrows(SecurityException::class.java) { offMainThread { other.getEndpoints() } }

			openInEditor(elsewhere)

			assertThat(offMainThread { reader.getEndpoints() }).isEmpty()
			assertThat(asked).containsExactly(project.canonicalPath, elsewhere.canonicalPath).inOrder()
		} finally {
			elsewhere.deleteRecursively()
		}
	}

	@Test
	fun `a disabled plugin's service refuses until the plugin is enabled again`() {
		val service = load("reader", "debugger.endpoints")
		openInEditor(project)

		assertThat(pluginManager().disablePlugin("reader")).isTrue()

		assertThrows(CancellationException::class.java) { offMainThread { service.getEndpoints() } }

		assertThat(pluginManager().enablePlugin("reader")).isTrue()

		assertThat(offMainThread { service.getEndpoints() }).containsExactly(endpoint)
	}

	@Test
	fun `a plugin with the permission gets a SqlTemplateService for the project now open, and one without is refused`() {
		File(project, "sqlite").mkdirs()
		File(project, "sqlite/t.sql.peb").writeText("SELECT \${{ project.name }}")
		load("reader", "debugger.endpoints")
		load("other", "filesystem.read")
		openInEditor(project)

		val reader = sqlTemplateService("reader")
		assertThat(offMainThread { reader.listTemplates() }).containsExactly("sqlite/t.sql.peb")
		assertThat(offMainThread { reader.render("sqlite/t.sql.peb", emptyMap<String, Any>(), emptyMap(), 5_000) })
			.isEqualTo("SELECT ${project.canonicalFile.name}")
		assertThrows(SecurityException::class.java) { offMainThread { sqlTemplateService("other").listTemplates() } }
	}

	@Test
	fun `a SqlTemplateService refuses while its plugin is disabled or unloaded, and works again once enabled`() {
		File(project, "t.sql.peb").writeText("SELECT 1")
		load("reader", "debugger.endpoints")
		openInEditor(project)
		val service = sqlTemplateService("reader")

		assertThat(pluginManager().disablePlugin("reader")).isTrue()
		assertThrows(CancellationException::class.java) { offMainThread { service.listTemplates() } }
		assertThrows(CancellationException::class.java) { offMainThread { service.getRoomSchemas() } }
		assertThrows(CancellationException::class.java) {
			offMainThread { service.render("t.sql.peb", emptyMap<String, Any>(), emptyMap(), 5_000) }
		}

		assertThat(pluginManager().enablePlugin("reader")).isTrue()
		assertThat(offMainThread { service.listTemplates() }).containsExactly("t.sql.peb")

		assertThat(pluginManager().unloadPlugin("reader")).isTrue()
		assertThrows(CancellationException::class.java) { offMainThread { service.listTemplates() } }
	}

	@Test
	fun `a plugin loaded while disabled gets a SqlTemplateService that refuses`() {
		load("reader", "debugger.endpoints")
		assertThat(pluginManager().disablePlugin("reader")).isTrue()
		assertThat(pluginManager().unloadPlugin("reader")).isTrue()
		openInEditor(project)

		load("reader", "debugger.endpoints")

		assertThat(pluginManager().getLoadedPlugin("reader")).isNull()
		assertThrows(CancellationException::class.java) { offMainThread { sqlTemplateService("reader").listTemplates() } }
	}

	@Test
	fun `a disable whose deactivate throws leaves the plugin enabled and its service open`() {
		val service = load("reader", "debugger.endpoints", FailingDeactivatePlugin::class.java)
		openInEditor(project)

		assertThat(pluginManager().disablePlugin("reader")).isFalse()

		assertThat(pluginManager().getLoadedPlugin("reader")).isNotNull()
		assertThat(offMainThread { service.getEndpoints() }).containsExactly(endpoint)
	}

	@Test
	fun `a plugin force-disabled after crashing gets nothing, even when its deactivate throws`() {
		val service = load("reader", "debugger.endpoints", FailingDeactivatePlugin::class.java)
		openInEditor(project)

		pluginManager().forceDisablePlugin("reader")

		assertThrows(CancellationException::class.java) { offMainThread { service.getEndpoints() } }
		assertThat(asked).isEmpty()
	}

	@Test
	fun `a plugin disabled after crashing gets nothing`() {
		val service = load("reader", "debugger.endpoints")
		openInEditor(project)

		pluginManager().forceDisablePlugin("reader")

		assertThrows(CancellationException::class.java) { offMainThread { service.getEndpoints() } }
		assertThat(asked).isEmpty()
	}

	@Test
	fun `an unloaded plugin's service refuses`() {
		val service = load("reader", "debugger.endpoints")
		openInEditor(project)

		assertThat(pluginManager().unloadPlugin("reader")).isTrue()

		assertThrows(CancellationException::class.java) { offMainThread { service.getEndpoints() } }
		assertThat(asked).isEmpty()
	}

	@Test
	fun `a plugin loaded while disabled gets a service that refuses`() {
		load("reader", "debugger.endpoints")
		assertThat(pluginManager().disablePlugin("reader")).isTrue()
		assertThat(pluginManager().unloadPlugin("reader")).isTrue()
		openInEditor(project)

		val reloaded = load("reader", "debugger.endpoints")

		assertThat(pluginManager().getLoadedPlugin("reader")).isNull()
		assertThrows(CancellationException::class.java) { offMainThread { reloaded.getEndpoints() } }
	}

	@Test
	fun `a plugin saved as disabled cannot read endpoints from its own initialize`() {
		load("reader", "debugger.endpoints")
		assertThat(pluginManager().disablePlugin("reader")).isTrue()
		assertThat(pluginManager().unloadPlugin("reader")).isTrue()
		openInEditor(project)
		ReadingInInitializePlugin.outcome = null

		load("reader", "debugger.endpoints", ReadingInInitializePlugin::class.java)

		assertThat(ReadingInInitializePlugin.outcome!!.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
		assertThat(asked).isEmpty()
	}

	@Test
	fun `an enabled plugin can read endpoints from its own initialize`() {
		openInEditor(project)
		ReadingInInitializePlugin.outcome = null

		load("reader", "debugger.endpoints", ReadingInInitializePlugin::class.java)

		assertThat(ReadingInInitializePlugin.outcome!!.getOrThrow()).containsExactly(endpoint)
	}

	@Test
	fun `a plugin whose initialize returns false or throws is left with a service that refuses`() {
		openInEditor(project)
		for (mode in listOf(FailingInitializePlugin.Mode.RETURN_FALSE, FailingInitializePlugin.Mode.THROW)) {
			FailingInitializePlugin.mode = mode
			FailingInitializePlugin.service = null
			val file =
				fakePlugin(
					File(RuntimeEnvironment.getApplication().filesDir, "plugins/failing.cgp"),
					"failing",
					"debugger.endpoints",
					FailingInitializePlugin::class.java,
				)

			assertThat(pluginManager().loadPlugin(file).isFailure).isTrue()

			val service = checkNotNull(FailingInitializePlugin.service)
			assertThrows(CancellationException::class.java) { offMainThread { service.getEndpoints() } }
		}
		assertThat(asked).isEmpty()
	}

	@Test
	fun `a plugin that fails to load after its initialize succeeded is left with a service that refuses`() {
		openInEditor(project)
		ServiceKeepingPlugin.service = null
		// Logged by the step right after initialize(), which registers the plugin's resource context.
		QuietLogger.failOn = "Registered resource context for plugin: keeper"
		val file =
			fakePlugin(
				File(RuntimeEnvironment.getApplication().filesDir, "plugins/keeper.cgp"),
				"keeper",
				"debugger.endpoints",
				ServiceKeepingPlugin::class.java,
			)

		assertThat(pluginManager().loadPlugin(file).isFailure).isTrue()

		val service = checkNotNull(ServiceKeepingPlugin.service)
		assertThrows(CancellationException::class.java) { offMainThread { service.getEndpoints() } }
		assertThat(asked).isEmpty()
	}

	@Test
	fun `a plugin whose activation fails is left disabled and its service refuses`() {
		openInEditor(project)

		val service = load("reader", "debugger.endpoints", FailingActivationPlugin::class.java)

		assertThat(pluginManager().getLoadedPlugin("reader")).isNull()
		assertThrows(CancellationException::class.java) { offMainThread { service.getEndpoints() } }
		assertThat(asked).isEmpty()
	}

	@Test
	fun `a second install, as a plugin would try, fails and leaves the app's source in place`() {
		val service = load("reader", "debugger.endpoints")
		openInEditor(project)

		assertThrows(IllegalStateException::class.java) { pluginManager().installDebuggerEndpointSource { emptyList() } }

		assertThat(offMainThread { service.getEndpoints() }).containsExactly(endpoint)
	}

	@Test
	fun `installing the same source again, as a retried app start does, is allowed and a different one still fails`() {
		val service = load("reader", "debugger.endpoints")
		openInEditor(project)

		pluginManager().installDebuggerEndpointSource(source)
		assertThrows(IllegalStateException::class.java) { pluginManager().installDebuggerEndpointSource { emptyList() } }

		assertThat(offMainThread { service.getEndpoints() }).containsExactly(endpoint)
	}

	@Test
	fun `no public member hands out the source, and the public holder plugins could read is gone`() {
		val types = PluginManager::class.java.methods.map { it.returnType } + PluginManager::class.java.fields.map { it.type }

		assertThat(types.filter { DebuggerEndpointSource::class.java.isAssignableFrom(it) }).isEmpty()
		assertThrows(ClassNotFoundException::class.java) {
			Class.forName("org.appdevforall.codeonthego.plugins.manager.services.DebuggerEndpointSources")
		}
	}

	@Test
	fun `a plugin unloaded while it is being enabled is not reactivated and its service stays closed`() {
		val service = load("reader", "debugger.endpoints", CountingActivationPlugin::class.java)
		openInEditor(project)
		assertThat(pluginManager().disablePlugin("reader")).isTrue()
		CountingActivationPlugin.activations = 0
		// enablePlugin reopens the terminal service first: an unload there is the interleaving of a second thread.
		interceptServices("reader") { requested ->
			if (requested == IdeTerminalService::class.java) assertThat(pluginManager().unloadPlugin("reader")).isTrue()
		}

		assertThat(pluginManager().enablePlugin("reader")).isFalse()

		assertThat(pluginManager().getLoadedPlugin("reader")).isNull()
		assertThat(CountingActivationPlugin.activations).isEqualTo(0)
		assertThrows(CancellationException::class.java) { offMainThread { service.getEndpoints() } }
		assertThat(asked).isEmpty()
	}

	/** Runs [onGet] first, once, on the first services.get of [id]'s loaded plugin, which stays in place otherwise. */
	private fun interceptServices(
		id: String,
		onGet: (Class<*>) -> Unit,
	) {
		val manager = pluginManager()

		@Suppress("UNCHECKED_CAST")
		val loaded =
			PluginManager::class.java
				.getDeclaredField("loadedPlugins")
				.apply { isAccessible = true }
				.get(manager) as MutableMap<String, LoadedPlugin>
		val original = checkNotNull(loaded[id])
		var armed = true
		val registry =
			object : ServiceRegistry by original.context.services {
				override fun <T> get(serviceClass: Class<T>): T? {
					if (armed) {
						armed = false
						onGet(serviceClass)
					}
					return original.context.services.get(serviceClass)
				}
			}
		val context =
			object : PluginContext by original.context {
				override val services = registry
			}
		loaded[id] = original.copy(context = context)
	}

	/** What opening [dir] leaves behind: the project path and the last opened project, and an editor showing it. */
	private fun openInEditor(dir: File) {
		ProjectManagerImpl.getInstance().projectPath = dir.absolutePath
		GeneralPreferences.lastOpenedProject = dir.absolutePath
		pluginManager().setEditorProvider(OpenEditor)
	}

	private fun load(
		id: String,
		permissions: String,
		mainClass: Class<out IPlugin> = ContextKeepingPlugin::class.java,
	): DebuggerEndpointService {
		val file = fakePlugin(File(RuntimeEnvironment.getApplication().filesDir, "plugins/$id.cgp"), id, permissions, mainClass)
		val result = pluginManager().loadPlugin(file)
		assertWithMessage("plugin $id did not load: ${result.exceptionOrNull()}").that(result.isSuccess).isTrue()
		val plugin = pluginManager().getPlugin(id) as ContextKeepingPlugin
		return checkNotNull(plugin.context.services.get(DebuggerEndpointService::class.java)) { "no DebuggerEndpointService for $id" }
	}

	/** The [SqlTemplateService] of the plugin [id], which [load] has loaded. */
	private fun sqlTemplateService(id: String): SqlTemplateService {
		val plugin = pluginManager().getPlugin(id) as ContextKeepingPlugin
		return checkNotNull(plugin.context.services.get(SqlTemplateService::class.java)) { "no SqlTemplateService for $id" }
	}

	/** Runs [block] on a worker thread: on the main thread, where Robolectric runs the test, getEndpoints throws. */
	private fun <T> offMainThread(block: () -> T): T {
		val result = AtomicReference<Result<T>>()
		thread { result.set(runCatching(block)) }.join()
		return result.get().getOrThrow()
	}

	private fun pluginManager() = PluginManager.getInstance(RuntimeEnvironment.getApplication(), Any(), QuietLogger)

	/** Forgets the singleton plugin manager: each test has an application of its own. */
	private fun forgetPluginManager() {
		PluginManager::class.java
			.getDeclaredField("INSTANCE")
			.apply { isAccessible = true }
			.set(null, null)
	}

	/** Writes [file] as a plugin whose manifest states [id] and [permissions]: Robolectric can't read one from an APK. */
	private fun fakePlugin(
		file: File,
		id: String,
		permissions: String,
		mainClass: Class<out IPlugin> = ContextKeepingPlugin::class.java,
	): File {
		file.parentFile?.mkdirs()
		ZipOutputStream(file.outputStream()).use { it.putNextEntry(ZipEntry("classes.dex")) }
		val info =
			PackageInfo().apply {
				packageName = "org.example.$id"
				applicationInfo =
					ApplicationInfo().apply {
						metaData =
							Bundle().apply {
								putString("plugin.id", id)
								putString("plugin.main_class", mainClass.name)
								putString("plugin.permissions", permissions)
							}
					}
			}
		shadowOf(RuntimeEnvironment.getApplication().packageManager).setPackageArchiveInfo(file.absolutePath, info)
		return file
	}

	/** A plugin that keeps its context. Its class loader finds it through its parent, the test's. */
	open class ContextKeepingPlugin : IPlugin {
		lateinit var context: PluginContext

		override fun initialize(context: PluginContext): Boolean {
			this.context = context
			return true
		}

		override fun activate() = true

		override fun deactivate() = true

		override fun dispose() = Unit
	}

	/** Reads endpoints from initialize(), on a thread of its own as a real plugin would. */
	class ReadingInInitializePlugin : ContextKeepingPlugin() {
		override fun initialize(context: PluginContext): Boolean {
			super.initialize(context)
			val service = checkNotNull(context.services.get(DebuggerEndpointService::class.java))
			val result = AtomicReference<Result<List<DebuggerEndpoint>>>()
			thread { result.set(runCatching { service.getEndpoints() }) }.join()
			outcome = result.get()
			return true
		}

		companion object {
			@Volatile
			var outcome: Result<List<DebuggerEndpoint>>? = null
		}
	}

	/** Keeps its service, then fails initialize() as [mode] says. */
	class FailingInitializePlugin : ContextKeepingPlugin() {
		enum class Mode { RETURN_FALSE, THROW }

		override fun initialize(context: PluginContext): Boolean {
			service = context.services.get(DebuggerEndpointService::class.java)
			if (mode == Mode.THROW) error("initialize failed")
			return false
		}

		companion object {
			@Volatile
			var mode = Mode.RETURN_FALSE

			@Volatile
			var service: DebuggerEndpointService? = null
		}
	}

	/** Keeps its service where the test can reach it when the load fails, then succeeds in initialize(). */
	class ServiceKeepingPlugin : ContextKeepingPlugin() {
		override fun initialize(context: PluginContext): Boolean {
			service = context.services.get(DebuggerEndpointService::class.java)
			return super.initialize(context)
		}

		companion object {
			@Volatile
			var service: DebuggerEndpointService? = null
		}
	}

	/** initialize() succeeds, activate() throws. */
	class FailingActivationPlugin : ContextKeepingPlugin() {
		override fun activate(): Boolean = error("activate failed")
	}

	/** Counts activate() calls. */
	class CountingActivationPlugin : ContextKeepingPlugin() {
		override fun activate(): Boolean {
			activations++
			return true
		}

		companion object {
			@Volatile
			var activations = 0
		}
	}

	/** Loads and activates, then deactivate() throws. */
	class FailingDeactivatePlugin : ContextKeepingPlugin() {
		override fun deactivate(): Boolean = error("deactivate failed")
	}

	/** The editor activity's provider, as registered while it shows a project. */
	private object OpenEditor : IdeEditorServiceImpl.EditorProvider {
		override fun getCurrentFile(): File? = null

		override fun getOpenFiles(): List<File> = emptyList()

		override fun isFileOpen(file: File): Boolean = false

		override fun getCurrentSelection(): String? = null
	}

	/** Logs nothing. A debug message starting with [failOn] throws, standing in for a load step that fails. */
	private object QuietLogger : PluginLogger {
		override val pluginId = "test"

		@Volatile
		var failOn: String? = null

		override fun debug(message: String) {
			// Not error(): in here that is this logger's own error(String).
			if (failOn?.let(message::startsWith) == true) throw IllegalStateException("simulated failure at: $message")
		}

		override fun debug(
			message: String,
			error: Throwable,
		) = Unit

		override fun info(message: String) = Unit

		override fun info(
			message: String,
			error: Throwable,
		) = Unit

		override fun warn(message: String) = Unit

		override fun warn(
			message: String,
			error: Throwable,
		) = Unit

		override fun error(message: String) = Unit

		override fun error(
			message: String,
			error: Throwable,
		) = Unit
	}
}
