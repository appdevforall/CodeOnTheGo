package com.termux.view;

import static com.google.common.truth.Truth.assertThat;

import android.content.Context;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import androidx.test.core.app.ApplicationProvider;

import org.appdevforall.codeonthego.resources.ImeInput;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

/** Soft-keyboard typing in the terminal reaches Instant Hide's inactivity timer (ADFA-7656). */
@RunWith(RobolectricTestRunner.class)
public class TerminalViewImeInputTest {

    @After
    public void clearListener() {
        ImeInput.setListener(null);
    }

    /** A client that selects the terminal view and answers everything else with a default. */
    private static TerminalViewClient selectingClient() {
        return (TerminalViewClient) Proxy.newProxyInstance(
            TerminalViewClient.class.getClassLoader(),
            new Class<?>[]{TerminalViewClient.class},
            (proxy, method, args) -> {
                if (method.getName().equals("isTerminalViewSelected")) return true;
                Class<?> type = method.getReturnType();
                if (type == boolean.class) return false;
                if (type == float.class) return 1f;
                if (type == int.class) return System.identityHashCode(proxy);
                if (type == String.class) return "TerminalViewClient";
                return null;
            });
    }

    @Test
    public void typingOnTheSoftKeyboardIsReported() {
        Context context = ApplicationProvider.getApplicationContext();
        TerminalView terminal = new TerminalView(context, null);
        terminal.setTerminalViewClient(selectingClient());
        List<View> reported = new ArrayList<>();
        ImeInput.setListener(reported::add);

        InputConnection connection = terminal.onCreateInputConnection(new EditorInfo());
        connection.commitText("a", 1);

        assertThat(reported).containsExactly(terminal);
        assertThat(ImeInput.isWatched(terminal)).isTrue();
    }
}
