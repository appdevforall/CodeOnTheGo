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
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.core.graphics.Insets;
import androidx.core.math.MathUtils;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import io.github.rosemoe.sora.event.ScrollEvent;
import org.appdevforall.codeonthego.resources.R;
import org.appdevforall.codeonthego.utils.ContextUtilsKt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A box over the editor which shows only a single textview, and moves with the text as it scrolls.
 *
 * It is a view in the editor's own window, not a popup. A popup is a window of its own, whose touches Instant Hide and Instant Wipe do not see: a three-finger tap or a circle that started on one did nothing (ADFA-6510).
 *
 * @author Akash Yadav
 */
public abstract class BaseEditorWindow {

	private static final Logger LOG = LoggerFactory.getLogger(BaseEditorWindow.class);

	private final IDEEditor editor;
	// Where the box is in the editor's content, which scrolls.
	private int contentX;
	private int contentY;

	protected final TextView text;
	protected final ScrollView scrollView;

	/**
	 * Create a box for editor
	 *
	 * @param editor
	 *            The editor
	 */
	public BaseEditorWindow(@NonNull IDEEditor editor) {
		this.editor = editor;
		this.text = onCreateTextView(editor);
		this.scrollView = onCreateContentView(editor.getContext());
		editor.subscribeEvent(ScrollEvent.class, (event, unsubscribe) -> place());
		editor.addOnLayoutChangeListener(
				(v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
					if (isShowing() && (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom)) {
						// Later: Android is still laying out the views the box is one of.
						this.scrollView.post(this::refit);
					}
				});
		editor.addOnAttachStateChangeListener(
				new View.OnAttachStateChangeListener() {
					@Override
					public void onViewAttachedToWindow(@NonNull View v) {}

					@Override
					public void onViewDetachedFromWindow(@NonNull View v) {
						if (!isShowing()) {
							return;
						}
						// Later: when the whole window closes, Android is going through the views the box is one of.
						scrollView.post(
								() -> {
									if (!getEditor().isAttachedToWindow() || getEditor().getRootView() != scrollView.getRootView()) {
										dismiss();
									}
								});
					}
				});
	}

	public void dismiss() {
		if (this.scrollView.getParent() instanceof ViewGroup) {
			((ViewGroup) this.scrollView.getParent()).removeView(this.scrollView);
		}
	}

	public void displayWindow() {
		this.scrollView.scrollTo(0, 0);
		measure();
		show();
	}

	@NonNull
	public IDEEditor getEditor() {
		return this.editor;
	}

	public boolean isShowing() {
		return this.scrollView.getParent() != null;
	}

	protected Drawable createBackground(final Context context) {
		GradientDrawable background = new GradientDrawable();
		background.setShape(GradientDrawable.RECTANGLE);
		background.setColor(ContextUtilsKt.resolveAttr(context, R.attr.colorSurface));
		background.setStroke(ContextUtilsKt.dpToPx(context, 1f), ContextUtilsKt.resolveAttr(context, R.attr.colorOutline));
		background.setCornerRadius(8);
		return background;
	}

	protected ScrollView onCreateContentView(@NonNull Context context) {
		final var dp4 = ContextUtilsKt.dpToPx(context, 4);
		final var dp8 = dp4 * 2;

		final var scrollView = new ScrollView(context);
		scrollView.setBackground(createBackground(context));
		scrollView.setPaddingRelative(dp8, dp4, dp8, dp4);
		scrollView.addView(this.text);
		// Keyboard focus stays in the editor.
		scrollView.setFocusable(false);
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

	/** Sets the size of the box, and its place in the text, from the size of the editor. */
	private void measure() {
		final var dp16 = ContextUtilsKt.dpToPx(getEditor().getContext(), 16f);
		final int width = getEditor().getWidth() - dp16;
		final int height = getEditor().getHeight() / 2;
		final var widthMeasureSpec = makeMeasureSpec(width, AT_MOST);
		final var heightMeasureSpec = makeMeasureSpec(height, AT_MOST);
		this.scrollView.measure(widthMeasureSpec, heightMeasureSpec);

		final var line = getEditor().getCursor().getLeftLine();
		final var column = getEditor().getCursor().getLeftColumn();
		this.contentX = (int) getEditor().getOffset(line, column) - this.scrollView.getMeasuredWidth() / 2 + getEditor().getOffsetX();
		this.contentY = getEditor().getRowHeight() * line - this.scrollView.getMeasuredHeight() - 5;
	}

	/** Moves the box to its place in the text, or as near to it as the window and the system bars leave room for. */
	private void place() {
		if (!isShowing()) {
			return;
		}
		final var root = (View) this.scrollView.getParent();
		final var windowInsets = ViewCompat.getRootWindowInsets(root);
		final var bars = windowInsets == null
				? Insets.NONE
				: windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
		final var size = this.scrollView.getLayoutParams();
		final int[] editorAt = new int[2];
		getEditor().getLocationInWindow(editorAt);
		final int x = editorAt[0] + this.contentX - getEditor().getOffsetX();
		final int y = editorAt[1] + this.contentY - getEditor().getOffsetY();
		this.scrollView.setX(MathUtils.clamp(x, bars.left, Math.max(bars.left, root.getWidth() - bars.right - size.width)));
		this.scrollView.setY(MathUtils.clamp(y, bars.top, Math.max(bars.top, root.getHeight() - bars.bottom - size.height)));
	}

	/** For a window that was turned or resized, or made room for the keyboard. */
	private void refit() {
		if (!isShowing()) {
			return;
		}
		measure();
		final var size = this.scrollView.getLayoutParams();
		size.width = this.scrollView.getMeasuredWidth();
		size.height = this.scrollView.getMeasuredHeight();
		this.scrollView.setLayoutParams(size);
		place();
	}

	private void show() {
		getEditor().dismissPopupWindows();
		final View root = getEditor().getRootView();
		if (!getEditor().isAttachedToWindow() || !(root instanceof FrameLayout)) {
			LOG.error("Trying to show '{}' when editor is not attached to window", getClass().getName());
			return;
		}
		// Left, not start: place() counts from the left edge.
		((FrameLayout) root).addView(
				this.scrollView,
				new FrameLayout.LayoutParams(
						this.scrollView.getMeasuredWidth(), this.scrollView.getMeasuredHeight(), Gravity.TOP | Gravity.LEFT));
		place();
	}
}
