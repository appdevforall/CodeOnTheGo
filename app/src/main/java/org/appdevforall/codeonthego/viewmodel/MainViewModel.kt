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

package org.appdevforall.codeonthego.viewmodel

import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.appdevforall.codeonthego.templates.Template
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * [ViewModel] for [org.appdevforall.codeonthego.activities.MainActivity] -- holds the single-Activity,
 * multi-"screen" navigation state (see the `SCREEN_*` constants) plus one-shot events unrelated to
 * persisted UI state.
 *
 * **Threading:** all mutable state here ([currentScreen], [isTransitionInProgress]) is backed by
 * [MutableLiveData] set via direct `.value =` assignment, never `postValue` -- every mutator
 * ([setScreen], the [isTransitionInProgress] setter) must run on the main thread.
 *
 * **Screen state:** [currentScreen]/[previousScreen] are mutually exclusive, identified by one of
 * the `SCREEN_*` constants; `-1` is the sentinel for "no screen yet" rather than `null`, since both
 * are non-nullable `Int`. [setScreen] records the outgoing screen as [previousScreen] before
 * advancing [currentScreen] -- there's no history beyond that one step back. [postTransition] runs
 * its `action` immediately unless [isTransitionInProgress] is true, in which case it defers `action`
 * until the next transition-complete signal, then detaches its observer (fires at most once).
 *
 * **Clone-request event:** [requestCloneRepository] is a one-shot, single-consumer event, not
 * persisted state -- delivered through a buffered [Channel] exposed as [cloneRepositoryEvent] via
 * [kotlinx.coroutines.flow.receiveAsFlow]. A URL sent before any collector attaches is buffered, not
 * dropped, but if more than one collector attaches, only one of them receives a given element.
 *
 * @author Akash Yadav
 */
class MainViewModel : ViewModel() {
	companion object {
		// The values assigned to these variables reflect the order in which the screens are presented
		// to the user. A screen with a lower value is displayed before a screen with a higher value.
		// For example, SCREEN_MAIN is the first screen visible to the user, followed by SCREEN_TEMPLATE_LIST,
		// and then SCREEN_TEMPLATE_DETAILS.
		//
		// These values are used as unique identifiers for the screens as well as for determining whether
		// the screen change transition should be forward or backward.
		const val SCREEN_MAIN = 0
		const val SCREEN_TEMPLATE_LIST = 1
		const val SCREEN_TEMPLATE_DETAILS = 2
		const val TOOLTIPS_WEB_VIEW = 3
		const val SCREEN_SAVED_PROJECTS = 4
		const val SCREEN_DELETE_PROJECTS = 5
		const val SCREEN_CLONE_REPO = 6
	}

	private val _currentScreen = MutableLiveData(-1)
	private val _previousScreen = AtomicInteger(-1)
	private val _isTransitionInProgress = MutableLiveData(false)

	private val cloneRepositoryEventChannel = Channel<String>(Channel.BUFFERED)

	internal val template = MutableLiveData<Template<*>>(null)
	internal val creatingProject = MutableLiveData(false)

	val currentScreen: LiveData<Int> = _currentScreen

	val cloneRepositoryEvent = cloneRepositoryEventChannel.receiveAsFlow()

	val previousScreen: Int
		get() = _previousScreen.get()

	var isTransitionInProgress: Boolean
		get() = _isTransitionInProgress.value ?: false
		set(value) {
			_isTransitionInProgress.value = value
		}

	fun setScreen(screen: Int) {
		_previousScreen.set(_currentScreen.value ?: SCREEN_MAIN)
		_currentScreen.value = screen
	}

	fun requestCloneRepository(url: String) {
		viewModelScope.launch {
			cloneRepositoryEventChannel.send(url)
		}
		setScreen(SCREEN_CLONE_REPO)
	}

	fun postTransition(
		owner: LifecycleOwner,
		action: Runnable,
	) {
		if (isTransitionInProgress) {
			_isTransitionInProgress.observe(
				owner,
				object : Observer<Boolean> {
					override fun onChanged(value: Boolean) {
						_isTransitionInProgress.removeObserver(this)
						action.run()
					}
				},
			)
		} else {
			action.run()
		}
	}
}
