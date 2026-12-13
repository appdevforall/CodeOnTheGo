package org.appdevforall.codeonthego.ui.compose

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.adfa.constants.PLUGIN_ARCHIVE_EXTENSION
import org.adfa.constants.TEMPLATE_ARCHIVE_EXTENSION
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.activities.ExternalFileInstallDialogs
import org.appdevforall.codeonthego.idetooltips.TooltipManager
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.ui.compose.plugins.PluginManagerContent
import org.appdevforall.codeonthego.ui.compose.templates.TemplateManagerScreen
import org.appdevforall.codeonthego.ui.models.AddonFileKind
import org.appdevforall.codeonthego.ui.models.DownloadPickerUiState
import org.appdevforall.codeonthego.ui.models.PluginManagerUiEvent
import org.appdevforall.codeonthego.utils.UrlManager
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.getFileName
import org.appdevforall.codeonthego.viewmodels.DownloadPickerViewModel
import org.appdevforall.codeonthego.viewmodels.ExternalFileInstallViewModel
import org.appdevforall.codeonthego.viewmodels.PluginManagerViewModel
import org.appdevforall.codeonthego.viewmodels.TemplateManagerViewModel
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("ManagerScreen")

/** Matches Material's conventional disabled-content alpha; M3 has no ContentAlpha equivalent. */
private const val DISABLED_ALPHA = 0.38f

private const val TAB_PLUGINS = 0
private const val TAB_TEMPLATES = 1

/**
 * A `pointerInput(detectTapGestures(onLongPress = ...))` modifier placed on
 * [FloatingActionButton]/[IconButton] never fires: both append their own `clickable` after the
 * caller's modifier, so on the `Main` pointer pass their `clickable` (innermost) consumes the
 * down event before it reaches this composable's own gesture detector. Driving the long-press
 * off the button's own [MutableInteractionSource] sidesteps the race entirely - it observes the
 * same press/release stream the button's `clickable` reports, rather than competing for the raw
 * pointer event.
 *
 * Detection alone isn't suppression: [FloatingActionButton] routes to plain `clickable`
 * (`detectTapAndPress`), which has no long-press concept, so the finger lift after a long press
 * still fires `onClick`. The returned [LongPressAwareClick] latches a flag the moment the
 * long-press timeout elapses - strictly before that lift is reported - so the caller's `onClick`
 * can check-and-clear it via [LongPressAwareClick.consumeIfSuppressed] to swallow exactly that
 * one click.
 */
@Composable
internal fun rememberLongPressInteractionSource(onLongPress: () -> Unit): LongPressAwareClick {
	val interactionSource = remember { MutableInteractionSource() }
	val isPressed by interactionSource.collectIsPressedAsState()
	val longPressTimeoutMillis = LocalViewConfiguration.current.longPressTimeoutMillis
	val currentOnLongPress by rememberUpdatedState(onLongPress)
	val suppressNextClick = remember { mutableStateOf(false) }
	LaunchedEffect(isPressed) {
		if (isPressed) {
			// Reset at press start, not dependent on a click to clear it: a long press that
			// doesn't end in a tap-up (slide off before lifting, or a focusable tooltip popup
			// stealing the gesture) never reaches consumeIfSuppressed(), which would otherwise
			// leave the flag latched and silently eat the next real tap. The previous gesture's
			// onTap always fires on its own lift, strictly before this ACTION_DOWN, so a click
			// that legitimately needs suppressing can never be un-suppressed by this reset.
			suppressNextClick.value = false
			delay(longPressTimeoutMillis)
			suppressNextClick.value = true
			currentOnLongPress()
		}
	}
	return LongPressAwareClick(interactionSource, suppressNextClick)
}

/** See [rememberLongPressInteractionSource]. */
internal class LongPressAwareClick(
	val interactionSource: MutableInteractionSource,
	private val suppressNextClick: MutableState<Boolean>,
) {
	/** Returns true (and clears the flag) if this click is the tail end of a long press. */
	fun consumeIfSuppressed(): Boolean {
		if (!suppressNextClick.value) return false
		suppressNextClick.value = false
		return true
	}
}

/**
 * Root screen for `PluginManagerActivity` (ADFA-4928): a single manager with two tabs, Plugins
 * and Templates, defaulting to Plugins. Owns the one shared Scaffold/TopAppBar.
 *
 * The add FAB is shown on both tabs and opens [DownloadPickerDialog], which lists only the open
 * tab's archives in Download: `.cgp` on Plugins, `.cgt` on Templates (ADFA-6729). Its Browse other
 * folders button falls back to the system picker, which accepts either archive type from any
 * folder. Either way the picked file is routed by extension and the matching tab is brought
 * forward, so the result is visible where it landed. The discover-plugins action stays
 * Plugins-only: it opens a plugin catalog, which has no meaning on the Templates tab. It's also
 * hidden while offline or in Gradle offline mode (ADFA-5646), since it opens a URL with no
 * offline fallback.
 *
 * The system picker's launcher lives here rather than in [PluginManagerContent] because `HorizontalPager`
 * disposes the off-screen page: a launcher owned by the Plugins page would not exist while the
 * Templates tab is showing, and the FAB is reachable from both.
 *
 * Forwards each tab's ViewModel one level down to its own content composable rather than
 * hoisting all plugin/template UI state up into this shared screen - matches this repo's
 * established Koin `by viewModel()` + pass-as-parameter pattern (no koinViewModel() dependency).
 */
@Suppress("ktlint:compose:vm-forwarding-check")
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ManagerScreen(
	activity: ComponentActivity,
	pluginViewModel: PluginManagerViewModel,
	templateViewModel: TemplateManagerViewModel,
	externalFileInstallViewModel: ExternalFileInstallViewModel,
	downloadPickerViewModel: DownloadPickerViewModel,
	modifier: Modifier = Modifier,
) {
	val pagerState = rememberPagerState(pageCount = { 2 })
	val coroutineScope = rememberCoroutineScope()
	val rootView = LocalView.current
	val pluginUiState by pluginViewModel.uiState.collectAsStateWithLifecycle()
	val downloadPickerState by downloadPickerViewModel.uiState.collectAsStateWithLifecycle()

	fun showTooltip() {
		TooltipManager.showIdeCategoryTooltip(activity, rootView, TooltipTag.PLUGIN_MANAGER)
	}

	// One route for both kinds of pick: a content:// Uri from the system picker, or a file:// Uri
	// from the Downloads list. Neither is ever redelivered, so the template side uses the ungated
	// onPicked() and picking the same file twice opens its confirmation twice.
	fun routePick(uri: Uri) {
		coroutineScope.launch {
			// Resolving a content:// display name is a ContentResolver IPC call.
			val name = withContext(Dispatchers.IO) { uri.getFileName(activity) }
			when {
				name.endsWith(".$TEMPLATE_ARCHIVE_EXTENSION", ignoreCase = true) -> {
					pagerState.animateScrollToPage(TAB_TEMPLATES)
					externalFileInstallViewModel.onPicked(uri)
				}

				name.endsWith(".$PLUGIN_ARCHIVE_EXTENSION", ignoreCase = true) -> {
					// Bring the Plugins page forward first: it owns the collector for the
					// resulting confirmation effect, and the pager disposes it while hidden.
					pagerState.animateScrollToPage(TAB_PLUGINS)
					pluginViewModel.onEvent(PluginManagerUiEvent.FileSelected(uri))
				}

				else -> {
					activity.flashError(activity.getString(R.string.msg_unsupported_extension_file))
				}
			}
		}
	}

	val filePickerLauncher =
		rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
			uri ?: return@rememberLauncherForActivityResult
			try {
				activity.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
			} catch (e: SecurityException) {
				log.warn("Could not take persistable URI permission", e)
			}
			routePick(uri)
		}

	// The fallback for add-ons kept outside Downloads (another folder, an SD card, a cloud drive).
	fun launchSystemPicker() {
		try {
			// SAF filters by MIME type, not extension, and neither .cgp nor .cgt has a
			// registered one. Document providers report unrecognized extensions as
			// "application/octet-stream", but both are zips, and some providers (and most
			// cloud providers' own mappings) report "application/zip" instead - an
			// octet-stream-only filter hides those with no way to reach them. "*/*" keeps
			// every provider's mapping reachable; SAF still honors this ordering for the
			// initial filter. routePick() validates the actual pick, since this is only an
			// approximation - and why + opens the filtered Downloads list first (ADFA-6729).
			filePickerLauncher.launch(arrayOf("application/octet-stream", "application/zip", "*/*"))
		} catch (e: ActivityNotFoundException) {
			log.warn("No document provider available for the extension file picker", e)
			activity.flashError(activity.getString(R.string.msg_no_file_manager))
		}
	}

	(downloadPickerState as? DownloadPickerUiState.Open)?.let { state ->
		DownloadPickerDialog(
			state = state,
			onPick = { file ->
				downloadPickerViewModel.dismiss()
				routePick(Uri.fromFile(file.file))
			},
			onBrowse = {
				downloadPickerViewModel.dismiss()
				launchSystemPicker()
			},
			onDismiss = downloadPickerViewModel::dismiss,
			// The screen-level tooltip until the picker has its own (ADFA-6729 review); anchored on the
			// dialog's view so the popup shows above the dialog.
			onShowHelp = { anchor -> TooltipManager.showIdeCategoryTooltip(activity, anchor, TooltipTag.PLUGIN_MANAGER) },
		)
	}

	ExternalFileInstallDialogs(
		viewModel = externalFileInstallViewModel,
		// A .cgp only reaches this ViewModel via the routing above, which sends plugins down the
		// PickedUri path instead - so this is defensive, not a live path.
		onForwardPlugin = { filePath -> pluginViewModel.onPendingInstallFile(filePath) },
		// The Templates tab reloads from TemplateCollectionRepository.installs, so nothing to do.
		onFinish = {},
	)

	Scaffold(
		modifier = modifier,
		contentWindowInsets = WindowInsets(0, 0, 0, 0),
		topBar = {
			TopAppBar(
				title = { Text(stringResource(R.string.title_manager)) },
				windowInsets = WindowInsets(0, 0, 0, 0),
				navigationIcon = {
					IconButton(onClick = { activity.onBackPressedDispatcher.onBackPressed() }) {
						Icon(
							painter = painterResource(R.drawable.ic_back),
							contentDescription = stringResource(R.string.cd_navigate_back),
						)
					}
				},
				actions = {
					// Hidden rather than disabled when offline or in offline mode (ADFA-5646): the action
					// opens a URL with no offline fallback, and a hidden control makes that absence
					// self-evident instead of inviting a tap that can only fail.
					if (pagerState.currentPage == TAB_PLUGINS && pluginUiState.showDiscoverPlugins) {
						// Not an IconButton: it appends its own clickable() after this modifier, which
						// would compete with combinedClickable's detector for the same pointer events -
						// see rememberLongPressInteractionSource's doc. .size(48.dp) matches
						// IconButtonTokens' 48dp minimum touch target; combinedClickable's default
						// indication already supplies the ripple IconButton would have.
						Box(
							modifier =
								Modifier
									.size(48.dp)
									.clip(CircleShape)
									.combinedClickable(
										role = Role.Button,
										onLongClickLabel = stringResource(R.string.cd_show_tooltip),
										onClick = {
											UrlManager.openUrl(activity.getString(R.string.url_discover_plugins), null, activity)
										},
										onLongClick = { showTooltip() },
									),
							contentAlignment = Alignment.Center,
						) {
							Icon(
								painter = painterResource(R.drawable.ic_download),
								contentDescription = stringResource(R.string.action_discover_plugins),
							)
						}
					}
				},
			)
		},
		floatingActionButton = {
			val longPressAwareClick = rememberLongPressInteractionSource { showTooltip() }
			FloatingActionButton(
				onClick = {
					// The long press that just showed the tooltip also ends in a finger lift, which
					// FloatingActionButton's plain clickable() has no long-press concept to suppress
					// on its own - swallow that one click here.
					if (longPressAwareClick.consumeIfSuppressed()) return@FloatingActionButton
					if (pluginUiState.isInstalling) return@FloatingActionButton
					downloadPickerViewModel.open(
						if (pagerState.currentPage == TAB_TEMPLATES) AddonFileKind.TEMPLATE else AddonFileKind.PLUGIN,
					)
				},
				modifier = Modifier.alpha(if (pluginUiState.isInstalling) DISABLED_ALPHA else 1f),
				interactionSource = longPressAwareClick.interactionSource,
			) {
				Icon(
					painter = painterResource(R.drawable.ic_add),
					contentDescription = stringResource(R.string.cd_add),
				)
			}
		},
	) { padding ->
		Column(modifier = Modifier.padding(padding).fillMaxSize()) {
			TabRow(selectedTabIndex = pagerState.currentPage) {
				Tab(
					selected = pagerState.currentPage == TAB_PLUGINS,
					onClick = { coroutineScope.launch { pagerState.animateScrollToPage(TAB_PLUGINS) } },
					text = { Text(stringResource(R.string.tab_plugins)) },
				)
				Tab(
					selected = pagerState.currentPage == TAB_TEMPLATES,
					onClick = { coroutineScope.launch { pagerState.animateScrollToPage(TAB_TEMPLATES) } },
					text = { Text(stringResource(R.string.tab_templates)) },
				)
			}

			HorizontalPager(state = pagerState, modifier = Modifier.fillMaxSize()) { page ->
				when (page) {
					TAB_PLUGINS -> {
						PluginManagerContent(
							activity = activity,
							viewModel = pluginViewModel,
							modifier = Modifier.fillMaxSize(),
						)
					}

					TAB_TEMPLATES -> {
						TemplateManagerScreen(
							activity = activity,
							viewModel = templateViewModel,
							modifier = Modifier.fillMaxSize(),
						)
					}
				}
			}
		}
	}
}
