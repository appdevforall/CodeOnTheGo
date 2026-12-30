package org.appdevforall.codeonthego.targetruntime;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.util.concurrent.CountDownLatch;

/**
 * The runtime's one component (ADFA-7162). Its {@link #onCreate} runs after the app's {@code Application} is constructed (so its constructor and {@code attachBaseContext} run before the attach) and before {@code Application.onCreate}, the other providers and any activity, and, when CoGo has armed this start, attaches the debugger ({@link DebugStart}). Its {@link #call} is how CoGo arms and ends the process: exported, it reaches a stopped app (the call starts it) and runs on a binder thread even while the main thread is busy. Every method checks the caller with {@link CallerCheck} and serves only a debuggable build; a refusal or an unknown method throws SecurityException. The data methods always throw.
 */
public final class TargetRuntimeInstaller extends ContentProvider {

	// Contract with CoGo's debug launcher, which declares the same values.
	// CoGo must make both calls through acquireUnstableContentProviderClient(authority) and
	// ContentProviderClient.call, never ContentResolver.call: a stable provider reference makes
	// ActivityManager kill CoGo when this process dies.

	/** Appended to the applicationId to form this provider's authority. */
	public static final String AUTHORITY_SUFFIX = ".cotg-target-runtime";

	/** Writes the JDWP marker for the next start of the main process. Arg: the port, in decimal. Reply: {@link #KEY_ARMED}. */
	public static final String METHOD_ARM_JDWP = "armJdwp";

	/** Closes the app's tasks and kills this process. The caller sees DeadObjectException instead of a reply. */
	public static final String METHOD_EXIT_PROCESS = "exitProcess";

	/** Boolean: whether {@link #METHOD_ARM_JDWP} wrote the marker. False for a port outside 1-65535 or a failed write. */
	public static final String KEY_ARMED = "armed";

	/** The one-shot marker file, in the app's data directory. */
	public static final String MARKER_NAME = "cotg-jdwp";

	/** How long after arming a start still attaches. */
	public static final long MARKER_MAX_AGE_MS = 30_000;

	private static SecurityException noData() {
		return new SecurityException("The CoGo target runtime serves no data");
	}

	private volatile ProviderCalls calls;

	/** Opens at the first call that was not refused, so one from CoGo: see {@link HiddenStartCrash}. */
	final CountDownLatch called = new CountDownLatch(1);

	@Override
	public Bundle call(String method, String arg, Bundle extras) {
		Bundle reply = calls().call(Binder.getCallingUid(), method, arg);
		called.countDown();
		return reply;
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
			ApplicationInfo info = getContext().getApplicationInfo();
			if (DebugGate.isDebuggable(info.flags)) {
				HiddenStartCrash.install(called);
			}
			DebugStart.run(new File(info.dataDir), info.flags, System.currentTimeMillis(), JdwpAgent::attach);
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

	/** Built on the first call, not in onCreate, so an app that is never armed pays no PackageManager lookups at start-up. */
	private ProviderCalls calls() {
		ProviderCalls current = calls;
		if (current == null) {
			Context context = getContext();
			ApplicationInfo info = context.getApplicationInfo();
			final Context appContext = context.getApplicationContext();
			current = new ProviderCalls(CallerCheck.forApp(context), info.flags, new File(info.dataDir), () -> ProcessExit.exit(appContext));
			calls = current;
		}
		return current;
	}
}
