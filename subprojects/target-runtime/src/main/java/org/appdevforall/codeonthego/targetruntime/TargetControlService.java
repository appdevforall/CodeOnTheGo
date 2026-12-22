package org.appdevforall.codeonthego.targetruntime;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/**
 * Lets CoGo reach an app that has not connected yet, such as one just installed: CoGo binds this by explicit component, which starts the app's process, and arms the debugger before starting the app for real (the first-launch path in the ADFA-7190 plan).
 *
 * Exported with no intent filter. onBind cannot see who is binding, so the binder it returns checks the caller on every call ({@link TargetControlBinder}). Whether a bind starts a freshly installed, never-launched app is unverified (ADFA-7719).
 */
public final class TargetControlService extends Service {

	@Override
	public IBinder onBind(Intent intent) {
		TargetControlBinder binder = TargetRuntime.binder();
		if (binder == null) {
			// Not the main process, or not a debuggable or profileable build.
			return null;
		}
		return binder;
	}
}
