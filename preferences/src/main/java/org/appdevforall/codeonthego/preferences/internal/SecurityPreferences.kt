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

package org.appdevforall.codeonthego.preferences.internal

import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import org.appdevforall.codeonthego.app.BaseApplication

/**
 * Preferences for the "Instant Hide" (ADFA-40) and "Instant Wipe" (ADFA-6510) emergency security
 * features.
 *
 * [instantHideEnabled] and [instantWipeEnabled] are the user-facing arm switches (both off by
 * default; Instant Wipe is independently armed). [isHiddenStateActive] is internal runtime state: it
 * records that the disguise is currently engaged, so the app re-enters the disguise on the next
 * launch (surviving restarts/reboots) until the user performs the exit gesture. All are backed by
 * shared preferences, which persist across restarts and clear on uninstall.
 *
 * They live in credential-protected storage, which can't be read before the first unlock after a
 * boot. Until then every flag reads false and a write does nothing; see [readable].
 */
@Suppress("MemberVisibilityCanBePrivate")
object SecurityPreferences {
	const val INSTANT_HIDE = "idepref_security_instantHide"
	const val INSTANT_WIPE = "idepref_security_instantWipe"
	const val IS_HIDDEN_STATE = "idepref_security_isHiddenStateActive"
	const val INSTANT_WIPE_OFFER_PENDING = "idepref_security_instantWipeOfferPending"

	/**
	 * Whether the settings can be read: false before the first unlock after a boot. The security
	 * features act on nothing until then, since blank settings would read as both features off.
	 */
	val readable: Boolean
		get() = BaseApplication.baseInstance.isUserUnlocked

	// Opened on each use once unlocked, not through prefManager: a process started before the first
	// unlock built prefManager over empty device-protected storage and keeps it for its whole life.
	private val prefs: SharedPreferences?
		get() = if (readable) PreferenceManager.getDefaultSharedPreferences(BaseApplication.baseInstance) else null

	private fun read(key: String): Boolean = prefs?.getBoolean(key, false) ?: false

	private fun write(
		key: String,
		value: Boolean,
		now: Boolean = false,
	) {
		val edit = prefs?.edit()?.putBoolean(key, value) ?: return
		if (now) edit.commit() else edit.apply()
	}

	var instantHideEnabled: Boolean
		get() = read(INSTANT_HIDE)
		set(value) = write(INSTANT_HIDE, value)

	var instantWipeEnabled: Boolean
		get() = read(INSTANT_WIPE)
		set(value) = write(INSTANT_WIPE, value)

	/**
	 * On disk before the setter returns: the disguise ends the IDE's process as it shows, and the exit
	 * gesture ends the disguise's, so a write still queued would be lost, and with it the hide or the exit.
	 */
	var isHiddenStateActive: Boolean
		get() = read(IS_HIDDEN_STATE)
		set(value) = write(IS_HIDDEN_STATE, value, now = true)

	/** The offer to delete the projects outside the projects folder, made as Instant Wipe is turned on, is not answered yet. */
	var instantWipeOfferPending: Boolean
		get() = read(INSTANT_WIPE_OFFER_PENDING)
		set(value) = write(INSTANT_WIPE_OFFER_PENDING, value)

	/**
	 * Removes [keys] of the IDE's other settings for good (Instant Wipe): from the real settings, on disk
	 * before this returns, and from prefManager's, which may be over device-protected storage instead.
	 */
	fun wipe(vararg keys: String) {
		runCatching { prefManager.removeQuietly(*keys) }
		prefs?.edit()?.apply { keys.forEach { remove(it) } }?.commit()
	}

	/**
	 * Blanks all security state (post-destruct). Used by Instant Wipe: after the wipe the app reads as
	 * un-armed, which together with the stealth alias still being enabled is the tamper signature that
	 * re-triggers neutralization if someone clears app data. All flags default to false, so setting
	 * them false is equivalent to removing the keys. On disk before this returns: the app can end right
	 * after the wipe.
	 */
	fun clearAll() {
		prefs
			?.edit()
			?.apply { listOf(INSTANT_HIDE, INSTANT_WIPE, IS_HIDDEN_STATE, INSTANT_WIPE_OFFER_PENDING).forEach { putBoolean(it, false) } }
			?.commit()
	}
}
