package org.appdevforall.codeonthego.targetruntime;

import android.annotation.TargetApi;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;

/**
 * The runtime's one component (ADFA-7162, ADFA-7720). Its {@link #onCreate} runs after the app's {@code Application} is constructed (so its constructor and {@code attachBaseContext} run before the attach) and before {@code Application.onCreate}, the other providers and any activity. In a debuggable app it asks CoGo for the debugger's port ({@link PortQuestion}) and attaches when it gets one ({@link DebugStart}). It serves no data: CoGo only holds a client of it while a debugger is attached or the app's database debugger is in use, so that Android does not freeze the app.
 */
public final class TargetRuntimeInstaller extends ContentProvider {

	/** Appended to the applicationId to form this provider's authority. Contract with CoGo's debug launcher. */
	public static final String AUTHORITY_SUFFIX = ".cotg-target-runtime";

	private static SecurityException noData() {
		return new SecurityException("The CoGo target runtime serves no data");
	}

	@TargetApi(28)
	private static void prepareDebugging(final Context context) {
		// Contract with CoGo's debugger: it lets this thread go on when it ends an app that it has paused.
		HandlerThread messages = new HandlerThread("cotg-debug");
		messages.start();
		final Handler handler = new Handler(messages.getLooper());
		// Before the question, so that CoGo can end this process from its first moment on.
		ExitReceiver.register(context, handler);
		DebugStart.run(new DebugStart.Ide() {
			@Override
			public PortAnswer ask() {
				return PortQuestion.ask(context, handler);
			}

			@Override
			public boolean isTrusted() {
				return IdeCheck.isTrusted(context);
			}
		}, JdwpAgent::attach);
	}

	@Override
	public int delete(Uri uri, String selection, String[] selectionArgs) {
		throw noData();
	}

	@Override
	public String getType(Uri uri) {
		throw noData();
	}

	@Override
	public Uri insert(Uri uri, ContentValues values) {
		throw noData();
	}

	@Override
	public boolean onCreate() {
		// Nothing may reach the app's start-up: an Error would crash it just like an Exception.
		try {
			Context context = getContext();
			// ART can load the debugger's agent into a running app since Android 9.
			if (Build.VERSION.SDK_INT >= 28 && DebugGate.isDebuggable(context.getApplicationInfo().flags)) {
				prepareDebugging(context);
			}
		} catch (Throwable e) {
			RuntimeLog.w("The CoGo target runtime did not start", e);
		}
		return true;
	}

	@Override
	public ParcelFileDescriptor openFile(Uri uri, String mode) {
		throw noData();
	}

	@Override
	public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
		throw noData();
	}

	@Override
	public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
		throw noData();
	}
}
