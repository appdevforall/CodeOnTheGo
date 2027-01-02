package org.appdevforall.codeonthego.di

import org.appdevforall.codeonthego.app.IDEApplication
import org.appdevforall.codeonthego.assets.addons.BundledAddonsRecord
import org.appdevforall.codeonthego.assets.addons.forgetLoadFailure
import org.appdevforall.codeonthego.assets.addons.recordLoadFailures
import org.appdevforall.codeonthego.preferences.internal.BuildPreferences
import org.appdevforall.codeonthego.repositories.DownloadFilesRepository
import org.appdevforall.codeonthego.repositories.DownloadFilesRepositoryImpl
import org.appdevforall.codeonthego.repositories.PluginRepository
import org.appdevforall.codeonthego.repositories.PluginRepositoryImpl
import org.appdevforall.codeonthego.repositories.TemplateCollectionRepository
import org.appdevforall.codeonthego.repositories.TemplateCollectionRepositoryImpl
import org.appdevforall.codeonthego.utils.AndroidConnectivityObserver
import org.appdevforall.codeonthego.utils.ConnectivityObserver
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.viewmodels.DownloadPickerViewModel
import org.appdevforall.codeonthego.viewmodels.ExternalFileInstallViewModel
import org.appdevforall.codeonthego.viewmodels.PluginManagerViewModel
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import java.io.File

/**
 * Koin module for plugin-related dependencies
 */
val pluginModule =
	module {

		// Repository
		single<PluginRepository> {
			val context = androidContext()
			PluginRepositoryImpl(
				pluginManagerProvider = { IDEApplication.getPluginManager() },
				pluginsDir = File(IDEApplication.cachedFilesDir, "plugins"),
				recordLoadFailures = { recordLoadFailures(context, it) },
				forgetLoadFailure = { forgetLoadFailure(context, it) },
			)
		}

		single<TemplateCollectionRepository> {
			TemplateCollectionRepositoryImpl()
		}

		single<ConnectivityObserver> {
			AndroidConnectivityObserver(androidContext())
		}

		single<DownloadFilesRepository> {
			DownloadFilesRepositoryImpl(downloadDir = Environment.DOWNLOAD_DIR)
		}

		// ViewModel
		viewModel {
			PluginManagerViewModel(
				pluginRepository = get(),
				contentResolver = androidContext().contentResolver,
				filesDir = IDEApplication.cachedFilesDir,
				connectivityObserver = get(),
				isOfflineModeEnabled = { BuildPreferences.isOfflineEnabled },
				isBundledPlugin = { id ->
					BundledAddonsRecord
						.inFilesDir(IDEApplication.cachedFilesDir)
						.read()
						?.pluginIds
						?.contains(id) == true
				},
			)
		}

		viewModel {
			DownloadPickerViewModel(downloadFilesRepository = get())
		}

		viewModel {
			ExternalFileInstallViewModel(
				pluginRepository = get(),
				templateCollectionRepository = get(),
				contentResolver = androidContext().contentResolver,
				filesDir = IDEApplication.cachedFilesDir,
			)
		}
	}
