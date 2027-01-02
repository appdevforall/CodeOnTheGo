package org.appdevforall.codeonthego.viewmodels

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.plugins.PluginInfo
import org.appdevforall.codeonthego.plugins.PluginMetadata
import org.appdevforall.codeonthego.plugins.manager.documentation.PluginOfflineDocs
import org.appdevforall.codeonthego.repositories.PluginRepository
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.ui.models.PluginManagerUiEffect
import org.appdevforall.codeonthego.ui.models.PluginManagerUiEvent
import org.appdevforall.codeonthego.viewmodel.MainDispatcherRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.io.File
import java.io.FileNotFoundException

@RunWith(JUnit4::class)
@OptIn(ExperimentalCoroutinesApi::class)
class PluginManagerViewModelOfflineDocsTest {
	@get:Rule
	val mainDispatcherRule = MainDispatcherRule()

	private val plugin =
		PluginInfo(
			PluginMetadata(
				id = "org.example.plugin",
				name = "Example",
				version = "1.0",
				description = "",
				author = "",
				minIdeVersion = "1.0",
			),
			isEnabled = true,
			isLoaded = true,
		)

	private val pluginRepository =
		mockk<PluginRepository> {
			every { isPluginManagerAvailable() } returns false
		}

	private val viewModel by lazy {
		PluginManagerViewModel(
			pluginRepository = pluginRepository,
			contentResolver = mockk(relaxed = true),
			filesDir = File("/tmp"),
			connectivityObserver = mockk { every { observe() } returns flowOf(true) },
			isOfflineModeEnabled = { false },
		)
	}

	@Test
	fun detailsSayWhichOfflineDocsThePluginCarries() =
		runTest {
			val docs = PluginOfflineDocs(hasReadme = true, hasDocumentation = false)
			coEvery { pluginRepository.getOfflineDocs(plugin.metadata.id) } returns Result.success(docs)

			viewModel.onEvent(PluginManagerUiEvent.ShowPluginDetails(plugin))

			assertThat(viewModel.uiEffect.first()).isEqualTo(PluginManagerUiEffect.ShowPluginDetails(plugin, docs))
		}

	@Test
	fun openingTheReadmeShowsItsPageInTheHelpViewer() =
		runTest {
			val page = File("/cache/plugin_docs/org.example.plugin/readme.html")
			coEvery { pluginRepository.prepareReadmePage(plugin.metadata.id) } returns Result.success(page)

			viewModel.onEvent(PluginManagerUiEvent.OpenPluginReadme(plugin))

			assertThat(viewModel.uiEffect.first()).isEqualTo(PluginManagerUiEffect.OpenHelpPage(page, "Example"))
		}

	@Test
	fun openingTheDocumentationShowsItsIndexInTheHelpViewer() =
		runTest {
			val page = File("/cache/plugin_docs/org.example.plugin/docs/index.html")
			coEvery { pluginRepository.prepareDocumentationPage(plugin.metadata.id) } returns Result.success(page)

			viewModel.onEvent(PluginManagerUiEvent.OpenPluginDocumentation(plugin))

			assertThat(viewModel.uiEffect.first()).isEqualTo(PluginManagerUiEffect.OpenHelpPage(page, "Example"))
		}

	@Test
	fun docsThatCannotBeOpenedShowAnError() =
		runTest {
			coEvery { pluginRepository.prepareDocumentationPage(plugin.metadata.id) } returns
				Result.failure(FileNotFoundException("docs/index.html"))

			viewModel.onEvent(PluginManagerUiEvent.OpenPluginDocumentation(plugin))

			assertThat(viewModel.uiEffect.first())
				.isEqualTo(PluginManagerUiEffect.ShowError(R.string.msg_plugin_docs_failed, listOf("docs/index.html"), copyable = true))
		}
}
