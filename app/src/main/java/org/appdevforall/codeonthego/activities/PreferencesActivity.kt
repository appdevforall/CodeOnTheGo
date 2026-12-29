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
package org.appdevforall.codeonthego.activities

import android.os.Bundle
import android.view.View
import androidx.core.graphics.Insets
import androidx.core.os.BundleCompat
import androidx.fragment.app.Fragment
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import org.appdevforall.codeonthego.FeedbackButtonManager
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.app.EdgeToEdgeIDEActivity
import org.appdevforall.codeonthego.databinding.ActivityPreferencesBinding
import org.appdevforall.codeonthego.fragments.IDEPreferencesFragment
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.preferences.PluginSettingsEntryPreference
import org.appdevforall.codeonthego.preferences.addRootPreferences
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.preferences.pluginSettingsPreferences
import org.appdevforall.codeonthego.security.InstantHide
import org.appdevforall.codeonthego.utils.onLongPress
import org.appdevforall.codeonthego.utils.showIdeCategoryTooltipIfPresent
import org.appdevforall.codeonthego.preferences.IDEPreferences as prefs

// Instant Hide (ADFA-40) triggers don't fire while the user is arming or practising the feature on
// its own Settings screen. FLAG_SECURE masking still applies.
class PreferencesActivity :
	EdgeToEdgeIDEActivity(),
	InstantHide.GesturesExempt {
	@Suppress("ktlint:standard:backing-property-naming")
	private var _binding: ActivityPreferencesBinding? = null
	private val binding: ActivityPreferencesBinding
		get() = checkNotNull(_binding) { "Activity has been destroyed" }
	private var feedbackButtonManager: FeedbackButtonManager? = null

	/**
	 * The plugin-contributed rows present in the tree currently on screen. Plugins load
	 * asynchronously at startup, so a tree built in [onCreate] can miss rows that exist moments
	 * later; re-reading them on resume also picks up an install, uninstall, enable or disable done
	 * in the Plugin Manager, with no IDE restart.
	 */
	private var contributedPreferences: List<PluginSettingsEntryPreference>? = null

	/**
	 * Only while the page with the Instant Hide switch is on show, where the user arms the triggers: every
	 * other page hides as any screen does. Not exempt once destroyed, when no page is on show.
	 */
	override val gesturesExempt: Boolean
		get() {
			val container = _binding?.fragmentContainer?.id ?: return false
			val page = supportFragmentManager.findFragmentById(container) as? PreferenceFragmentCompat
			return page?.findPreference<Preference>(SecurityPreferences.INSTANT_HIDE) != null
		}

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)

		setSupportActionBar(binding.toolbar)
		supportActionBar!!.setTitle(R.string.ide_preferences)
		supportActionBar!!.setDisplayHomeAsUpEnabled(true)

		binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
		binding.toolbar.setOnLongClickListener {
			// No manual haptic feedback: the platform already fires it for a listener returning true.
			showScreenTooltip(_binding?.toolbar, playHapticFeedback = false)
			true
		}

		// Fallback for a long-press that lands below a short screen's content: the RecyclerView is
		// wrap_content-sized to its own rows, so on a short screen (e.g. Git, About) it doesn't fill
		// this NestedScrollView, and the remaining space would otherwise have no tooltip at all.
		// A plain setOnLongClickListener never fires here - NestedScrollView overrides onTouchEvent()
		// for its own drag/fling handling, same as RecyclerView - so this needs the GestureDetector-
		// based View.onLongPress instead.
		binding.fragmentContainerParent.onLongPress {
			showScreenTooltip(_binding?.fragmentContainerParent, playHapticFeedback = true)
		}

		feedbackButtonManager =
			FeedbackButtonManager(
				activity = this,
				feedbackFab = binding.fabFeedback.root,
			)
		feedbackButtonManager?.setupDraggableFab()

		if (savedInstanceState != null) {
			contributedPreferences =
				BundleCompat.getParcelableArrayList(
					savedInstanceState,
					STATE_CONTRIBUTED_PREFERENCES,
					PluginSettingsEntryPreference::class.java,
				)
			return
		}

		loadRootFragment()
	}

	private fun loadRootFragment() {
		// Snapshot before building the tree: a plugin that loads in between then reads as a change on
		// the next resume instead of being silently missed.
		contributedPreferences = pluginSettingsPreferences()

		prefs.clearPreferences()

		prefs.addRootPreferences()

		val args = Bundle()
		args.putParcelableArrayList(
			IDEPreferencesFragment.EXTRA_CHILDREN,
			ArrayList(prefs.children),
		)
		args.putString(IDEPreferencesFragment.EXTRA_SCREEN_TOOLTIP_TAG, prefs.tooltipTag)

		// A fresh instance every time: arguments cannot be set on a fragment whose state was saved.
		loadFragment(IDEPreferencesFragment().also { it.arguments = args })
	}

	private fun reloadRootFragmentIfContributedRowsChanged() {
		// Only while the root screen is showing - rebuilding it under a sub-screen would pop the user
		// out of the screen they are on.
		if (supportFragmentManager.backStackEntryCount > 0) {
			return
		}

		if (pluginSettingsPreferences() == contributedPreferences) {
			return
		}

		loadRootFragment()
	}

	override fun onApplySystemBarInsets(insets: Insets) {
		val binding = _binding ?: return
		val toolbar: View = binding.toolbar
		toolbar.setPadding(
			toolbar.paddingLeft + insets.left,
			toolbar.paddingTop,
			toolbar.paddingRight + insets.right,
			toolbar.paddingBottom,
		)

		val fragmentContainer: View = binding.fragmentContainerParent
		fragmentContainer.setPadding(
			fragmentContainer.paddingLeft + insets.left,
			fragmentContainer.paddingTop,
			fragmentContainer.paddingRight + insets.right,
			fragmentContainer.paddingBottom,
		)
	}

	override fun bindLayout(): View {
		_binding =
			ActivityPreferencesBinding.inflate(
				layoutInflater,
			)
		return binding.root
	}

	private fun loadFragment(fragment: Fragment) {
		super.loadFragment(fragment, binding.fragmentContainer.id)
	}

	/** The tag of whichever [IDEPreferencesFragment] screen is currently on top, or [TooltipTag.PREFS_TOP]. */
	private fun currentScreenTooltipTag(): String {
		val fragment = supportFragmentManager.findFragmentById(binding.fragmentContainer.id)
		return (fragment as? IDEPreferencesFragment)?.screenTooltipTag ?: TooltipTag.PREFS_TOP
	}

	/**
	 * Shows the current screen's tooltip anchored to [view], or does nothing if it's null - both
	 * call sites pass `_binding?.someView` directly rather than the checkNotNull-backed [binding]
	 * getter, since a long-press timer (or a listener callback) can fire after the activity (and
	 * its binding) has already been destroyed.
	 */
	private fun showScreenTooltip(
		view: View?,
		playHapticFeedback: Boolean,
	) {
		view ?: return
		showIdeCategoryTooltipIfPresent(this, view, currentScreenTooltipTag(), playHapticFeedback)
	}

	override fun onDestroy() {
		super.onDestroy()
		_binding = null
	}

	override fun onSaveInstanceState(outState: Bundle) {
		super.onSaveInstanceState(outState)
		contributedPreferences?.let {
			outState.putParcelableArrayList(STATE_CONTRIBUTED_PREFERENCES, ArrayList(it))
		}
	}

	override fun onResume() {
		super.onResume()
		feedbackButtonManager?.loadFabPosition()
		reloadRootFragmentIfContributedRowsChanged()
	}

	companion object {
		private const val STATE_CONTRIBUTED_PREFERENCES = "contributedPreferences"
	}
}
