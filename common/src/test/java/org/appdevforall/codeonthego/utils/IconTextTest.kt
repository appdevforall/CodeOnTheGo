package org.appdevforall.codeonthego.utils

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.text.Spanned
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.View.MeasureSpec
import android.widget.TextView
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.resources.R
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

/** The messages that tell the user to tap Debug show its icon (ADFA-7758). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IconTextTest {
	private val context =
		ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_AndroidIDE)

	private val messages =
		listOf(R.string.debug_err_editor_closed, R.string.debug_err_stopped_while_starting, R.string.debugger_state_detached)

	@Test
	fun everyMessageShowsTheIconInPlaceOfItsMarker() {
		for (id in messages) {
			val text = context.getTextWithIcon(id, R.drawable.ic_db_startdebugger) as Spanned
			assertThat(text.toString()).doesNotContain("^")
			assertThat(text.getSpans(0, text.length, TextIconSpan::class.java)).hasLength(1)
		}
	}

	@Test
	fun theAppNameIsFilledInBesideTheIcon() {
		val text = context.getTextWithIcon(R.string.debug_err_editor_closed, R.drawable.ic_db_startdebugger, "My IDE") as Spanned
		assertThat(text.toString()).isEqualTo("My IDE closed its editor to save memory. Open My IDE and tap Debug\u00A0\u00A0.")
		assertThat(text.getSpans(0, text.length, TextIconSpan::class.java)).hasLength(1)
	}

	@Test
	fun theIconHasTheColorAndSizeOfTheText() {
		val text = context.getTextWithIcon(R.string.debug_err_editor_closed, R.drawable.ic_db_startdebugger) as Spanned
		val span = text.getSpans(0, text.length, TextIconSpan::class.java).single()
		val onlyIcon = text.subSequence(text.getSpanStart(span), text.getSpanEnd(span))

		val small = draw(onlyIcon, 20f)
		val large = draw(onlyIcon, 40f)

		assertThat(redPixels(small)).isGreaterThan(0)
		assertThat(large.width).isGreaterThan(small.width * 3 / 2)
		assertThat(redPixels(large)).isGreaterThan(redPixels(small) * 2)
	}

	/** At font scale 2.0 the Debug tab's hint wraps right after the icon. */
	@Test
	fun theIconIsDrawnWhenTheLineWrapsRightAfterIt() {
		val text = context.getTextWithIcon(R.string.debugger_state_detached, R.drawable.ic_db_startdebugger) as Spanned
		val span = text.getSpans(0, text.length, TextIconSpan::class.java).single()
		val fromIcon = text.subSequence(text.getSpanStart(span), text.length)
		val iconSize = draw(fromIcon.subSequence(0, 1), 40f)

		val wrapped = draw(fromIcon, 40f, width = iconSize.width + 10)

		val firstLine = Bitmap.createBitmap(wrapped, 0, 0, wrapped.width, iconSize.height)
		assertThat(redPixels(firstLine)).isAtLeast(redPixels(iconSize) / 2)
	}

	private fun draw(
		text: CharSequence,
		size: Float,
		width: Int? = null,
	): Bitmap {
		val view = TextView(context)
		view.setTextColor(Color.RED)
		view.setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
		view.text = text
		val any = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
		view.measure(width?.let { MeasureSpec.makeMeasureSpec(it, MeasureSpec.EXACTLY) } ?: any, any)
		view.layout(0, 0, view.measuredWidth, view.measuredHeight)
		return Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
	}

	private fun redPixels(bitmap: Bitmap): Int {
		val pixels = IntArray(bitmap.width * bitmap.height)
		bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
		return pixels.count { it == Color.RED }
	}
}
