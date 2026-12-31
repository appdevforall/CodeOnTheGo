package org.appdevforall.codeonthego.targetruntime;

import android.annotation.TargetApi;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Asks CoGo for the debugger's port (ADFA-7720). The question is an ordered broadcast to CoGo's package. It never starts CoGo: when no launch waits there, the empty answer is back within a few ms. Otherwise the answer is a Binder of CoGo, and one call on it returns the {@link PortAnswer}. The call is what tells CoGo who asks: Android gives it the caller's uid, which a broadcast does not have.
 */
final class PortQuestion {

	/** Contract with CoGo's debug launcher. */
	static final String ACTION = IdeCheck.IDE_PACKAGE + ".action.DEBUG_PORT";

	/** The answer's extra that holds the Binder. Its first transaction takes {@link #PROCESS} and returns the port (int) and the code (long). */
	static final String EXTRA_IDE = "ide";

	/** The longest a start waits for the port. The slowest answer measured while CoGo ran a build is 57 ms. */
	static final long LIMIT_MS = 500;

	/** CoGo pings it to wake this process, which some phones freeze in the background, also while it is paused. */
	private static final IBinder PROCESS = new Binder();

	/**
	 * Blocks until the port is there or {@link #LIMIT_MS} is over.
	 *
	 * @param handler
	 *            receives the answer and calls CoGo; must not belong to the calling thread
	 */
	static PortAnswer ask(Context context, Handler handler) {
		final AtomicReference<PortAnswer> answer = new AtomicReference<>(PortAnswer.NONE);
		final CountDownLatch answered = new CountDownLatch(1);
		BroadcastReceiver result = new BroadcastReceiver() {
			@Override
			public void onReceive(Context receiverContext, Intent intent) {
				try {
					answer.set(callIde(getResultExtras(false)));
				} catch (RuntimeException e) {
					// It must not crash the user's app: without CoGo on the phone, any app can answer.
					RuntimeLog.w("Could not read CoGo's answer", e);
				}
				answered.countDown();
			}
		};
		Intent question = new Intent(ACTION).setPackage(IdeCheck.IDE_PACKAGE).addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
		context.sendOrderedBroadcast(question, null, result, handler, 0, null, null);
		try {
			if (!answered.await(LIMIT_MS, TimeUnit.MILLISECONDS)) {
				RuntimeLog.i("No answer from CoGo in time; starting without the debugger");
				return PortAnswer.NONE;
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return PortAnswer.NONE;
		}
		return answer.get();
	}

	@TargetApi(18)
	private static PortAnswer callIde(Bundle result) {
		IBinder ide = result == null ? null : result.getBinder(EXTRA_IDE);
		if (ide == null) {
			return PortAnswer.NONE;
		}
		Parcel request = Parcel.obtain();
		Parcel reply = Parcel.obtain();
		try {
			request.writeStrongBinder(PROCESS);
			ide.transact(IBinder.FIRST_CALL_TRANSACTION, request, reply, 0);
			return new PortAnswer(reply.readInt(), reply.readLong());
		} catch (RemoteException e) {
			RuntimeLog.w("CoGo went away before it told the port", e);
			return PortAnswer.NONE;
		} finally {
			reply.recycle();
			request.recycle();
		}
	}

	private PortQuestion() {}
}
