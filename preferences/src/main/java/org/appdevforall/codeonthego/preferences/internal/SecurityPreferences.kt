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

import android.content.Context
import android.content.SharedPreferences
import android.os.StrictMode
import androidx.annotation.VisibleForTesting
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
	const val THREE_FINGER_TAP = "idepref_security_threeFingerTap"

	/** The values of [threeFingerTap]. */
	const val TAP_NOT_SEEN = 0
	const val TAP_TAKEN = 1
	const val TAP_LEFT = 2

	/**
	 * Whether the settings can be read: false before the first unlock after a boot. The security
	 * features act on nothing until then, since blank settings would read as both features off.
	 */
	val readable: Boolean
		get() = unlocked || BaseApplication.baseInstance.isUserUnlocked.also { if (it) unlocked = true }

	// True from the first unlock until the next boot, which ends this process: asked once, then kept. On
	// Android 9 and 10 each ask is a call to the system, and the triggers read the settings on every touch.
	@Volatile private var unlocked = false

	/** Forgets that the phone was unlocked, for a test that locks it again, which no phone does. */
	@VisibleForTesting
	fun forgetUnlock() {
		unlocked = false
	}

	// Opened on each use once unlocked, not through prefManager: a process started before the first
	// unlock built prefManager over empty device-protected storage and keeps it for its whole life.
	// Reads come from what this process last read of the file, without touching the disk: the triggers read
	// the flags on every touch event. [reread] reads the file again.
	private val prefs: SharedPreferences? get() = open(Context.MODE_PRIVATE)

	private fun open(mode: Int): SharedPreferences? {
		if (!readable) return null
		val app = BaseApplication.baseInstance
		return app.getSharedPreferences(app.packageName + "_preferences", mode)
	}

	/**
	 * Reads the settings file again if another process changed it since this one read it. A process keeps
	 * what it read for its whole life and writes all of it back with any change, and the game's process,
	 * which can outlive the IDE's, would otherwise act on settings older than the IDE's and undo them.
	 * Called as each screen opens and resumes, and before each write. Android compares the file's mtime
	 * and size with what it read (MODE_MULTI_PROCESS).
	 */
	fun reread() {
		// One stat of the file on the main thread, and a read if it changed: allowed, not logged by
		// StrictMode in debug builds as each screen resumes.
		val policy = StrictMode.allowThreadDiskReads()
		try {
			// contains() waits for the read to finish, inside the allowance.
			@Suppress("DEPRECATION")
			open(Context.MODE_MULTI_PROCESS)?.contains(IS_HIDDEN_STATE)
		} finally {
			StrictMode.setThreadPolicy(policy)
		}
	}

	private fun read(key: String): Boolean = prefs?.getBoolean(key, false) ?: false

	private fun write(
		key: String,
		value: Boolean,
		now: Boolean = false,
	) {
		reread()
		val edit = prefs?.edit()?.putBoolean(key, value) ?: return
		if (now) check(edit.commit()) { "$key was not saved" } else edit.apply()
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
	 * Throws if the write fails, as on a full disk: the hide then ends the IDE without the flag.
	 */
	var isHiddenStateActive: Boolean
		get() = read(IS_HIDDEN_STATE)
		set(value) = write(IS_HIDDEN_STATE, value, now = true)

	/** The offer to delete the projects outside the projects folder, made as Instant Wipe is turned on, is not answered yet. */
	var instantWipeOfferPending: Boolean
		get() = read(INSTANT_WIPE_OFFER_PENDING)
		set(value) = write(INSTANT_WIPE_OFFER_PENDING, value)

	/** Whether this phone took the last rehearsed or checked three-finger tap away for a gesture of its own. */
	var threeFingerTap: Int
		get() = prefs?.getInt(THREE_FINGER_TAP, TAP_NOT_SEEN) ?: TAP_NOT_SEEN
		set(value) {
			reread()
			prefs?.edit()?.putInt(THREE_FINGER_TAP, value)?.apply()
		}
}
