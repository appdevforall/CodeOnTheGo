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

import android.content.Context
import android.os.Build
import android.provider.Settings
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
	enum class Status {
		/** This phone takes the touch away: a three-finger tap here showed it, or its switch is on. */
		TAKES,

		/** Phones of this maker have such a gesture. */
		MAY_TAKE,

		/** The last three-finger tap here stayed with the app. */
		LEAVES,
		UNKNOWN,
	}

	/** A picture of the page with the switches to turn off, taken on a phone of the maker. */
	class Picture(
		@param:DrawableRes val image: Int,
		@param:StringRes val caption: Int,
	)

	/**
	 * A maker whose phones have three-finger gestures. OPPO and OnePlus were seen to take the touch, on a CPH2471
	 * with ColorOS 12.1 and a 6T with OxygenOS 11, and their steps come from those phones. The others' come from
	 * help pages.
	 *
	 * @param brands what [Build.MANUFACTURER] or [Build.BRAND] says, in lower case.
	 * @param switches system settings that are 1 while a three-finger gesture is on.
	 */
	enum class Maker(
		val label: String,
		private val brands: Set<String>,
		@param:StringRes val steps: Int,
		val tested: Boolean = false,
		val switches: List<String> = emptyList(),
		val pictures: List<Picture> = emptyList(),
	) {
		OPPO(
			"OPPO",
			setOf("oppo"),
			ResR.string.phone_gestures_steps_oppo,
			tested = true,
			switches = listOf("oplus_customize_smart_apperceive_screen_capture", "oplus_customize_screenshot_enable_area_screenshot"),
			pictures =
				listOf(
					Picture(R.drawable.three_finger_oppo_screenshot, ResR.string.phone_gestures_picture_oppo_screenshot),
					Picture(R.drawable.three_finger_oppo_split_screen, ResR.string.phone_gestures_picture_oppo_split),
				),
		),
		ONEPLUS(
			"OnePlus",
			setOf("oneplus"),
			ResR.string.phone_gestures_steps_oneplus,
			tested = true,
			switches = listOf("oem_acc_sensor_three_finger"),
			pictures = listOf(Picture(R.drawable.three_finger_oneplus, ResR.string.phone_gestures_picture_oneplus)),
		),
		HONOR("Honor", setOf("honor"), ResR.string.phone_gestures_steps_honor),
		HUAWEI("Huawei", setOf("huawei"), ResR.string.phone_gestures_steps_huawei),
		MOTOROLA("Motorola", setOf("motorola"), ResR.string.phone_gestures_steps_motorola),
		REALME("realme", setOf("realme"), ResR.string.phone_gestures_steps_realme),
		VIVO("vivo", setOf("vivo", "iqoo"), ResR.string.phone_gestures_steps_vivo),
		XIAOMI("Xiaomi", setOf("xiaomi", "redmi", "poco"), ResR.string.phone_gestures_steps_xiaomi),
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
	}

	private val lastTap: Int get() = runCatching { InstantHide.state.threeFingerTap }.getOrDefault(SecurityPreferences.TAP_NOT_SEEN)

	/** Whether this phone took the last rehearsed or checked tap away. */
	val tookLastTap: Boolean get() = lastTap == SecurityPreferences.TAP_TAKEN

	fun status(context: Context): Status {
		val maker = Maker.ofThisPhone()
		val switchOn = maker?.switches.orEmpty().any { isOn(context, it) }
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

	// A maker's own setting: Android may refuse the read, and that says nothing about the switch.
	private fun isOn(
		context: Context,
		setting: String,
	): Boolean = runCatching { Settings.System.getInt(context.contentResolver, setting, 0) == 1 }.getOrDefault(false)
}
