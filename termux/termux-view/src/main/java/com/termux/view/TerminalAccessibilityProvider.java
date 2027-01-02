package com.termux.view;

import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewParent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;

import com.termux.terminal.TerminalEmulator;

/**
 * Gives screen readers one node per visible terminal row, with accessibility focus on the cursor's row until the
 * user moves it to another row.
 */
final class TerminalAccessibilityProvider extends AccessibilityNodeProvider {

    private static final int NO_ROW = Integer.MIN_VALUE;

    private final TerminalView mView;
    private final AccessibilityManager mAccessibilityManager;
    private int mFocusedRow = NO_ROW;
    private int mHoveredRow = NO_ROW;
    private boolean mFollowCursor = true;

    TerminalAccessibilityProvider(TerminalView view) {
        mView = view;
        mAccessibilityManager = view.getContext().getSystemService(AccessibilityManager.class);
    }

    void onScreenUpdated() {
        if (!mAccessibilityManager.isEnabled()) return;
        ViewParent parent = mView.getParent();
        if (parent != null) {
            parent.notifySubtreeAccessibilityStateChanged(mView, mView, AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE);
        }
        int cursorRow = cursorRow();
        if (mFollowCursor && cursorRow != NO_ROW && cursorRow != mFocusedRow) focus(cursorRow);
    }

    boolean onHoverEvent(MotionEvent event) {
        if (!mAccessibilityManager.isEnabled() || !mAccessibilityManager.isTouchExplorationEnabled()) return false;
        switch (event.getAction()) {
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE:
                int row = rowAt(event.getY());
                setHoveredRow(row);
                return row != NO_ROW;
            case MotionEvent.ACTION_HOVER_EXIT:
                if (mHoveredRow == NO_ROW) return false;
                setHoveredRow(NO_ROW);
                return true;
            default:
                return false;
        }
    }

    @Override
    public AccessibilityNodeInfo createAccessibilityNodeInfo(int virtualViewId) {
        if (virtualViewId == HOST_VIEW_ID) {
            AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain(mView);
            mView.onInitializeAccessibilityNodeInfo(info);
            for (int row = 0; row < rowCount(); row++) {
                if (isListedRow(row)) info.addChild(mView, row);
            }
            return info;
        }
        if (!isListedRow(virtualViewId)) return null;

        AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain(mView, virtualViewId);
        info.setParent(mView);
        info.setPackageName(mView.getContext().getPackageName());
        info.setClassName(View.class.getName());
        info.setText(rowText(virtualViewId));
        info.setScreenReaderFocusable(true);
        info.setVisibleToUser(true);
        info.setEnabled(true);
        info.setBoundsInScreen(rowBoundsOnScreen(virtualViewId));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.setRequestInitialAccessibilityFocus(virtualViewId == cursorRow());
        }
        boolean focused = virtualViewId == mFocusedRow;
        info.setAccessibilityFocused(focused);
        info.addAction(focused
            ? AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS
            : AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS);
        return info;
    }

    @Override
    public AccessibilityNodeInfo findFocus(int focus) {
        if (focus != AccessibilityNodeInfo.FOCUS_ACCESSIBILITY || mFocusedRow == NO_ROW) return null;
        return createAccessibilityNodeInfo(mFocusedRow);
    }

    @Override
    public boolean performAction(int virtualViewId, int action, Bundle arguments) {
        if (virtualViewId == HOST_VIEW_ID) return mView.performAccessibilityAction(action, arguments);
        switch (action) {
            case AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS:
                if (virtualViewId == mFocusedRow || !isListedRow(virtualViewId)) return false;
                focus(virtualViewId);
                mFollowCursor = virtualViewId == cursorRow();
                return true;
            case AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS:
                if (virtualViewId != mFocusedRow) return false;
                mFocusedRow = NO_ROW;
                mFollowCursor = false;
                mView.invalidate();
                sendEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED);
                return true;
            default:
                return false;
        }
    }

    private void focus(int row) {
        int previous = mFocusedRow;
        mFocusedRow = row;
        mView.invalidate();
        if (previous != NO_ROW) sendEvent(previous, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED);
        sendEvent(row, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED);
    }

    private void setHoveredRow(int row) {
        if (row == mHoveredRow) return;
        int previous = mHoveredRow;
        mHoveredRow = row;
        if (row != NO_ROW) sendEvent(row, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER);
        if (previous != NO_ROW) sendEvent(previous, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT);
    }

    private void sendEvent(int row, int type) {
        ViewParent parent = mView.getParent();
        if (parent == null || !mAccessibilityManager.isEnabled()) return;
        AccessibilityEvent event = AccessibilityEvent.obtain(type);
        event.setPackageName(mView.getContext().getPackageName());
        event.setClassName(View.class.getName());
        event.setSource(mView, row);
        event.getText().add(rowText(row));
        event.setEnabled(true);
        parent.requestSendAccessibilityEvent(mView, event);
    }

    private int rowCount() {
        return mView.mEmulator == null ? 0 : mView.mEmulator.mRows;
    }

    private int cursorRow() {
        TerminalEmulator emulator = mView.mEmulator;
        if (emulator == null) return NO_ROW;
        int row = emulator.getCursorRow() - mView.mTopRow;
        return row >= 0 && row < emulator.mRows ? row : NO_ROW;
    }

    private boolean isListedRow(int row) {
        return row >= 0 && row < rowCount() && (row == cursorRow() || !rowText(row).isEmpty());
    }

    private String rowText(int row) {
        TerminalEmulator emulator = mView.mEmulator;
        if (emulator == null) return "";
        int screenRow = mView.mTopRow + row;
        return emulator.getScreen().getSelectedText(0, screenRow, emulator.mColumns, screenRow);
    }

    private int rowAt(float y) {
        TerminalRenderer renderer = mView.mRenderer;
        if (renderer == null) return NO_ROW;
        int row = (int) Math.floor((y - renderer.mFontLineSpacingAndAscent) / renderer.mFontLineSpacing);
        return isListedRow(row) ? row : NO_ROW;
    }

    private Rect rowBoundsOnScreen(int row) {
        TerminalRenderer renderer = mView.mRenderer;
        int top = renderer.mFontLineSpacingAndAscent + row * renderer.mFontLineSpacing;
        int[] location = new int[2];
        mView.getLocationOnScreen(location);
        Rect bounds = new Rect(0, top, mView.getWidth(), top + renderer.mFontLineSpacing);
        bounds.offset(location[0], location[1]);
        return bounds;
    }
}
