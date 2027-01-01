package org.appdevforall.codeonthego.di

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.actions.FileActionManager
import org.appdevforall.codeonthego.analytics.AnalyticsManager
import org.appdevforall.codeonthego.analytics.IAnalyticsManager
import org.appdevforall.codeonthego.commands.CommandRegistry
import org.appdevforall.codeonthego.debug.AppKeepAlive
import org.appdevforall.codeonthego.deeplink.PendingDeepLinkOpen
import org.appdevforall.codeonthego.editor.language.outline.OutlineProvider
import org.appdevforall.codeonthego.editor.language.outline.TreeSitterOutlineProvider
import org.appdevforall.codeonthego.git.core.GitCredentialsManager
import org.appdevforall.codeonthego.launchershortcuts.AppShortcutPublisher
import org.appdevforall.codeonthego.launchershortcuts.ShortcutIds
import org.appdevforall.codeonthego.plugins.manager.services.DebuggerEndpointSource
import org.appdevforall.codeonthego.plugins.manager.services.KeymapSource
import org.appdevforall.codeonthego.repositories.DebuggerEndpointRepository
import org.appdevforall.codeonthego.repositories.RecentProjectRepository
import org.appdevforall.codeonthego.repositories.RecentProjectRepositoryImpl
import org.appdevforall.codeonthego.roomData.recentproject.RecentProjectRoomDatabase
import org.appdevforall.codeonthego.shortcuts.DefaultKeymap
import org.appdevforall.codeonthego.shortcuts.KeymapFileParser
import org.appdevforall.codeonthego.shortcuts.KeymapSourceImpl
import org.appdevforall.codeonthego.shortcuts.KeymapStore
import org.appdevforall.codeonthego.shortcuts.registeredActions
import org.appdevforall.codeonthego.sqlitedebugger.DebuggedAppProcesses
import org.appdevforall.codeonthego.sqlitedebugger.DebuggerEndpointAnnounce
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.viewmodel.CloneRepositoryViewModel
import org.appdevforall.codeonthego.viewmodel.GitBottomSheetViewModel
import org.appdevforall.codeonthego.viewmodel.MainViewModel
import org.appdevforall.codeonthego.viewmodel.OutlineViewModel
import org.koin.android.ext.koin.androidApplication
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.dsl.module
import java.io.File

/** Qualifier for the process-lifetime [CoroutineScope]; see the binding for why it is named. */
const val APPLICATION_SCOPE = "applicationScope"

val coreModule =
	module {
		single { FileActionManager() }

		// Analytics
		single<IAnalyticsManager> { AnalyticsManager() }

		viewModel {
			GitBottomSheetViewModel(get())
		}
		viewModel { MainViewModel() }
		viewModel { CloneRepositoryViewModel(get(), get()) }
		single<OutlineProvider> { TreeSitterOutlineProvider(androidContext()) }
		viewModel { OutlineViewModel(get()) }

		// Named, because an unqualified single<CoroutineScope> is claimed by type alone: this one
		// instance was serving both the Room database below and EditorHandlerActivity's saveAllAsync,
		// and a second unqualified CoroutineScope added anywhere would silently retarget the save with
		// no compile error and no failing test. Consumers now ask for it by name.
		single<CoroutineScope>(named(APPLICATION_SCOPE)) {
			CoroutineScope(SupervisorJob() + Dispatchers.IO)
		}

		single {
			RecentProjectRoomDatabase.getDatabase(androidApplication(), get(named(APPLICATION_SCOPE)))
		}

		single {
			get<RecentProjectRoomDatabase>().recentProjectDao()
		}

		single {
			get<RecentProjectRoomDatabase>().debuggerEndpointDao()
		}

		single {
			ShortcutIds(File(androidContext().noBackupFilesDir, ShortcutIds.KEY_FILE_NAME))
		}

		single {
			AppShortcutPublisher(androidContext(), get(), get(), get(named(APPLICATION_SCOPE)))
		}

		single {
			val context = androidContext()
			val packageManager = context.packageManager
			DebuggerEndpointRepository(
				get(),
				get(named(APPLICATION_SCOPE)),
				isInstalled = { DebuggerEndpointRepository.isPackageInstalled(packageManager, it) },
				announce = { DebuggerEndpointAnnounce.send(context, it) },
			)
		}

		single { AppKeepAlive(get(named(APPLICATION_SCOPE)), DebuggedAppProcesses(androidContext())) }

		// What DebuggerEndpointService reads. Plugins call it off the main thread, so blocking on Room is fine.
		// A plugin that asks is about to use the apps, so they are kept awake for a while (ADFA-7225).
		single<DebuggerEndpointSource> {
			val repository = get<DebuggerEndpointRepository>()
			val keepAlive = get<AppKeepAlive>()
			object : DebuggerEndpointSource {
				override fun endpointsFor(projectLocation: String) =
					runBlocking { repository.reportedEndpoints(File(projectLocation)) }
						.also { endpoints -> keepAlive.use(endpoints.map { AppKeepAlive.App(it.applicationId, it.port) }) }

				override fun letGoOfApps() = keepAlive.letGo()
			}
		}

		single<RecentProjectRepository> {
			RecentProjectRepositoryImpl(get())
		}

		single { GitCredentialsManager(get()) }

		single { PendingDeepLinkOpen() }

		single {
			KeymapStore(
				{ Environment.ANDROIDIDE_HOME?.let { File(it, "keybindings.json") } },
				DefaultKeymap.layer(),
				KeymapFileParser(CommandRegistry.instance::find),
			)
		}

		// What IdeKeymapService reads and writes. Plugins call it off the main thread.
		single<KeymapSource> {
			KeymapSourceImpl(get(), CommandRegistry.instance::commands, ::registeredActions)
		}
	}
