package org.appdevforall.codeonthego.targetruntime;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;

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

	private volatile ITargetControlHost host;

	HostClient(Context appContext, ITargetControl control, ForegroundCounter foreground) {
		this.appContext = appContext;
		this.control = control;
		this.foreground = foreground;
	}

	void bind() {
		Intent intent = new Intent(HOST_ACTION).setComponent(new ComponentName(CallerCheck.IDE_PACKAGE, HOST_CLASS));
		try {
			if (!appContext.bindService(intent, this, 0)) {
				RuntimeLog.i("CoGo is not installed or its control service is not visible; no control channel");
			}
		} catch (RuntimeException e) {
			RuntimeLog.w("Could not bind CoGo's control service", e);
		}
	}

	/** Reports a foreground change if CoGo is connected; dropped otherwise. */
	void reportForeground(boolean isForeground) {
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

	@Override
	public void onServiceConnected(ComponentName name, IBinder service) {
		final ITargetControlHost connected = ITargetControlHost.Stub.asInterface(service);
		if (connected == null) {
			return;
		}
		// The callback runs on the app's main thread, and connect is a synchronous binder call.
		new Thread(new Runnable() {

			@Override
			public void run() {
				try {
					connected.connect(appContext.getPackageName(), control);
					host = connected;
					reportForeground(foreground.isForeground());
					RuntimeLog.i("Connected to CoGo");
				} catch (Throwable e) {
					// SecurityException when CoGo does not expect this app; not an error for the app.
					RuntimeLog.w("CoGo refused the control channel", e);
				}
			}
		}, "cotg-target-connect").start();
	}

	@Override
	public void onServiceDisconnected(ComponentName name) {
		// The binding stays registered; the framework reconnects when CoGo's service returns.
		host = null;
	}
}
