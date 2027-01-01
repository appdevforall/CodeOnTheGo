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

package org.appdevforall.codeonthego.security

import android.content.ContentResolver
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.resources.R as ResR

/**
 * What the app knows about this phone's own three-finger gestures, such as a screenshot swipe (ADFA-6510).
 * Some phones take the touch away as the third finger lands. That counts as the tap that hides, since the app
 * can't tell the two apart, so such a gesture hides the IDE too and the user must turn it off.
 */
object PhoneGestures {
	private const val TAG = "PhoneGestures"

	enum class Status {
		/** This phone takes the touch away: a three-finger tap here showed it, or its switch is on. */
		TAKES,

		/** Phones of this maker have such a gesture. */
		MAY_TAKE,

		/** The last three-finger tap here stayed with the app. */
		LEAVES,
		UNKNOWN,
	}

	/** What the app can read of the switches of a [Fix]. */
	enum class Switches { ON, OFF, UNKNOWN }

	/**
	 * One place in the phone's settings and what to turn off there. Each is a page and a trip of its own: the user
	 * must remember the steps, since the settings cover the app.
	 *
	 * @param switches system or secure settings that are 1 while a gesture is on. Read again each time, so the app knows a
	 *   finished step without storing it.
	 * @param picture the place, with the switches in a red box.
	 * @param tried whether the steps were done on a phone of the maker.
	 */
	class Fix(
		@param:StringRes val title: Int,
		@param:StringRes val steps: Int,
		private val switches: List<String> = emptyList(),
		@param:DrawableRes val picture: Int? = null,
		val tried: Boolean = false,
	) {
		fun read(context: Context): Switches {
			val values = switches.map { setting(context, it) }
			return when {
				values.any { it == 1 } -> Switches.ON
				values.isNotEmpty() && values.all { it == 0 } -> Switches.OFF
				else -> Switches.UNKNOWN
			}
		}
	}

	/** For a phone whose steps are not known, or do not match. */
	val SEARCH = Fix(ResR.string.phone_gestures_turn_off_all, ResR.string.phone_gestures_steps_search)

	private fun screenshot(
		@StringRes steps: Int,
	) = listOf(Fix(ResR.string.phone_gestures_turn_off_screenshot, steps))

	/**
	 * A maker whose phones have three-finger gestures. OPPO and OnePlus were seen to take the touch, on a CPH2471
	 * with ColorOS 12.1 and a 6T with OxygenOS 11, and their steps come from those phones. The others' come from
	 * help pages.
	 *
	 * @param brands what [Build.MANUFACTURER] or [Build.BRAND] says, in lower case.
	 */
	enum class Maker(
		val label: String,
		private val brands: Set<String>,
		val fixes: List<Fix>,
	) {
		OPPO(
			"OPPO",
			setOf("oppo"),
			listOf(
				Fix(
					ResR.string.phone_gestures_turn_off_screenshot,
					ResR.string.phone_gestures_steps_oppo_screenshot,
					switches =
						listOf(
							"oplus_customize_smart_apperceive_screen_capture",
							"oplus_customize_screenshot_enable_area_screenshot",
						),
					picture = R.drawable.three_finger_oppo_screenshot,
					tried = true,
				),
				Fix(
					ResR.string.phone_gestures_turn_off_split,
					ResR.string.phone_gestures_steps_oppo_split,
					switches = listOf("allow_resizeable_screen"),
					picture = R.drawable.three_finger_oppo_split_screen,
					tried = true,
				),
			),
		),
		ONEPLUS(
			"OnePlus",
			setOf("oneplus"),
			listOf(
				Fix(
					ResR.string.phone_gestures_turn_off_screenshot,
					ResR.string.phone_gestures_steps_oneplus,
					switches = listOf("oem_acc_sensor_three_finger"),
					picture = R.drawable.three_finger_oneplus,
					tried = true,
				),
			),
		),
		HONOR("Honor", setOf("honor"), screenshot(ResR.string.phone_gestures_steps_honor)),
		HUAWEI("Huawei", setOf("huawei"), screenshot(ResR.string.phone_gestures_steps_huawei)),
		MOTOROLA("Motorola", setOf("motorola"), screenshot(ResR.string.phone_gestures_steps_motorola)),
		REALME("realme", setOf("realme"), screenshot(ResR.string.phone_gestures_steps_realme)),
		VIVO("vivo", setOf("vivo", "iqoo"), screenshot(ResR.string.phone_gestures_steps_vivo)),
		XIAOMI("Xiaomi", setOf("xiaomi", "redmi", "poco"), screenshot(ResR.string.phone_gestures_steps_xiaomi)),
		;

		companion object {
			/**
			 * The maker of this phone, or null when it is not known for three-finger gestures. The brand first: one
			 * company can make the phones of another brand, with other settings.
			 */
			fun ofThisPhone(): Maker? =
				listOf(Build.BRAND, Build.MANUFACTURER).firstNotNullOfOrNull { name ->
					entries.firstOrNull { name.orEmpty().lowercase() in it.brands }
				}
		}
	}

	/**
	 * Keeps what a three-finger tap on this phone showed: that the phone [took] the touch away, or did not. A
	 * failure to keep it must not stop a rehearsal.
	 */
	internal fun record(took: Boolean) {
		runCatching { InstantHide.state.threeFingerTap = if (took) SecurityPreferences.TAP_TAKEN else SecurityPreferences.TAP_LEFT }
			.onFailure { e -> Log.w(TAG, "Failed to keep what the three-finger tap showed", e) }
	}

	private val lastTap: Int
		get() =
			runCatching { InstantHide.state.threeFingerTap }
				.onFailure { e -> Log.w(TAG, "Failed to read what the last three-finger tap showed", e) }
				.getOrDefault(SecurityPreferences.TAP_NOT_SEEN)

	/** Whether this phone took the last rehearsed or checked tap away. */
	val tookLastTap: Boolean get() = lastTap == SecurityPreferences.TAP_TAKEN

	fun status(context: Context): Status {
		val maker = Maker.ofThisPhone()
		val switchOn = maker?.fixes.orEmpty().any { it.read(context) == Switches.ON }
		return when (lastTap) {
			SecurityPreferences.TAP_TAKEN -> {
				Status.TAKES
			}

			// A switch turned on since that tap.
			SecurityPreferences.TAP_LEFT -> {
				if (switchOn) Status.MAY_TAKE else Status.LEAVES
			}

			else -> {
				when {
					switchOn -> Status.TAKES
					maker != null -> Status.MAY_TAKE
					else -> Status.UNKNOWN
				}
			}
		}
	}

	// A maker's own setting, -1 when the phone has none or Android refuses the read: that says nothing about a switch.
	private fun setting(
		context: Context,
		name: String,
	): Int =
		listOf<(ContentResolver, String, Int) -> Int>(Settings.System::getInt, Settings.Secure::getInt)
			.map { read -> runCatching { read(context.contentResolver, name, -1) }.getOrDefault(-1) }
			.max()
}
