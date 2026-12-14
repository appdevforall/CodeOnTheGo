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

package org.appdevforall.codeonthego.resources;

import android.os.Bundle;
import android.view.View;
import android.view.inputmethod.CompletionInfo;
import android.view.inputmethod.CorrectionInfo;
import android.view.inputmethod.HandwritingGesture;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputContentInfo;
import android.view.inputmethod.TextAttribute;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import java.util.concurrent.Executor;
import java.util.function.IntConsumer;

/**
 * Reports soft-keyboard typing in a view that edits text through its own {@link InputConnection}
 * (the code editor, the terminal). That typing never reaches the activity window's callback, where
 * Instant Hide (ADFA-40) watches for input, so the view wraps its connection with {@link #wrap}.
 *
 * <p>
 * It lives here because this is the one module that the security module and both views depend on.
 * Only the view is reported, never the text.
 */
public final class ImeInput {

	private static Listener listener;

	/** Whether {@link #wrap} has wrapped a connection of {@code view}, so typing there is seen. */
	public static boolean isWatched(@NonNull View view) {
		return Boolean.TRUE.equals(view.getTag(R.id.ime_input_watched));
	}

	/** Set once, by Instant Hide; null stops the reports. Called on the main thread. */
	public static void setListener(@Nullable Listener listener) {
		ImeInput.listener = listener;
	}

	/**
	 * Returns {@code target}, wrapped so each edit the keyboard makes through it reports {@code view}. Reads,
	 * {@code finishComposingText} and {@code setComposingRegion} are not reported: keyboards send
	 * the last two on selection changes and focus loss. Nor is {@code sendKeyEvent}, which reaches
	 * the window's callback already.
	 */
	@Nullable
	public static InputConnection wrap(@NonNull View view, @Nullable InputConnection target) {
		if (target == null) {
			return null;
		}
		view.setTag(R.id.ime_input_watched, Boolean.TRUE);
		return new Wrapper(view, target);
	}

	private ImeInput() {
	}

	/** Receives the view the keyboard typed into. */
	public interface Listener {
		void onImeInput(@NonNull View view);
	}

	// Each overload is overridden on its own: the wrapper's newer overloads go straight to the target.
	private static final class Wrapper extends InputConnectionWrapper {

		private final View view;

		Wrapper(View view, InputConnection target) {
			super(target, true);
			this.view = view;
		}

		@Override
		public boolean commitCompletion(CompletionInfo text) {
			typed();
			return super.commitCompletion(text);
		}

		@Override
		public boolean commitContent(@NonNull InputContentInfo inputContentInfo, int flags, @Nullable Bundle opts) {
			typed();
			return super.commitContent(inputContentInfo, flags, opts);
		}

		@Override
		public boolean commitCorrection(CorrectionInfo correctionInfo) {
			typed();
			return super.commitCorrection(correctionInfo);
		}

		@Override
		public boolean commitText(CharSequence text, int newCursorPosition) {
			typed();
			return super.commitText(text, newCursorPosition);
		}

		@RequiresApi(33)
		@Override
		public boolean commitText(@NonNull CharSequence text, int newCursorPosition,
				@Nullable TextAttribute textAttribute) {
			typed();
			return super.commitText(text, newCursorPosition, textAttribute);
		}

		@Override
		public boolean deleteSurroundingText(int beforeLength, int afterLength) {
			typed();
			return super.deleteSurroundingText(beforeLength, afterLength);
		}

		@Override
		public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
			typed();
			return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength);
		}

		@Override
		public boolean performContextMenuAction(int id) {
			typed();
			return super.performContextMenuAction(id);
		}

		@Override
		public boolean performEditorAction(int editorAction) {
			typed();
			return super.performEditorAction(editorAction);
		}

		@RequiresApi(34)
		@Override
		public void performHandwritingGesture(@NonNull HandwritingGesture gesture, @Nullable Executor executor,
				@Nullable IntConsumer consumer) {
			typed();
			super.performHandwritingGesture(gesture, executor, consumer);
		}

		@RequiresApi(34)
		@Override
		public boolean replaceText(int start, int end, @NonNull CharSequence text, int newCursorPosition,
				@Nullable TextAttribute textAttribute) {
			typed();
			return super.replaceText(start, end, text, newCursorPosition, textAttribute);
		}

		@Override
		public boolean setComposingText(CharSequence text, int newCursorPosition) {
			typed();
			return super.setComposingText(text, newCursorPosition);
		}

		@RequiresApi(33)
		@Override
		public boolean setComposingText(@NonNull CharSequence text, int newCursorPosition,
				@Nullable TextAttribute textAttribute) {
			typed();
			return super.setComposingText(text, newCursorPosition, textAttribute);
		}

		@Override
		public boolean setSelection(int start, int end) {
			typed();
			return super.setSelection(start, end);
		}

		private void typed() {
			final Listener current = listener;
			if (current != null) {
				current.onImeInput(view);
			}
		}
	}
}
