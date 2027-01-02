package org.appdevforall.codeonthego.quickbuild.runtime;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import org.appdevforall.codeonthego.quickbuild.IQuickBuildHost;
import org.appdevforall.codeonthego.quickbuild.IQuickBuildTarget;

/**
 * The proxy app's end of the deploy channel to CoGo.
 *
 * Binds to CoGo's Quick Build service with an explicit action and package plus BIND_AUTO_CREATE and BIND_IMPORTANT, registers the {@link IQuickBuildTarget} callback, and carries reload and crash reports back. Every remote call is guarded, so losing CoGo degrades the proxy app rather than crashing it.
 *
 * BIND_AUTO_CREATE keeps the binding alive across a CoGo service restart: the framework reconnects and {@link #onServiceConnected} re-runs connect with the running generation, which is how a relaunched proxy app catches up. Manual rebinds with backoff cover what the framework does not retry - a failed bind call, a dead or null binding.
 */
final class QuickBuildClient implements ServiceConnection {

	/** Intent action of CoGo's deploy service. */
	static final String SERVICE_ACTION = "org.appdevforall.codeonthego.QUICK_BUILD_ACTION";

	/** CoGo's package name (same constant the LogSender uses). */
	static final String IDE_PACKAGE = "org.appdevforall.codeonthego";

	/** First rebind delay, doubled per failed attempt. */
	private static final int REBIND_MIN_DELAY_MS = 1000;

	/** Ceiling for the doubling, so a CoGo that never comes back costs one attempt per 30s. */
	private static final int REBIND_MAX_DELAY_MS = 30000;

	private final QuickBuildRuntime runtime;

	/** Rebinds are posted here, so bindService is always called from the main thread. */
	private final Handler mainHandler = new Handler(Looper.getMainLooper());

	/** Application context, volatile because binder threads read it. */
	private volatile Context appContext;

	/**
	 * The live host proxy, or null while disconnected.
	 *
	 * Volatile for the binder-thread reads in the report methods; every WRITE takes the monitor, so that {@link #abandonHandshake}'s test-and-null-write is one step against the four framework callbacks as well as against the other synchronized methods.
	 */
	private volatile IQuickBuildHost host;

	/** True once {@link #bind} has run, which is what makes that call idempotent. */
	private boolean bindRequested;

	/** True while a rebind is queued, so failures cannot pile up attempts. */
	private boolean rebindScheduled;

	/** Delay for the next rebind; reset to the minimum on every successful connect. */
	private int rebindDelayMs = REBIND_MIN_DELAY_MS;

	/** True once a connect rejection has been reported, so the backoff loop does not repeat an expected message at W for as long as CoGo has no session. Cleared on a successful connect, which is the only event that makes the next rejection newsworthy again. */
	private boolean connectRejectionReported;

	/** The callback CoGo drives; every method hands straight to the runtime's guarded handlers. */
	private final IQuickBuildTarget.Stub target = new IQuickBuildTarget.Stub() {

		/**
		 * @param statusJson
		 *            the build status document, forwarded verbatim for parsing
		 */
		@Override
		public void onBuildStatus(String statusJson) {
			// Oneway call, arrives on a binder thread. handleBuildStatus guards all
			// throwables itself; nothing may escape into the binder.
			runtime.handleBuildStatus(statusJson);
		}

		/**
		 * @param generation
		 *            the payload's generation, which must be strictly newer to be applied
		 * @param dexPayload
		 *            the dex bytes, or null when this deploy changed no code
		 * @param resourcesPayload
		 *            the relinked resource apk, or null when no resources changed
		 * @param assetsPayload
		 *            the changed-assets zip, or null when no assets changed
		 * @param metadataJson
		 *            the deploy metadata document
		 */
		@Override
		public void onPayload(long generation, ParcelFileDescriptor dexPayload,
				ParcelFileDescriptor resourcesPayload, ParcelFileDescriptor assetsPayload,
				String metadataJson) {
			// Oneway call, arrives on a binder thread. handlePayload guards all
			// throwables itself; nothing may escape into the binder.
			runtime.handlePayload(generation, dexPayload, resourcesPayload, assetsPayload,
					metadataJson);
		}
	};

	/**
	 * @param runtime
	 *            the runtime this client reports to and reads the running generation from
	 */
	QuickBuildClient(QuickBuildRuntime runtime) {
		this.runtime = runtime;
	}

	/**
	 * Drops the dead binding and queues a fresh one, since the framework will not revive it.
	 *
	 * @param name
	 *            CoGo's service component; unused, there is only one binding
	 */
	@Override
	public void onBindingDied(ComponentName name) {
		RuntimeLog.w("binding to " + ideName() + " died; rebinding");
		dropHost();
		unbindQuietly();
		scheduleRebind();
	}

	/**
	 * Treats a null binding as a not-ready CoGo and retries with backoff.
	 *
	 * @param name
	 *            CoGo's service component; unused, there is only one binding
	 */
	@Override
	public void onNullBinding(ComponentName name) {
		RuntimeLog.w(ideName() + " returned a null binding; retrying later");
		dropHost();
		unbindQuietly();
		scheduleRebind();
	}

	/**
	 * Registers this app with CoGo, naming the generation it currently runs so CoGo can send the catch-up payload.
	 *
	 * connect() is the one synchronous call on the host interface, so host-thrown exceptions cross the binder into the handshake. CoGo deliberately rejects connect with a SecurityException when no session is live, and the app must keep running standalone, so a rejection drops the channel and falls back to the backoff loop.
	 *
	 * The handshake itself runs off this callback's thread, because the framework delivers the callback on the app's main thread and a synchronous binder call there blocks the user's UI for as long as CoGo takes to answer - a cold CoGo answers slowly, and the app it is blocking is not CoGo.
	 *
	 * @param name
	 *            CoGo's service component; unused, there is only one binding
	 * @param service
	 *            the host binder, which may still be null in practice, hence the check
	 */
	@Override
	public void onServiceConnected(ComponentName name, IBinder service) {
		IQuickBuildHost connected = IQuickBuildHost.Stub.asInterface(service);
		if (connected == null) {
			RuntimeLog.w("null host proxy from onServiceConnected");
			// Drop the binding before queueing a fresh one, like every other failure path
			// here. bindService against a connection the framework still holds a live
			// binding for is answered from the existing record rather than by a fresh
			// connect, so a rebind stacked on top of one we never released can be dropped
			// on the floor - and this branch has no other way back. The host is dropped
			// first, like the other failure paths: the rebind runnable returns early while
			// a host is set, so a stale one left here would strand the rebind.
			dropHost();
			unbindQuietly();
			scheduleRebind();
			return;
		}
		synchronized (this) {
			host = connected;
		}
		Thread handshake = new Thread(new Runnable() {

			@Override
			public void run() {
				connectToHost(connected);
			}
		}, "qb-connect");
		handshake.start();
	}

	/**
	 * Forgets the host and waits, because the framework reconnects this binding itself.
	 *
	 * @param name
	 *            CoGo's service component; unused, there is only one binding
	 */
	@Override
	public void onServiceDisconnected(ComponentName name) {
		// The binding stays valid; the framework restarts the service (BIND_AUTO_CREATE)
		// and calls onServiceConnected again. Do NOT rebind manually here - a second
		// bindService with the same connection would stack bindings.
		RuntimeLog.w(ideName() + " deploy service disconnected; awaiting reconnect");
		dropHost();
	}

	/**
	 * Starts the binding to CoGo. Idempotent, so it is safe to call once per activity.
	 *
	 * @param context
	 *            any context; only its application context is retained, so no activity leaks
	 */
	synchronized void bind(Context context) {
		if (bindRequested) {
			return;
		}
		bindRequested = true;
		appContext = context.getApplicationContext();
		if (!bindNow()) {
			scheduleRebind();
		}
	}

	/**
	 * Tells CoGo a generation crashed and was rolled back. Best-effort: a lost host is logged, never fatal.
	 *
	 * @param generation
	 *            the generation that crashed, which CoGo marks bad so it is not re-sent
	 * @param stackSummary
	 *            one-line summary of the crash, for CoGo to show the developer
	 */
	void reportCrash(long generation, String stackSummary) {
		IQuickBuildHost current = host;
		if (current == null) {
			RuntimeLog.w("cannot report crash for gen " + generation + ": not connected");
			return;
		}
		try {
			current.reportCrash(generation, stackSummary);
		} catch (RemoteException error) {
			RuntimeLog.e("reportCrash failed", error);
		}
	}

	/**
	 * Tells CoGo a generation reloaded and how long it took. Best-effort: a lost host is logged, never fatal.
	 *
	 * @param generation
	 *            the generation now running, which becomes CoGo's new baseline
	 * @param reloadMillis
	 *            wall-clock time from payload arrival to the screen being back, the number the IDE reports to the developer
	 */
	void reportReloaded(long generation, long reloadMillis) {
		IQuickBuildHost current = host;
		if (current == null) {
			RuntimeLog.w("cannot report reloaded gen " + generation + ": not connected");
			return;
		}
		try {
			current.reportReloaded(generation, reloadMillis);
		} catch (RemoteException error) {
			RuntimeLog.e("reportReloaded failed", error);
		}
	}

	/**
	 * Drops the binding after a failed handshake, but only while the proxy that failed is still the live one.
	 *
	 * The handshake runs on its own thread, so a slow one outlives its binding: CoGo's service dies, {@link #onServiceDisconnected} nulls the host, the framework reconnects, and a second handshake succeeds against a new proxy. Unguarded, the first thread's failure then nulls that live host, unbinds a healthy channel and schedules a rebind - and until the rebind lands every {@code reportReloaded} and {@code reportCrash} only logs "not connected", so each deploy in the window can end only in the host's own timeout.
	 *
	 * The test and the null write are one step under the monitor: {@code host} is written from the framework's callback thread as well as from here, and those writes take the monitor too ({@link #dropHost}, {@link #onServiceConnected}). Without that the exclusion held only against other callers of the synchronized methods, and a disconnect-then-reconnect on the main thread could still slip between this method's read of {@code host} and its write. The unbind and the rebind run outside it, for the reason {@link #dropHost} gives: unbindService is a synchronous binder transaction, and holding the monitor across it would stall the main-thread callbacks behind this handshake thread.
	 *
	 * @param connected
	 *            the proxy whose handshake failed
	 */
	private void abandonHandshake(IQuickBuildHost connected) {
		synchronized (this) {
			if (host != connected) {
				RuntimeLog.w("stale handshake failure; a newer binding is live, leaving it alone");
				return;
			}
			host = null;
		}
		unbindQuietly();
		scheduleRebind();
	}

	/**
	 * Issues one bindService against CoGo's explicit service intent.
	 *
	 * @return true when the framework accepted the bind request - only {@link #onServiceConnected} confirms the channel - and false when there is no context yet, CoGo is not installed, or bindService threw
	 */
	private boolean bindNow() {
		Context context = appContext;
		if (context == null) {
			return false;
		}
		Intent intent = new Intent(SERVICE_ACTION);
		intent.setPackage(IDE_PACKAGE);
		try {
			boolean binding = context.bindService(intent, this,
					Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
			if (!binding) {
				RuntimeLog.w("bindService returned false; is " + ideName() + " installed?");
			}
			return binding;
		} catch (Throwable error) {
			RuntimeLog.e("bindService failed", error);
			return false;
		}
	}

	/**
	 * Runs the connect handshake and settles the backoff, off the main thread.
	 *
	 * The backoff reset happens only after a successful connect: resetting on mere service connection would make a rejecting host retry at the minimum delay forever.
	 *
	 * Safe off-thread: {@code host} and {@code appContext} are volatile, the backoff fields are taken under this object's monitor, and both unbind and rebind are callable from anywhere - the rebind itself posts to the main thread before touching bindService.
	 *
	 * @param connected
	 *            the host proxy this handshake registers against
	 */
	private void connectToHost(IQuickBuildHost connected) {
		try {
			Context context = appContext;
			String packageName = context == null ? "" : context.getPackageName();
			connected.connect(target, packageName, runtime.runningGeneration());
			synchronized (this) {
				rebindDelayMs = REBIND_MIN_DELAY_MS;
			}
			connectRejectionReported = false;
			RuntimeLog.i("connected to " + ideName() + " (running gen " + runtime.runningGeneration() + ")");
		} catch (RemoteException error) {
			RuntimeLog.e("connect() to " + ideName() + " failed", error);
			abandonHandshake(connected);
		} catch (RuntimeException error) {
			// SecurityException (and any other binder-propagatable runtime exception) from
			// the host: expected when CoGo has no live session. Continue standalone.
			//
			// Reported once per streak. The backoff loop re-attempts for as long as the app
			// outlives its session, so repeating an EXPECTED rejection at W buries the real
			// entries around it - an orphaned app produced 14 of these in one restart window.
			if (connectRejectionReported) {
				RuntimeLog.d(ideName() + " rejected connect() again; still standalone", error);
			} else {
				connectRejectionReported = true;
				RuntimeLog.w(ideName() + " rejected connect(); continuing standalone", error);
			}
			abandonHandshake(connected);
		}
	}

	/**
	 * Forgets the host under the monitor, so the write cannot land between {@link #abandonHandshake}'s test and its teardown.
	 *
	 * Only the write is under the monitor, not the whole callback: the callbacks run on the main thread, and holding the monitor across unbindService and the rebind post would serialize the main thread against a handshake thread's binder round trip for no gain.
	 */
	private synchronized void dropHost() {
		host = null;
	}

	/** The IDE's current name, for log lines. */
	private String ideName() {
		return IdeName.of(appContext);
	}

	/** Queues one rebind attempt, doubling the delay up to {@link #REBIND_MAX_DELAY_MS}. */
	private synchronized void scheduleRebind() {
		if (rebindScheduled) {
			return;
		}
		rebindScheduled = true;
		int delay = rebindDelayMs;
		rebindDelayMs = Math.min(rebindDelayMs * 2, REBIND_MAX_DELAY_MS);
		mainHandler.postDelayed(new Runnable() {

			@Override
			public void run() {
				synchronized (QuickBuildClient.this) {
					rebindScheduled = false;
				}
				if (host != null) {
					return;
				}
				if (!bindNow()) {
					scheduleRebind();
				}
			}
		}, delay);
	}

	/** Unbinds, ignoring the not-registered case that a dead binding can produce. */
	private void unbindQuietly() {
		Context context = appContext;
		if (context == null) {
			return;
		}
		try {
			context.unbindService(this);
		} catch (Throwable error) {
			RuntimeLog.d("unbindService", error);
		}
	}
}
