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

import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.LayoutRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.android.material.appbar.MaterialToolbar
import org.appdevforall.codeonthego.resources.R as ResR

/**
 * Tells the user what this phone's own three-finger gestures do to Instant Hide, checks whether this phone has
 * the problem, and says how to turn the gestures off (ADFA-6510). Opened from the Security page. The check is
 * the real three-finger tap, seen by the real detector, so its answer holds for Instant Hide. It is
 * [InstantHide.GesturesExempt]: the tap hides nothing here.
 */
class PhoneGesturesActivity :
	AppCompatActivity(),
	InstantHide.GesturesExempt {
	private lateinit var status: TextView
	private lateinit var result: TextView
	private val maker = PhoneGestures.Maker.ofThisPhone()

	private var mostFingers = 0
	private var detected = false
	private lateinit var detector: GestureDetectorHelper.ThreeFingerTapDetector

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		setContentView(R.layout.activity_phone_gestures)
		findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
		status = findViewById(R.id.status)
		result = findViewById(R.id.check_result)
		detector =
			GestureDetectorHelper.ThreeFingerTapDetector(this) {
				detected = true
				PhoneGestures.record(detector.taken)
				showStatus()
				showResult(
					if (detector.taken) ResR.string.phone_gestures_check_taken else ResR.string.phone_gestures_check_left,
					if (detector.taken) ResR.color.security_warning else R.color.success_green,
				)
			}
		showSteps()
		findViewById<View>(R.id.open_settings).setOnClickListener {
			runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
		}
		val more = findViewById<View>(R.id.more)
		val details = findViewById<LinearLayout>(R.id.details)
		more.setOnClickListener {
			showDetails(details)
			more.isVisible = false
		}
		// Rotated, or its font size changed, with the details open.
		if (savedInstanceState?.getBoolean(DETAILS_OPEN) == true) more.performClick()
	}

	override fun onSaveInstanceState(outState: Bundle) {
		super.onSaveInstanceState(outState)
		outState.putBoolean(DETAILS_OPEN, findViewById<View>(R.id.details).isVisible)
	}

	override fun onResume() {
		super.onResume()
		showStatus()
	}

	/** The whole page is the check: a finger beside the box counts too. */
	override fun dispatchTouchEvent(event: MotionEvent): Boolean {
		if (event.actionMasked == MotionEvent.ACTION_DOWN) {
			mostFingers = 0
			detected = false
		}
		mostFingers = maxOf(mostFingers, event.pointerCount)
		detector.onTouchEvent(event)
		val over = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
		if (over && !detected && mostFingers > 1) {
			showResult(ResR.string.phone_gestures_check_not_seen, ResR.color.security_warning)
		}
		return super.dispatchTouchEvent(event)
	}

	private fun showStatus() {
		val found = PhoneGestures.status(this)
		status.setTextColor(
			ContextCompat.getColor(this, if (found == PhoneGestures.Status.LEAVES) R.color.success_green else ResR.color.security_warning),
		)
		status.text =
			when (found) {
				PhoneGestures.Status.TAKES -> getString(ResR.string.phone_gestures_status_takes)
				PhoneGestures.Status.MAY_TAKE -> getString(ResR.string.phone_gestures_status_may, maker?.label.orEmpty())
				PhoneGestures.Status.LEAVES -> getString(ResR.string.phone_gestures_status_leaves)
				PhoneGestures.Status.UNKNOWN -> getString(ResR.string.phone_gestures_status_unknown)
			}
	}

	private fun showResult(
		@StringRes text: Int,
		color: Int,
	) {
		result.setText(text)
		result.setTextColor(ContextCompat.getColor(this, color))
		result.isVisible = true
		// Below the box, which can fill the rest of the screen. After the layout that makes room for it.
		result.post { result.requestRectangleOnScreen(Rect(0, 0, result.width, result.height)) }
	}

	private fun showSteps() {
		findViewById<TextView>(R.id.steps).text =
			when {
				maker == null -> getString(ResR.string.phone_gestures_steps_other)
				maker.tested -> getString(maker.steps)
				else -> getString(maker.steps) + "\n\n" + getString(ResR.string.phone_gestures_steps_untested, maker.label)
			}
	}

	/** The pictures, this phone's maker first, then the steps for the other makers. */
	private fun showDetails(details: LinearLayout) {
		val makers = PhoneGestures.Maker.entries.sortedByDescending { it == maker }
		add<TextView>(details, R.layout.item_phone_gestures_text).setText(ResR.string.phone_gestures_pictures)
		for (picture in makers.flatMap { it.pictures }) {
			val caption = getString(picture.caption)
			add<TextView>(details, R.layout.item_phone_gestures_caption).text = caption
			add<ImageView>(details, R.layout.item_phone_gestures_picture).apply {
				setImageResource(picture.image)
				contentDescription = caption
			}
		}
		add<TextView>(details, R.layout.item_phone_gestures_heading).setText(ResR.string.phone_gestures_other_phones)
		add<TextView>(details, R.layout.item_phone_gestures_text).setText(ResR.string.phone_gestures_steps_untested_others)
		for (other in makers - setOfNotNull(maker)) {
			add<TextView>(details, R.layout.item_phone_gestures_caption).text = other.label
			add<TextView>(details, R.layout.item_phone_gestures_text).setText(other.steps)
		}
		details.isVisible = true
	}

	private fun <T : View> add(
		parent: ViewGroup,
		@LayoutRes layout: Int,
	): T {
		@Suppress("UNCHECKED_CAST")
		val view = LayoutInflater.from(this).inflate(layout, parent, false) as T
		parent.addView(view)
		return view
	}

	private companion object {
		const val DETAILS_OPEN = "details_open"
	}
}
