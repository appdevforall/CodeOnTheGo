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

package org.appdevforall.codeonthego.editor.ui;

import static android.view.View.MeasureSpec.AT_MOST;
import static android.view.View.MeasureSpec.makeMeasureSpec;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.annotation.NonNull;
import io.github.rosemoe.sora.widget.base.EditorPopupWindow;
import org.appdevforall.codeonthego.resources.R;
import org.appdevforall.codeonthego.utils.ContextUtilsKt;

/**
 * An {@link EditorPopupWindow} implementation which shows only a single textview.
 *
 * @author Akash Yadav
 */
public abstract class BaseEditorWindow extends AbstractPopupWindow {

	private static int getFeatureFlags() {
		return FEATURE_SCROLL_AS_CONTENT | FEATURE_SHOW_OUTSIDE_VIEW_ALLOWED;
	}

	protected final TextView text;
	protected final ScrollView scrollView;

	/**
	 * Create a popup window for editor
	 *
	 * @param editor
	 *            The editor
	 * @see #FEATURE_SCROLL_AS_CONTENT
	 * @see #FEATURE_SHOW_OUTSIDE_VIEW_ALLOWED
	 * @see #FEATURE_HIDE_WHEN_FAST_SCROLL
	 */
	public BaseEditorWindow(@NonNull IDEEditor editor) {
		super(editor, getFeatureFlags());

		this.text = onCreateTextView(editor);
		this.scrollView = onCreateContentView(editor.getContext());
		setContentView(this.scrollView);
	}

	public void displayWindow() {
		final var dp16 = ContextUtilsKt.dpToPx(getEditor().getContext(), 16f);
		final int width = getEditor().getWidth() - dp16;
		final int height = getEditor().getHeight() / 2;
		final var widthMeasureSpec = makeMeasureSpec(width, AT_MOST);
		final var heightMeasureSpec = makeMeasureSpec(height, AT_MOST);
		this.scrollView.scrollTo(0, 0);
		this.getRootView().measure(widthMeasureSpec, heightMeasureSpec);
		this.setSize(this.getRootView().getMeasuredWidth(), this.getRootView().getMeasuredHeight());

		final var line = getEditor().getCursor().getLeftLine();
		final var column = getEditor().getCursor().getLeftColumn();
		int x = (int) ((getEditor().getOffset(line, column) - (getWidth() / 2)));
		int y = (int) (getEditor().getRowHeight() * line) - getEditor().getOffsetY() - getHeight() - 5;
		setLocationAbsolutely(x, y);
		show();
	}

	@NonNull
	@Override
	public IDEEditor getEditor() {
		return (IDEEditor) super.getEditor();
	}

	protected Drawable createBackground(final Context context) {
		GradientDrawable background = new GradientDrawable();
		background.setShape(GradientDrawable.RECTANGLE);
		background.setColor(ContextUtilsKt.resolveAttr(context, R.attr.colorSurface));
		background.setStroke(ContextUtilsKt.dpToPx(context, 1f), ContextUtilsKt.resolveAttr(context, R.attr.colorOutline));
		background.setCornerRadius(8);
		return background;
	}

	protected View getRootView() {
		return this.scrollView;
	}

	protected ScrollView onCreateContentView(@NonNull Context context) {
		final var dp4 = ContextUtilsKt.dpToPx(context, 4);
		final var dp8 = dp4 * 2;

		final var scrollView = new ScrollView(context);
		scrollView.setBackground(createBackground(context));
		scrollView.setPaddingRelative(dp8, dp4, dp8, dp4);
		scrollView.addView(this.text);
		return scrollView;
	}

	protected TextView onCreateTextView(@NonNull IDEEditor editor) {
		final var context = editor.getContext();

		final var text = new TextView(context);
		text.setTextColor(ContextUtilsKt.resolveAttr(context, R.attr.colorOnPrimaryContainer));
		text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
		text.setClickable(false);
		text.setFocusable(false);
		text.setLayoutParams(
				new ViewGroup.LayoutParams(
						ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		return text;
	}
}
