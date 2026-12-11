/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.utils

import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.MenuItem
import android.view.View
import androidx.annotation.IdRes
import androidx.core.view.forEach
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.createGraph
import androidx.navigation.fragment.FragmentNavigator
import androidx.navigation.fragment.FragmentNavigatorDestinationBuilder
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.get
import androidx.navigation.navOptions
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
import kotlinx.coroutines.launch
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.ActionItem
import org.appdevforall.codeonthego.actions.ActionsRegistry
import org.appdevforall.codeonthego.actions.FillMenuParams
import org.appdevforall.codeonthego.actions.PluginSidebarActionItem
import org.appdevforall.codeonthego.actions.SidebarActionItem
import org.appdevforall.codeonthego.actions.SidebarSlotManager
import org.appdevforall.codeonthego.actions.internal.DefaultActionsRegistry
import org.appdevforall.codeonthego.actions.sidebar.BuildVariantsSidebarAction
import org.appdevforall.codeonthego.actions.sidebar.CloseProjectSidebarAction
import org.appdevforall.codeonthego.actions.sidebar.FileTreeSidebarAction
import org.appdevforall.codeonthego.actions.sidebar.HelpSideBarAction
import org.appdevforall.codeonthego.actions.sidebar.OutlineSidebarAction
import org.appdevforall.codeonthego.actions.sidebar.PreferencesSidebarAction
import org.appdevforall.codeonthego.actions.sidebar.TerminalSidebarAction
import org.appdevforall.codeonthego.activities.editor.BaseEditorActivity
import org.appdevforall.codeonthego.eventbus.events.plugin.PluginCrashedEvent
import org.appdevforall.codeonthego.fragments.sidebar.EditorSidebarFragment
import org.appdevforall.codeonthego.plugins.extensions.UIExtension
import org.appdevforall.codeonthego.plugins.manager.core.PluginManager
import org.appdevforall.codeonthego.viewmodel.EditorViewModel
import org.greenrobot.eventbus.EventBus
import java.lang.ref.WeakReference

/**
 * Sets up the actions that are shown in the
 * [EditorActivityKt][org.appdevforall.codeonthego.activities.editor.EditorActivityKt]'s drawer's sidebar.
 *
 * @author Akash Yadav
 */

object ContactDetails {
	const val EMAIL_SUPPORT = "feedback@appdevforall.org"
}

internal object EditorSidebarActions {
	private var previousDestinationListener: NavController.OnDestinationChangedListener? = null
	private var previousNavController: WeakReference<NavController>? = null

	@JvmStatic
	fun registerActions(context: Context) {
		val registry = ActionsRegistry.getInstance()
		var order = -1

		@Suppress("KotlinConstantConditions")
		registry.registerAction(FileTreeSidebarAction(context, ++order))
		registry.registerAction(OutlineSidebarAction(context, ++order))
		registry.registerAction(BuildVariantsSidebarAction(context, ++order))
		registry.registerAction(TerminalSidebarAction(context, ++order))
		registry.registerAction(PreferencesSidebarAction(context, ++order))
		registry.registerAction(CloseProjectSidebarAction(context, ++order))
		registry.registerAction(HelpSideBarAction(context, ++order))

		// Set built-in item count (7 items) for sidebar slot management
		SidebarSlotManager.setBuiltInItemCount(order + 1)

		// Register plugin sidebar items
		registerPluginSidebarActions(context, registry, ++order)
	}

	@JvmStatic
	fun setup(sidebarFragment: EditorSidebarFragment) {
		val binding = sidebarFragment.getBinding() ?: return
		val controller = binding.editorSidebarFragmentContainer.getFragment<NavHostFragment>().navController
		val context = sidebarFragment.requireContext()
		val rail = binding.navigation

		val registry = ActionsRegistry.getInstance()
		val actions = registry.getActions(ActionItem.Location.EDITOR_SIDEBAR)
		if (actions.isEmpty()) {
			return
		}

		rail.background =
			(rail.background as MaterialShapeDrawable).apply {
				shapeAppearanceModel = shapeAppearanceModel.roundedOnRight()
			}

		rail.menu.clear()

		val data = ActionData.create(context)
		val titleRef = WeakReference(binding.title)

		fun showDestination(
			route: String,
			item: MenuItem,
		): Boolean =
			try {
				if (needsNavigation(controller.currentDestination, route)) {
					controller.navigate(
						route,
						navOptions {
							launchSingleTop = true
							restoreState = true
						},
					)
				}

				val result = controller.currentDestination?.matchDestination(route) == true
				if (result) {
					item.isChecked = true
					titleRef.get()?.text = item.title
				}

				result
			} catch (e: IllegalArgumentException) {
				false
			}

		val fileTreeSearchRef = WeakReference(binding.fileTreeSearch)
		binding.fileTreeSearch.setOnClickListener {
			(sidebarFragment.requireActivity() as BaseEditorActivity).getFileTreeFragment()?.toggleSearch()
		}
		val params =
			FillMenuParams(
				data,
				ActionItem.Location.EDITOR_SIDEBAR,
				rail.menu,
			) { actionsRegistry, action, item, actionsData ->
				action as SidebarActionItem

				if (action.fragmentClass == null) {
					(actionsRegistry as DefaultActionsRegistry).executeAction(action, actionsData)
					return@FillMenuParams true
				}

				showDestination(action.id, item)
			}

		registry.fillMenu(params)

		rail.menu.forEach { item ->
			val view = rail.findViewById<View>(item.itemId)
			val action = actions.values.find { it.itemId == item.itemId } as? SidebarActionItem

			if (view != null && action != null) {
				val tag = action.retrieveTooltipTag(false)
				sidebarFragment.setupTooltip(view, tag, action.retrieveTooltipCategory())
			}
		}

		controller.graph =
			controller.createGraph(startDestination = FileTreeSidebarAction.ID) {
				actions.forEach { (actionId, action) ->
					if (action !is SidebarActionItem) {
						throw IllegalStateException(
							"Actions registered at location ${ActionItem.Location.EDITOR_SIDEBAR}" +
								" must implement ${SidebarActionItem::class.java.simpleName}",
						)
					}

					val fragment = action.fragmentClass ?: return@forEach

					val builder =
						FragmentNavigatorDestinationBuilder(
							provider[FragmentNavigator::class],
							actionId,
							fragment,
						)

					builder.apply {
						action.apply { buildNavigation() }
					}

					destination(builder)
				}
			}

		previousDestinationListener?.let { stale ->
			previousNavController?.get()?.removeOnDestinationChangedListener(stale)
		}

		// Resolved eagerly and held weakly by the listener: the lazy delegate would keep the fragment
		// reachable, and the listener outlives the activity in previousDestinationListener.
		val editorViewModel = ViewModelProvider(sidebarFragment.requireActivity())[EditorViewModel::class.java]
		val editorViewModelRef = WeakReference(editorViewModel)
		val railRef = WeakReference(rail)
		val destinationListener =
			object : NavController.OnDestinationChangedListener {
				override fun onDestinationChanged(
					controller: NavController,
					destination: NavDestination,
					arguments: Bundle?,
				) {
					val railView = railRef.get()
					if (railView == null) {
						controller.removeOnDestinationChangedListener(this)
						return
					}
					railView.menu.forEach { item ->
						if (destination.matchDestination(item.itemId)) {
							item.isChecked = true
							titleRef.get()?.text = item.title
						}
					}
					fileTreeSearchRef.get()?.isVisible = destination.matchDestination(FileTreeSidebarAction.ID)
					editorViewModelRef.get()?.sidebarDestination = destination.route
				}
			}
		controller.addOnDestinationChangedListener(destinationListener)
		previousDestinationListener = destinationListener
		previousNavController = WeakReference(controller)

		rail.menu.findItem(FileTreeSidebarAction.ID.hashCode())?.also {
			it.isChecked = true
			binding.title.text = it.title
		}

		val viewLifecycleOwner = sidebarFragment.viewLifecycleOwner
		viewLifecycleOwner.lifecycleScope.launch {
			viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
				editorViewModel.sidebarDestinationRequests.collect { route ->
					val item = rail.menu.findItem(route.hashCode())
					if (item == null) {
						Log.w("EditorSidebarActions", "No sidebar item for requested destination $route")
					} else {
						showDestination(route, item)
					}
				}
			}
		}
	}

	/**
	 * Determines whether the given `route` matches the NavDestination. This handles
	 * both the default case (the destination's route matches the given route) and the nested case where
	 * the given route is a parent/grandparent/etc of the destination.
	 */
	@JvmStatic
	internal fun NavDestination.matchDestination(route: String): Boolean = hierarchy.any { it.route == route }

	// launchSingleTop still replaces the top fragment with a fresh instance, dropping its state
	// (an open file tree search), so a destination already on top is not navigated to again.
	@JvmStatic
	internal fun needsNavigation(
		current: NavDestination?,
		route: String,
	): Boolean = current?.matchDestination(route) != true

	@JvmStatic
	internal fun NavDestination.matchDestination(
		@IdRes destId: Int,
	): Boolean = hierarchy.any { it.id == destId }

	@JvmStatic
	internal fun ShapeAppearanceModel.roundedOnRight(cornerSize: Float = 28f): ShapeAppearanceModel =
		toBuilder().run {
			setTopRightCorner(CornerFamily.ROUNDED, cornerSize)
			setBottomRightCorner(CornerFamily.ROUNDED, cornerSize)
			build()
		}

	/**
	 * Register plugin UI contributions to the sidebar.
	 *
	 * @param context The application context
	 * @param registry The actions registry
	 * @param startOrder The starting order for plugin actions
	 */
	@JvmStatic
	private fun registerPluginSidebarActions(
		context: Context,
		registry: ActionsRegistry,
		startOrder: Int,
	) {
		var order = startOrder

		val pluginManager = PluginManager.getInstance() ?: return

		pluginManager
			.getAllPluginInstances()
			.filterIsInstance<UIExtension>()
			.forEach { plugin ->
				val pluginId =
					pluginManager.getPluginIdForInstance(plugin as org.appdevforall.codeonthego.plugins.IPlugin)
						?: return@forEach

				try {
					val declaredSlots = SidebarSlotManager.getDeclaredSlots(pluginId)
					val sideMenuItems = plugin.getSideMenuItems()

					if (sideMenuItems.isEmpty()) return@forEach

					if (sideMenuItems.size > declaredSlots) {
						Log.w(
							"EditorSidebarActions",
							"Plugin '$pluginId' returned ${sideMenuItems.size} sidebar items " +
								"but only declared $declaredSlots in manifest — skipping",
						)
						return@forEach
					}

					sideMenuItems.forEach { navItem ->
						val action = PluginSidebarActionItem(context, navItem, order++, pluginId)
						registry.registerAction(action)
					}
				} catch (e: Exception) {
					Log.e("EditorSidebarActions", "Plugin '$pluginId' crashed in getSideMenuItems()", e)
					val result = pluginManager.recordPluginCrash(pluginId)
					val wasDisabled = result is PluginManager.CrashResult.Disabled
					val crashCount =
						when (result) {
							is PluginManager.CrashResult.Recorded -> result.crashCount
							is PluginManager.CrashResult.Disabled -> pluginManager.crashTracker.getCrashCount(pluginId)
						}
					EventBus.getDefault().post(
						PluginCrashedEvent(pluginId, result.pluginName, crashCount, wasDisabled, Log.getStackTraceString(e)),
					)
				}
			}
	}
}
