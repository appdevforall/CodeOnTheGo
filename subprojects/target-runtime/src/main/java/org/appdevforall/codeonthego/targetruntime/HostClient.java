package org.appdevforall.codeonthego.targetruntime;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * The app's binding to CoGo's TargetControlHostService.
 *
 * Bound WITHOUT BIND_AUTO_CREATE, so starting the app never starts CoGo: the binding waits, and connects only while CoGo keeps its own service created (it does during a debug or profile session, Phase 2). Unverified on device that a flags-0 binding connects when the service is created later; ADFA-7719 to confirm. A failed bind is silent: the app runs on without the channel.
 */
final class HostClient implements ServiceConnection {

	static final String HOST_ACTION = "org.appdevforall.codeonthego.TARGET_CONTROL_ACTION";
	static final String HOST_CLASS = "org.appdevforall.codeonthego.targetcontrol.TargetControlHostService";

	private final Context appContext;
	private final ITargetControl control;
	private final ForegroundCounter foreground;

	// Every call to CoGo, and every change to host, runs in order on this one thread: a connect
	// finishing after a disconnect cannot restore a dead binding, and the startup foreground
	// snapshot cannot arrive after a newer report. The thread ends when idle.
	private final ThreadPoolExecutor calls;

	// Touched only on the calls thread.
	private ITargetControlHost host;

	HostClient(Context appContext, ITargetControl control, ForegroundCounter foreground) {
		this.appContext = appContext;
		this.control = control;
		this.foreground = foreground;
		calls = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(), new ThreadFactory() {

			@Override
			public Thread newThread(Runnable r) {
				Thread thread = new Thread(r, "cotg-target-control");
				thread.setDaemon(true);
				return thread;
			}
		});
		calls.allowCoreThreadTimeOut(true);
	}

	@Override
	public void onBindingDied(ComponentName name) {
		// CoGo was updated or its service disabled: this binding never reconnects, so make a new one.
		clearHost();
		try {
			appContext.unbindService(this);
		} catch (RuntimeException e) {
			RuntimeLog.w("Could not release the dead binding", e);
		}
		bind();
	}

	@Override
	public void onServiceConnected(ComponentName name, IBinder service) {
		final ITargetControlHost connected = ITargetControlHost.Stub.asInterface(service);
		if (connected == null) {
			return;
		}
		// The callback runs on the app's main thread, and connect is a synchronous binder call.
		calls.execute(new Runnable() {

			@Override
			public void run() {
				host = null;
				try {
					connected.connect(appContext.getPackageName(), control, ITargetControl.INTERFACE_VERSION);
				} catch (Throwable e) {
					// SecurityException when CoGo rejects this app; not an error for the app.
					RuntimeLog.w("CoGo refused the control channel", e);
					return;
				}
				host = connected;
				send(foreground.isForeground());
				RuntimeLog.i("Connected to CoGo");
			}
		});
	}

	@Override
	public void onServiceDisconnected(ComponentName name) {
		// The binding stays registered; the framework reconnects when CoGo's service returns.
		clearHost();
	}

	void bind() {
		Intent intent = new Intent(HOST_ACTION).setComponent(new ComponentName(CallerCheck.IDE_PACKAGE, HOST_CLASS));
		try {
			if (!appContext.bindService(intent, this, 0)) {
				RuntimeLog.i("CoGo is not installed or its control service is not enabled; no control channel");
				// A false return still leaves a connection object that has to be released.
				try {
					appContext.unbindService(this);
				} catch (RuntimeException e) {
					RuntimeLog.w("Could not release the unused binding", e);
				}
			}
		} catch (RuntimeException e) {
			RuntimeLog.w("Could not bind CoGo's control service", e);
		}
	}

	/** Reports a foreground change if CoGo is connected; dropped otherwise. */
	void reportForeground(final boolean isForeground) {
		calls.execute(new Runnable() {

			@Override
			public void run() {
				send(isForeground);
			}
		});
	}

	private void clearHost() {
		calls.execute(new Runnable() {

			@Override
			public void run() {
				host = null;
			}
		});
	}

	private void send(boolean isForeground) {
		ITargetControlHost current = host;
		if (current == null) {
			return;
		}
		try {
			current.onForegroundChanged(isForeground);
		} catch (Throwable e) {
			RuntimeLog.w("Could not report a foreground change", e);
		}
	}
}
