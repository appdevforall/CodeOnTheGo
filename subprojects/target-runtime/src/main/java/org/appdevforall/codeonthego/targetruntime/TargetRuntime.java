package org.appdevforall.codeonthego.targetruntime;

import android.app.Activity;
import android.app.Application;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;

/**
 * Starts the control channel in the app's main process. Holds the one {@link TargetControlBinder} that both {@link HostClient} and {@link TargetControlService} hand out.
 */
public final class TargetRuntime {

	private static volatile TargetControlBinder binder;

	/** The binder, or null when the runtime did not start in this process. */
	static TargetControlBinder binder() {
		return binder;
	}

	static synchronized void install(Application application) {
		if (binder != null) {
			return;
		}
		ApplicationInfo info = application.getApplicationInfo();
		boolean debuggable = (info.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
		if (!isEligible(application.getPackageName(), debuggable, TargetControlBinder.isProfileableByShell(info))) {
			return;
		}
		// The main process takes the name the manifest gives the application, the package by default.
		String mainProcess = info.processName != null ? info.processName : application.getPackageName();
		if (!ProcessNames.isMainProcess(ProcessNames.current(), mainProcess)) {
			return;
		}

		binder = new TargetControlBinder(application);
		final ForegroundCounter foreground = new ForegroundCounter();
		final HostClient client = new HostClient(application, binder, foreground);
		application.registerActivityLifecycleCallbacks(new ForegroundCallbacks(foreground, client));
		client.bind();
	}

	/**
	 * Whether the runtime may start: never inside CoGo itself, and only in a debuggable or shell-profileable app, so it does nothing in a build meant for release.
	 */
	static boolean isEligible(String packageName, boolean debuggable, boolean profileableByShell) {
		if (CallerCheck.IDE_PACKAGE.equals(packageName)) {
			return false;
		}
		return debuggable || profileableByShell;
	}

	private TargetRuntime() {}

	private static final class ForegroundCallbacks implements Application.ActivityLifecycleCallbacks {

		private final ForegroundCounter foreground;
		private final HostClient client;

		ForegroundCallbacks(ForegroundCounter foreground, HostClient client) {
			this.foreground = foreground;
			this.client = client;
		}

		@Override
		public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}

		@Override
		public void onActivityDestroyed(Activity activity) {}

		@Override
		public void onActivityPaused(Activity activity) {}

		@Override
		public void onActivityResumed(Activity activity) {}

		@Override
		public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

		@Override
		public void onActivityStarted(Activity activity) {
			if (foreground.onStarted()) {
				client.reportForeground(true);
			}
		}

		@Override
		public void onActivityStopped(Activity activity) {
			if (foreground.onStopped()) {
				client.reportForeground(false);
			}
		}
	}
}
