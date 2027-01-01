package org.appdevforall.codeonthego.utils

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ReplacementSpan
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.content.res.AppCompatResources
import kotlin.math.roundToInt

/** The text of [text], formatted with [formatArgs] if there are any, with [icon] drawn in place of its `^1`, in the size and color of the text. */
fun Context.getTextWithIcon(
	@StringRes text: Int,
	@DrawableRes icon: Int,
	vararg formatArgs: Any,
): CharSequence {
	val drawable = checkNotNull(AppCompatResources.getDrawable(this, icon)).mutate()
	// A space, so that TalkBack reads only the words. No-break: Android does not draw a plain space
	// that ends a wrapped line.
	val image = SpannableString("\u00A0")
	image.setSpan(TextIconSpan(drawable), 0, image.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
	val template = if (formatArgs.isEmpty()) getText(text) else getString(text, *formatArgs)
	return TextUtils.expandTemplate(template, image)
}

// Not ImageSpan: it has a fixed size and color, and a toast's text color is not known here.
internal class TextIconSpan(
	private val drawable: Drawable,
) : ReplacementSpan() {
	override fun getSize(
		paint: Paint,
		text: CharSequence?,
		start: Int,
		end: Int,
		fm: Paint.FontMetricsInt?,
	): Int {
		// Without this, a line that holds only the icon has no height.
		fm?.let(paint::getFontMetricsInt)
		return sizeFor(paint)
	}

	override fun draw(
		canvas: Canvas,
		text: CharSequence?,
		start: Int,
		end: Int,
		x: Float,
		top: Int,
		y: Int,
		bottom: Int,
		paint: Paint,
	) {
		val size = sizeFor(paint)
		val left = x.roundToInt()
		val middle = y + ((paint.ascent() + paint.descent()) / 2).roundToInt()
		drawable.setBounds(left, middle - size / 2, left + size, middle - size / 2 + size)
		drawable.setTint(paint.color)
		drawable.draw(canvas)
	}

	private fun sizeFor(paint: Paint) = (paint.descent() - paint.ascent()).roundToInt()
}
