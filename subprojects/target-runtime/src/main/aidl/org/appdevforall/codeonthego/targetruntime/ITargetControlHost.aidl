package org.appdevforall.codeonthego.targetruntime;

import org.appdevforall.codeonthego.targetruntime.ITargetControl;

/**
 * CoGo side of the control channel (ADFA-7720). The user's app binds it when its main process
 * starts and CoGo's service is running, then registers its {@link ITargetControl}.
 *
 * CoGo checks every call: the calling uid must own {@code packageName}, and CoGo accepts only the
 * app it expects (the applicationId of the app it is about to debug or profile). An app refused
 * because CoGo did not expect it yet connects when it next starts, so CoGo sets the expected app
 * before starting it. Same append-only rule as {@link ITargetControl}.
 */
interface ITargetControlHost {

	/**
	 * Registers the app's control interface. {@code interfaceVersion} is the app's
	 * {@link ITargetControl#INTERFACE_VERSION}, passed in so CoGo never calls the app's binder
	 * while handling this call. Throws SecurityException when CoGo rejects the caller or its
	 * interface revision; the app keeps running without the channel.
	 */
	void connect(String packageName, ITargetControl target, int interfaceVersion);

	/** The app's activities moved to the foreground (true) or all left it (false). */
	oneway void onForegroundChanged(boolean foreground);
}
