package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BadParcelableException;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowApplication;

/** The two messages between CoGo and the app (ADFA-7720): the question for the port, and the exit. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class MessagesTest {

	private final Application app = RuntimeEnvironment.getApplication();
	private final HandlerThread thread = new HandlerThread("messages");
	private int exits;

	@Test
	public void anAnswerThatCannotBeReadIsNoPortAndNoCrash() throws Exception {
		Bundle answer = new Bundle();
		answer.putBinder(PortQuestion.EXTRA_IDE, new Binder() {
			@Override
			protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
				throw new BadParcelableException("not CoGo");
			}
		});
		answerWith(answer);

		assertThat(askOffTheMainThread(app).hasPort()).isFalse();
		// An exception that escapes ends the thread here, and the whole app on a phone.
		thread.join(200);
		assertThat(thread.isAlive()).isTrue();
	}

	@Test
	public void anAnswerWithoutABinderIsNoPort() throws Exception {
		answerWith(new Bundle());

		assertThat(askOffTheMainThread(app).hasPort()).isFalse();
	}

	@Test
	public void coGoEndsTheProcess() throws Exception {
		assertThat(sendExit(true)).isEqualTo(0);
		assertThat(exits).isEqualTo(1);
	}

	@Test
	public void noAnswerInTimeIsNoPort() {
		Context silent = new ContextWrapper(app) {
			@Override
			public void sendOrderedBroadcast(Intent intent, String permission, BroadcastReceiver result, Handler scheduler, int code, String data, Bundle extras) {
				// Never answered.
			}
		};
		long start = System.nanoTime();

		assertThat(PortQuestion.ask(silent, handler()).hasPort()).isFalse();
		assertThat((System.nanoTime() - start) / 1_000_000).isAtLeast(PortQuestion.LIMIT_MS - 50);
	}

	@Test
	public void onlyAHolderOfCoGosPermissionCanSendTheExit() {
		ExitReceiver.register(app, handler());

		ShadowApplication.Wrapper exit = null;
		for (ShadowApplication.Wrapper wrapper : shadowOf(app).getRegisteredReceivers()) {
			if (wrapper.intentFilter.hasAction(ExitReceiver.ACTION)) {
				exit = wrapper;
			}
		}
		assertThat(exit).isNotNull();
		assertThat(exit.broadcastPermission).isEqualTo("org.appdevforall.codeonthego.permission.DEBUG_APPS");
	}

	@After
	public void quit() {
		thread.quit();
	}

	@Test
	public void theAnswerIsCalledForThePort() throws Exception {
		Bundle answer = new Bundle();
		AtomicReference<IBinder> process = new AtomicReference<>();
		answer.putBinder(PortQuestion.EXTRA_IDE, new Binder() {
			@Override
			protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
				process.set(data.readStrongBinder());
				reply.writeInt(code == FIRST_CALL_TRANSACTION ? 41234 : -1);
				reply.writeLong(-77L);
				return true;
			}
		});
		answerWith(answer);

		PortAnswer got = askOffTheMainThread(app);
		assertThat(got.port).isEqualTo(41234);
		assertThat(got.code).isEqualTo(-77L);
		// With it CoGo wakes the app when the phone has frozen it.
		assertThat(process.get().pingBinder()).isTrue();
	}

	@Test
	public void theExitOfAnotherCoGoIsRefused() throws Exception {
		assertThat(sendExit(false)).isEqualTo(ExitReceiver.REFUSED);
		assertThat(exits).isEqualTo(0);
	}

	@Test
	public void theQuestionGoesToCoGoOnly() throws Exception {
		assertThat(askOffTheMainThread(app).hasPort()).isFalse();

		Intent question = shadowOf(app).getBroadcastIntents().get(0);
		assertThat(question.getAction()).isEqualTo(PortQuestion.ACTION);
		assertThat(question.getPackage()).isEqualTo(IdeCheck.IDE_PACKAGE);
	}

	/** Stands for a CoGo that waits for an app. */
	private void answerWith(Bundle answer) {
		app.registerReceiver(new BroadcastReceiver() {
			@Override
			public void onReceive(Context context, Intent intent) {
				setResultExtras(answer);
			}
		}, new IntentFilter(PortQuestion.ACTION));
	}

	private PortAnswer askOffTheMainThread(Context context) throws Exception {
		// Robolectric runs receivers on the main looper, which this test's thread has to keep running.
		AtomicReference<PortAnswer> answer = new AtomicReference<>();
		Thread start = new Thread(() -> answer.set(PortQuestion.ask(context, handler())));
		start.start();
		for (int i = 0; i < 200 && start.isAlive(); i++) {
			shadowOf(app.getMainLooper()).idle();
			start.join(10);
		}
		return answer.get();
	}

	private Handler handler() {
		if (!thread.isAlive()) {
			thread.start();
		}
		return new Handler(thread.getLooper());
	}

	private int sendExit(boolean trusted) throws Exception {
		app.registerReceiver(new ExitReceiver(() -> trusted, () -> exits++), new IntentFilter(ExitReceiver.ACTION));
		AtomicInteger code = new AtomicInteger(-1);
		CountDownLatch done = new CountDownLatch(1);
		app.sendOrderedBroadcast(new Intent(ExitReceiver.ACTION), null, new BroadcastReceiver() {
			@Override
			public void onReceive(Context context, Intent intent) {
				code.set(getResultCode());
				done.countDown();
			}
		}, null, 0, null, null);
		for (int i = 0; i < 200 && !done.await(10, TimeUnit.MILLISECONDS); i++) {
			shadowOf(app.getMainLooper()).idle();
		}
		return code.get();
	}
}
