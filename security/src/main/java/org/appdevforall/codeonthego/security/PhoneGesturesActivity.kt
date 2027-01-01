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
import android.os.Bundle
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.addCallback
import androidx.annotation.ColorRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.text.HtmlCompat
import androidx.core.text.getSpans
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import com.google.android.material.appbar.MaterialToolbar
import org.appdevforall.codeonthego.resources.R as ResR

/**
 * Tells the user what this phone's own three-finger gestures do to Instant Hide, tests whether this phone has the
 * problem, and says how to turn the gestures off (ADFA-6510). Opened from the Security page, and after a rehearsal that
 * found the problem.
 *
 * Each page asks for one thing, and each trip to the phone's settings is a page of its own: the settings cover the
 * app, so the user must remember the steps. Back from there, the app reads the switches and says whether the step
 * is finished, so nothing about a step is stored.
 *
 * The test is the real three-finger tap, seen by the real detector, so its answer holds for Instant Hide. It is
 * [InstantHide.GesturesExempt]: the tap hides nothing here.
 */
class PhoneGesturesActivity :
	AppCompatActivity(),
	InstantHide.GesturesExempt {
	/** Whether the user went to the phone's settings from this page. [AGAIN]: and then asked for the steps again. */
	private enum class Trip { NOT_YET, BACK, AGAIN }

	private enum class Outcome { NONE, NOT_SEEN, FAILED, PASSED }

	private val maker = PhoneGestures.Maker.ofThisPhone()
	private val fixes = maker?.fixes ?: listOf(PhoneGestures.SEARCH)

	/** The pages up to the one on screen: a place in [fixes], or [INTRO], [TEST] or [SEARCH]. */
	private var pages = arrayListOf<Int>()
	private var trip = Trip.NOT_YET
	private var outcome = Outcome.NONE

	private var mostFingers = 0
	private var detected = false
	private lateinit var detector: GestureDetectorHelper.ThreeFingerTapDetector

	private val page: Int get() = pages.last()

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		setContentView(R.layout.activity_phone_gestures)
		findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
		onBackPressedDispatcher.addCallback(this) { back() }
		detector =
			GestureDetectorHelper.ThreeFingerTapDetector(this) {
				detected = true
				PhoneGestures.record(detector.taken)
				outcome = if (detector.taken) Outcome.FAILED else Outcome.PASSED
				show()
			}
		pages = savedInstanceState?.getIntegerArrayList(PAGES) ?: arrayListOf(firstPage())
		trip = Trip.entries[savedInstanceState?.getInt(TRIP) ?: 0]
		outcome = Outcome.entries[savedInstanceState?.getInt(OUTCOME) ?: 0]
	}

	override fun onSaveInstanceState(outState: Bundle) {
		super.onSaveInstanceState(outState)
		outState.putIntegerArrayList(PAGES, pages)
		outState.putInt(TRIP, trip.ordinal)
		outState.putInt(OUTCOME, outcome.ordinal)
	}

	/** Also back from the phone's settings, where a switch may have changed. */
	override fun onResume() {
		super.onResume()
		show()
	}

	/** Once the window is laid out, the page knows whether the phone has a Back button. */
	override fun onAttachedToWindow() {
		super.onAttachedToWindow()
		window.decorView.post(::show)
	}

	private fun firstPage(): Int = if (PhoneGestures.status(this) == PhoneGestures.Status.LEAVES) TEST else INTRO

	private fun open(next: Int) {
		pages.add(next)
		newPage()
	}

	private fun back() {
		if (pages.size == 1 || outcome == Outcome.PASSED) {
			finish()
		} else {
			pages.removeAt(pages.lastIndex)
			newPage()
		}
	}

	private fun newPage() {
		trip = Trip.NOT_YET
		outcome = Outcome.NONE
		show()
		findViewById<View>(R.id.scroll).scrollTo(0, 0)
	}

	private fun show() {
		showStep()
		status(null)
		showPicture(null)
		showWayBack(false)
		findViewById<View>(R.id.test_box).isVisible = false
		button(R.id.secondary, null)
		when (page) {
			INTRO -> showIntro()
			TEST -> showTest()
			SEARCH -> showFix(PhoneGestures.SEARCH)
			else -> showFix(fixes[page])
		}
	}

	/** "Step 1 of 3", once the user is at the steps: one for each fix, and the test. */
	private fun showStep() {
		val number =
			when {
				page in fixes.indices -> page + 1
				page == TEST && pages.any { it in fixes.indices } -> fixes.size + 1
				else -> null
			}
		findViewById<TextView>(R.id.step).apply {
			isVisible = number != null
			text = number?.let { getString(ResR.string.phone_gestures_step, it, fixes.size + 1) }
		}
	}

	private fun showIntro() {
		title(ResR.string.phone_gestures_title)
		val takes = PhoneGestures.status(this) == PhoneGestures.Status.TAKES
		val start = if (takes) ResR.string.phone_gestures_problem_takes else ResR.string.phone_gestures_problem_may
		text(TextUtils.concat(redWhereBold(start), " ", getString(ResR.string.phone_gestures_problem)))
		if (takes) {
			button(R.id.primary, ResR.string.phone_gestures_fix) { open(0) }
		} else {
			button(R.id.primary, ResR.string.phone_gestures_test_title) { open(TEST) }
		}
	}

	private fun showTest() {
		title(ResR.string.phone_gestures_test_title)
		button(R.id.primary, null)
		when (outcome) {
			Outcome.PASSED -> {
				status(ResR.string.phone_gestures_test_passed, R.color.success_green)
				text(getString(ResR.string.phone_gestures_test_passed_text))
				button(R.id.primary, ResR.string.phone_gestures_done) { finish() }
			}

			Outcome.FAILED -> {
				text(null)
				if (pages.any { it in fixes.indices }) {
					status(ResR.string.phone_gestures_test_failed_again)
					button(R.id.primary, ResR.string.phone_gestures_steps_again) { open(firstOpenFix()) }
				} else {
					status(ResR.string.phone_gestures_test_failed)
					button(R.id.primary, ResR.string.phone_gestures_fix) { open(0) }
				}
			}

			Outcome.NONE, Outcome.NOT_SEEN -> {
				text(getString(ResR.string.phone_gestures_test_text))
				findViewById<View>(R.id.test_box).isVisible = true
				if (outcome == Outcome.NOT_SEEN) {
					status(ResR.string.phone_gestures_test_not_seen)
					// A phone can also keep the third finger for itself each time.
					button(R.id.secondary, ResR.string.phone_gestures_fix) { open(firstOpenFix()) }
				}
			}
		}
	}

	/** The first fix that is not known to be done. When all are, some gesture of another name is on. */
	private fun firstOpenFix(): Int = fixes.indexOfFirst { it.read(this) != PhoneGestures.Switches.OFF }.takeIf { it >= 0 } ?: SEARCH

	private fun showFix(fix: PhoneGestures.Fix) {
		title(fix.title)
		val switches = fix.read(this)
		when {
			switches == PhoneGestures.Switches.OFF -> {
				status(ResR.string.phone_gestures_off, R.color.success_green)
				text(null)
				button(R.id.primary, ResR.string.phone_gestures_next) { open(afterFix()) }
			}

			switches == PhoneGestures.Switches.UNKNOWN && trip == Trip.BACK -> {
				text(getString(ResR.string.phone_gestures_ask))
				button(R.id.primary, ResR.string.phone_gestures_ask_yes) { open(afterFix()) }
				button(R.id.secondary, ResR.string.phone_gestures_ask_no) {
					trip = Trip.AGAIN
					show()
				}
			}

			else -> {
				showSteps(fix)
			}
		}
	}

	/** A search belongs to the step it was opened from, so the step after that one is next. */
	private fun afterFix(): Int {
		val last = pages.lastOrNull { it in fixes.indices } ?: return TEST
		return if (last < fixes.lastIndex) last + 1 else TEST
	}

	private fun showSteps(fix: PhoneGestures.Fix) {
		val search = fix === PhoneGestures.SEARCH
		if (trip == Trip.BACK) status(ResR.string.phone_gestures_still_on)
		text(
			listOfNotNull(
				getString(ResR.string.phone_gestures_steps, getString(fix.steps)),
				maker?.let { getString(ResR.string.phone_gestures_steps_untested, it.label) }.takeUnless { fix.tried || search },
				getString(ResR.string.phone_gestures_give_up).takeIf { search && trip == Trip.AGAIN },
			).joinToString("\n\n"),
		)
		showPicture(fix.picture)
		showWayBack(true)
		button(R.id.primary, ResR.string.phone_gestures_open_settings) {
			// Shown when the user comes back.
			runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
				.onSuccess { trip = Trip.BACK }
				.onFailure { e -> Log.w(TAG, "Failed to open the phone's settings", e) }
		}
		if (trip == Trip.NOT_YET) return
		if (search) {
			val next = afterFix()
			val label = if (next == TEST) ResR.string.phone_gestures_test_title else ResR.string.phone_gestures_next
			button(R.id.secondary, label) { open(next) }
		} else {
			button(R.id.secondary, ResR.string.phone_gestures_cannot_find) { open(SEARCH) }
		}
	}

	private fun showPicture(picture: Int?) {
		findViewById<ImageView>(R.id.picture).apply {
			isVisible = picture != null
			setImageResource(picture ?: 0)
		}
	}

	/** Says how to come back from the phone's settings. The picture is for a user who did not do that yet, and leaves room after. */
	private fun showWayBack(shown: Boolean) {
		val swipe = BackButton.isSwipe(this, ViewCompat.getRootWindowInsets(window.decorView))
		val right = BackButton.isOnTheRight
		findViewById<TextView>(R.id.way_back).apply {
			isVisible = shown
			setText(if (swipe) ResR.string.phone_gestures_way_back_swipe else ResR.string.phone_gestures_way_back)
		}
		val picture = shown && trip == Trip.NOT_YET
		findViewById<View>(R.id.back_swipe).isVisible = picture && swipe
		findViewById<View>(R.id.back_button).apply {
			isVisible = picture && !swipe
			layoutDirection = if (right) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
		}
		// As the makers that have Back there draw them.
		findViewById<ImageView>(R.id.nav_home).setImageResource(if (right) R.drawable.nav_square else R.drawable.nav_circle)
		findViewById<ImageView>(R.id.nav_recents).setImageResource(if (right) R.drawable.nav_lines else R.drawable.nav_square)
	}

	private fun title(
		@StringRes title: Int,
	) = findViewById<TextView>(R.id.title).setText(title)

	private fun text(text: CharSequence?) {
		findViewById<TextView>(R.id.text).apply {
			isVisible = text != null
			this.text = text
		}
	}

	private fun status(
		@StringRes status: Int?,
		@ColorRes color: Int = ResR.color.security_warning,
	) {
		findViewById<TextView>(R.id.status).apply {
			isVisible = status != null
			text = status?.let(::getString)
			setTextColor(ContextCompat.getColor(context, color))
		}
	}

	private fun button(
		id: Int,
		@StringRes label: Int?,
		onClick: () -> Unit = {},
	) {
		findViewById<Button>(id).apply {
			isVisible = label != null
			text = label?.let(::getString)
			setOnClickListener { onClick() }
		}
	}

	private fun redWhereBold(
		@StringRes text: Int,
	): CharSequence {
		val styled = SpannableString(HtmlCompat.fromHtml(getString(text), HtmlCompat.FROM_HTML_MODE_COMPACT).trim())
		for (bold in styled.getSpans<StyleSpan>()) {
			val red = ForegroundColorSpan(ContextCompat.getColor(this, ResR.color.security_warning))
			styled.setSpan(red, styled.getSpanStart(bold), styled.getSpanEnd(bold), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
		}
		return styled
	}

	/** During the test, the whole page is the box: a finger beside it counts too. */
	override fun dispatchTouchEvent(event: MotionEvent): Boolean {
		if (page != TEST || outcome == Outcome.PASSED || outcome == Outcome.FAILED) return super.dispatchTouchEvent(event)
		if (event.actionMasked == MotionEvent.ACTION_DOWN) {
			mostFingers = 0
			detected = false
		}
		mostFingers = maxOf(mostFingers, event.pointerCount)
		detector.onTouchEvent(event)
		val over = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
		if (over && !detected && mostFingers > 1) {
			outcome = Outcome.NOT_SEEN
			show()
			findViewById<View>(R.id.scroll).scrollTo(0, 0)
		}
		if (mostFingers < 2) return super.dispatchTouchEvent(event)
		// One of the fingers can land on a button, and must not press it.
		if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && event.pointerCount == 2) {
			val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
			super.dispatchTouchEvent(cancel)
			cancel.recycle()
		}
		return true
	}

	companion object {
		private const val TAG = "PhoneGesturesActivity"

		private const val INTRO = -1
		private const val TEST = -2
		private const val SEARCH = -3

		private const val PAGES = "pages"
		private const val TRIP = "trip"
		private const val OUTCOME = "outcome"
	}
}
