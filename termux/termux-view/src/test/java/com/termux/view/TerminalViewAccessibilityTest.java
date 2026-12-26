package com.termux.view;

import static com.google.common.truth.Truth.assertThat;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.test.core.app.ApplicationProvider;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.nio.charset.StandardCharsets;

@RunWith(RobolectricTestRunner.class)
public class TerminalViewAccessibilityTest {

	private TerminalView view;
	private TerminalEmulator emulator;

	@Before
	public void setUp() {
		Context context = ApplicationProvider.getApplicationContext();
		shadowOf(context.getSystemService(AccessibilityManager.class)).setEnabled(true);
		view = new TerminalView(context, null);
		view.mRenderer = new TerminalRenderer(20, Typeface.MONOSPACE);
		emulator = new TerminalEmulator(new NoOutput(), 20, 8, 100, null);
		view.mEmulator = emulator;
	}

	@Test
	public void screenReaderReadsTheTerminalOneRowAtATime() {
		print("Welcome\r\n\r\nTips\r\n$ ");

		assertThat(view.getContentDescription()).isNull();
		assertThat(view.createAccessibilityNodeInfo().getChildCount()).isEqualTo(3);
		assertThat(node(0).getText().toString()).isEqualTo("Welcome");
		assertThat(node(2).getText().toString()).isEqualTo("Tips");
		assertThat(node(3).getText().toString()).isEqualTo("$");
		assertThat(node(3).isScreenReaderFocusable()).isTrue();
	}

	@Test
	public void screenReaderFocusFollowsTheCursorRow() {
		print("Welcome\r\nTips\r\n$ ");
		assertThat(node(2).isAccessibilityFocused()).isTrue();

		print("ls\r\nfile\r\n$ ");

		assertThat(node(4).isAccessibilityFocused()).isTrue();
		assertThat(node(2).isAccessibilityFocused()).isFalse();
	}

	@Test
	public void screenReaderFocusStaysOnARowTheUserMovedTo() {
		print("Welcome\r\nTips\r\n$ ");
		view.getAccessibilityNodeProvider().performAction(0, AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null);

		print("ls\r\nfile\r\n$ ");

		assertThat(node(0).isAccessibilityFocused()).isTrue();
		assertThat(node(4).isAccessibilityFocused()).isFalse();
	}

	@Test
	@Config(sdk = 34)
	public void cursorRowAsksScreenReadersForInitialFocus() {
		print("Welcome\r\nTips\r\n$ ");

		assertThat(node(2).hasRequestInitialAccessibilityFocus()).isTrue();
		assertThat(node(0).hasRequestInitialAccessibilityFocus()).isFalse();
	}

	@Test
	public void screenReadersCanAskWhichRowHasFocus() {
		print("Welcome\r\nTips\r\n$ ");

		AccessibilityNodeInfo focused = view.getAccessibilityNodeProvider().findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);

		assertThat(focused).isNotNull();
		assertThat(focused.getText().toString()).isEqualTo("$");
		assertThat(focused.isAccessibilityFocused()).isTrue();
	}

	@Test
	public void touchExploringATerminalBeforeItHasAFontFindsNoRow() {
		Context context = ApplicationProvider.getApplicationContext();
		shadowOf(context.getSystemService(AccessibilityManager.class)).setTouchExplorationEnabled(true);
		view.mRenderer = null;
		view.mEmulator = null;

		MotionEvent hover = MotionEvent.obtain(0, 0, MotionEvent.ACTION_HOVER_MOVE, 10, 10, 0);

		assertThat(view.dispatchHoverEvent(hover)).isFalse();
	}

	private void print(String text) {
		byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
		emulator.append(bytes, bytes.length);
		view.onScreenUpdated();
	}

	private AccessibilityNodeInfo node(int virtualViewId) {
		return view.getAccessibilityNodeProvider().createAccessibilityNodeInfo(virtualViewId);
	}

	private static final class NoOutput extends TerminalOutput {
		@Override
		public void write(byte[] data, int offset, int count) {}

		@Override
		public void titleChanged(String oldTitle, String newTitle) {}

		@Override
		public void onCopyTextToClipboard(String text) {}

		@Override
		public void onPasteTextFromClipboard() {}

		@Override
		public void onBell() {}

		@Override
		public void onColorsChanged() {}
	}
}
