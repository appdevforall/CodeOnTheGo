package org.appdevforall.codeonthego.targetruntime;

import android.annotation.TargetApi;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;

/**
 * Ends this process when CoGo sends {@link #ACTION} before a debug launch (ADFA-7720). CoGo sends it as an ordered broadcast: the result is back when the process is gone, or at once when the app does not run. It never starts the app, because only this code registers the receiver.
 *
 * Android delivers the message only from a sender that holds {@link #SENDER_PERMISSION}, which CoGo declares for apps signed with its own certificate.
 */
final class ExitReceiver extends BroadcastReceiver {

	/** Contract with CoGo's debug launcher. */
	static final String ACTION = IdeCheck.IDE_PACKAGE + ".action.EXIT_APP";

	/** Declared in CoGo's manifest, with protection level "signature". */
	static final String SENDER_PERMISSION = IdeCheck.IDE_PACKAGE + ".permission.DEBUG_APPS";

	/** The result code when another CoGo than the installed one built this app. The process goes on. */
	static final int REFUSED = 1;

	/** On {@code handler}'s thread, so that a busy main thread does not delay the exit. */
	@TargetApi(28)
	static void register(final Context context, Handler handler) {
		ExitReceiver receiver = new ExitReceiver(() -> IdeCheck.isTrusted(context), () -> ProcessExit.exit(context));
		// Exported, because CoGo is another app.
		int flags = Build.VERSION.SDK_INT >= 33 ? Context.RECEIVER_EXPORTED : 0;
		context.registerReceiver(receiver, new IntentFilter(ACTION), SENDER_PERMISSION, handler, flags);
	}

	private final Trust trust;
	private final Runnable exit;

	/**
	 * @param exit
	 *            ends the process; injected so tests survive it
	 */
	ExitReceiver(Trust trust, Runnable exit) {
		this.trust = trust;
		this.exit = exit;
	}

	@Override
	public void onReceive(Context context, Intent intent) {
		// The permission alone is not enough: without CoGo on the phone, any app can declare it.
		if (!trust.isTrusted()) {
			RuntimeLog.i("Refused to exit: this app was built by another CoGo");
			setResultCode(REFUSED);
			return;
		}
		RuntimeLog.i("CoGo asked this process to exit");
		exit.run();
	}

	/** A seam for {@link IdeCheck#isTrusted(Context)}. */
	interface Trust {
		boolean isTrusted();
	}
}
