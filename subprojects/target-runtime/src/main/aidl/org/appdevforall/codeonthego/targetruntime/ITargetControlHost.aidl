package org.appdevforall.codeonthego.targetruntime;

import org.appdevforall.codeonthego.targetruntime.ITargetControl;

/**
 * CoGo side of the control channel (ADFA-7720). The user's app binds it when its main process
 * starts and CoGo's service is running, then registers its {@link ITargetControl}.
 *
 * CoGo checks every call: the calling uid must own {@code packageName}, and {@code packageName}
 * must be the app CoGo expects (the open project's applicationId). Same append-only rule as
 * {@link ITargetControl}.
 */
interface ITargetControlHost {

	/**
	 * Registers the app's control interface. Throws SecurityException when CoGo rejects the
	 * caller; the app keeps running without the channel.
	 */
	void connect(String packageName, ITargetControl target);

	/** The app's activities moved to the foreground (true) or all left it (false). */
	oneway void onForegroundChanged(boolean foreground);
}
