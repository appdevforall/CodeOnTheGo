/*
 * This file is part of AndroidIDE.
 *
 * AndroidIDE is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * AndroidIDE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.appdevforall.codeonthego.actions.internal

import android.view.Menu
import android.view.MenuItem
import com.google.auto.service.AutoService
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.ActionItem
import org.appdevforall.codeonthego.actions.ActionMenu
import org.appdevforall.codeonthego.actions.ActionsRegistry
import org.appdevforall.codeonthego.actions.FillMenuParams
import org.appdevforall.codeonthego.actions.OnActionClickListener
import org.appdevforall.codeonthego.actions.locations.CodeActionsMenu
import org.appdevforall.codeonthego.utils.withStopWatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * Default implementation for the [ActionsRegistry]
 *
 * @author Akash Yadav
 */
@AutoService(ActionsRegistry::class)
class DefaultActionsRegistry : ActionsRegistry() {

    private val actions = ConcurrentHashMap<String, LinkedHashMap<String, ActionItem>>()
    private val listeners = HashSet<ActionExecListener>()

    private val actionsCoroutineScope = CoroutineScope(Dispatchers.Default) +
            CoroutineName("DefaultActionsRegistry")

    companion object {
        private val log = LoggerFactory.getLogger(DefaultActionsRegistry::class.java)
        private const val DEBUG_PREFIX = "ACTION_DEBUG: "
    }

    init {
        registerAction(CodeActionsMenu)
    }

    override fun getActions(location: ActionItem.Location): MutableMap<String, ActionItem> {
        return actions.getOrPut(location.id) { LinkedHashMap() }
    }

    override fun registerAction(action: ActionItem): Boolean {
        val actions = getActions(action.location)
        val isUpdating = actions.containsKey(action.id)
        log.debug(
            "$DEBUG_PREFIX ${if (isUpdating) "Updating" else "Registering"} action '${action.id}' at location '${action.location.id}'. " +
                    "Current count: ${actions.size}."
        )
        actions.remove(action.id)
        actions[action.id] = action
        log.debug("$DEBUG_PREFIX Location '${action.location.id}' now has ${actions.size} actions.")
        if (actions.size == 3) {
            log.debug("$DEBUG_PREFIX readhed the 3 target")
        }
        return true
    }

    override fun unregisterAction(action: ActionItem): Boolean {
        val actions = getActions(action.location)
        log.debug(
            "$DEBUG_PREFIX Unregistering action '${action.id}' from location '${action.location.id}'. " +
                    "Current count: ${actions.size}."
        )
        val older = actions.remove(action.id)
        if (older != null) {
            older.destroy()
            log.debug("$DEBUG_PREFIX Unregistered '${action.id}'. Location '${action.location.id}' now has ${actions.size} actions.")
            return true
        }
        log.debug("$DEBUG_PREFIX Action '${action.id}' not found at location '${action.location.id}'.")
        return false
    }

    override fun unregisterAction(id: String): Boolean {
        log.debug("$DEBUG_PREFIX Attempting to unregister action with id '$id' from all locations.")
        for ((locationId, locations) in this.actions) {
            val older = locations.remove(id)
            if (older != null) {
                older.destroy()
                log.debug("$DEBUG_PREFIX Removed action '$id' from location '$locationId'. New count: ${locations.size}.")
                return true
            }
        }
        log.debug("$DEBUG_PREFIX Action with id '$id' not found in any location.")
        return false
    }

    override fun findAction(location: ActionItem.Location, id: String): ActionItem? =
        getActions(location)[id]

    override fun findAction(location: ActionItem.Location, itemId: Int): ActionItem? {
        for (action in getActions(location)) {
            if (action.value.itemId == itemId) {
                return action.value
            }
        }

        return null
    }

    override fun clearActions(location: ActionItem.Location) {
        val actions = getActions(location)
        log.debug("$DEBUG_PREFIX Clearing all ${actions.size} actions from location '${location.id}'.")
        actions.forEach { it.value.destroy() }
        actions.clear()
        log.debug("$DEBUG_PREFIX Location '${location.id}' is now empty.")
    }

    override fun clearActionsExceptWhere(
        location: ActionItem.Location,
        predicate: (ActionItem) -> Boolean
    ) {
        val actions = getActions(location)
        val initialCount = actions.size
        val toRemove = mutableListOf<String>()

        log.debug("$DEBUG_PREFIX Conditionally clearing actions from location '${location.id}'. Initial count: $initialCount.")

        actions.forEach { (key, action) ->
            if (!predicate(action)) {
                toRemove.add(key)
            }
        }

        if (toRemove.isNotEmpty()) {
            log.debug("$DEBUG_PREFIX Removing ${toRemove.size} actions from location '${location.id}': $toRemove")
            toRemove.forEach { key ->
                actions[key]?.destroy()
                actions.remove(key)
            }
            log.debug("$DEBUG_PREFIX Location '${location.id}' now has ${actions.size} actions.")
        } else {
            log.debug("$DEBUG_PREFIX No actions met the removal criteria for location '${location.id}'.")
        }
    }

    override fun registerActionExecListener(listener: ActionExecListener) {
        listeners.add(listener)
    }

    override fun unregisterActionExecListener(listener: ActionExecListener) {
        listeners.remove(listener)
    }

    override fun fillMenu(params: FillMenuParams) {
        val (data, location, menu, onClickListener) = params
        val actions = getActions(location)

        val sortedActions = actions.values.sortedWith(compareBy({ it.order }, { it.id }))

        for (action in sortedActions) {
            action.prepare(data)

            if (!action.visible) {
                continue
            }
            addActionToMenu(menu, action, data, onClickListener)
        }
    }

    private fun addActionToMenu(
        menu: Menu,
        action: ActionItem,
        data: ActionData,
        onClickListener: OnActionClickListener
    ) {

        val item: MenuItem = if (action is ActionMenu) {
            val sub = menu.addSubMenu(Menu.NONE, action.itemId, action.order, action.label)

            var shouldBeEnabled = false
            for (subItem in action.children) {
                subItem.prepare(data)
                if (subItem.visible) {
                    addActionToMenu(sub, subItem, data, onClickListener)
                }

                if (action.enabled && subItem.enabled && !shouldBeEnabled) {
                    shouldBeEnabled = true
                }
            }

            action.enabled = shouldBeEnabled
            sub.item
        } else {
            menu.add(Menu.NONE, action.itemId, action.order, action.label)
        }

        item.isEnabled = action.enabled

        item.contentDescription = action.label

        item.icon = action.icon?.apply {
            colorFilter = action.createColorFilter(data)
            alpha = if (action.enabled) 255 else 76
        }

        var showAsAction = action.getShowAsActionFlags(data)
        if (showAsAction == -1) {
            showAsAction = if (action.icon != null) {
                MenuItem.SHOW_AS_ACTION_IF_ROOM
            } else {
                MenuItem.SHOW_AS_ACTION_NEVER
            }
        }

        if (!action.enabled) {
            showAsAction = MenuItem.SHOW_AS_ACTION_NEVER
        }

        item.setShowAsAction(showAsAction)

        action.createActionView(data)?.let { item.actionView = it }

        if (action !is ActionMenu) {
            item.setOnMenuItemClickListener {
                onClickListener.onClick(this, action, it, data)
            }
        }
    }

    /** Executes the given action item with the given */
    fun executeAction(action: ActionItem, data: ActionData): Job {
        val onMainThread = action.requiresUIThread
        val context = if (onMainThread) Dispatchers.Main.immediate else Dispatchers.Default
        return actionsCoroutineScope.launch(context) {
            val result = try {
                withStopWatch("Action '${action.id}'") { action.execAction(data) }
            } catch (e: IllegalArgumentException) {
                log.error("An error occurred when performing action '{}'", action.id, e)
                return@launch
            }

            val post = fun() = run {
                action.postExec(data, result)
                notifyActionExec(action, result)
            }

            if (onMainThread) {
                post()
            } else {
                withContext(Dispatchers.Main.immediate) { post() }
            }
        }.also { job ->
            job.invokeOnCompletion { cause ->
                when (cause) {
                    null -> log.debug("Action '{}' execution completed.", action.id)
                    is CancellationException -> log.debug("Action '{}' execution was cancelled.", action.id)
                    else -> log.debug("Action '{}' execution failed.", action.id, cause)
                }
            }
        }
    }

    private fun notifyActionExec(action: ActionItem, result: Any) {
        for (listener in listeners) {
            listener.onExec(action, result)
        }
    }
}