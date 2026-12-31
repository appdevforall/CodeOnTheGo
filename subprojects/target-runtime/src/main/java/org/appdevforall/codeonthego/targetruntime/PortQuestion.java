package org.appdevforall.codeonthego.targetruntime;

import android.annotation.TargetApi;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Asks CoGo for the debugger's port (ADFA-7720). The question is an ordered broadcast to CoGo's package. It never starts CoGo: when no launch waits there, the empty answer is back within a few ms. Otherwise the answer is a Binder of CoGo, and one call on it returns the port. The call is what tells CoGo who asks: Android gives it the caller's uid, which a broadcast does not have.
 */
final class PortQuestion {

	/** Contract with CoGo's debug launcher. */
	static final String ACTION = IdeCheck.IDE_PACKAGE + ".action.DEBUG_PORT";

	/** The answer's extra that holds the Binder. Its first transaction takes nothing and returns the port. */
	static final String EXTRA_IDE = "ide";

	static final int NO_PORT = 0;

	/** The longest a start waits for the port. The slowest answer measured while CoGo ran a build is 57 ms. */
	static final long LIMIT_MS = 500;

	/**
	 * Blocks until the port is there or {@link #LIMIT_MS} is over.
	 *
	 * @param handler
	 *            receives the answer and calls CoGo; must not belong to the calling thread
	 */
	static int ask(Context context, Handler handler) {
		final AtomicInteger port = new AtomicInteger(NO_PORT);
		final CountDownLatch answered = new CountDownLatch(1);
		BroadcastReceiver result = new BroadcastReceiver() {
			@Override
			public void onReceive(Context receiverContext, Intent intent) {
				port.set(portFrom(getResultExtras(false)));
				answered.countDown();
			}
		};
		Intent question = new Intent(ACTION).setPackage(IdeCheck.IDE_PACKAGE).addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
		context.sendOrderedBroadcast(question, null, result, handler, 0, null, null);
		try {
			if (!answered.await(LIMIT_MS, TimeUnit.MILLISECONDS)) {
				RuntimeLog.i("No answer from CoGo in time; starting without the debugger");
				return NO_PORT;
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return NO_PORT;
		}
		return port.get();
	}

	@TargetApi(18)
	private static int portFrom(Bundle answer) {
		IBinder ide = answer == null ? null : answer.getBinder(EXTRA_IDE);
		if (ide == null) {
			return NO_PORT;
		}
		Parcel request = Parcel.obtain();
		Parcel reply = Parcel.obtain();
		try {
			ide.transact(IBinder.FIRST_CALL_TRANSACTION, request, reply, 0);
			return reply.readInt();
		} catch (RemoteException e) {
			RuntimeLog.w("CoGo went away before it told the port", e);
			return NO_PORT;
		} finally {
			reply.recycle();
			request.recycle();
		}
	}

	private PortQuestion() {}
}
