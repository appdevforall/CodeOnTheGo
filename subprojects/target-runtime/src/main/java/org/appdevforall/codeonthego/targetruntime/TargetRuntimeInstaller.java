package org.appdevforall.codeonthego.targetruntime;

import android.app.Application;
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

/**
 * Starts {@link TargetRuntime} before Application.onCreate, the way LogSenderInstaller starts LogSender. Never lets a failure reach the app's start-up.
 *
 * Also CoGo's way to arm the debugger (ADFA-7162). Exported: {@link #call} reaches a stopped app (the call starts it) and runs on a binder thread even while Application.onCreate hangs or throws (ADFA-7719 P0-b). Every method checks the caller with {@link CallerCheck}, uid and signing certificate, and serves only a debuggable build; a refusal or an unknown method throws SecurityException. The data methods always throw.
 *
 * The constants below are the contract with CoGo's launcher, which declares the same values.
 */
public final class TargetRuntimeInstaller extends ContentProvider {

	/** Appended to the applicationId to form this provider's authority. */
	public static final String AUTHORITY_SUFFIX = ".cotg-target-runtime";

	/** Writes the JDWP marker for the next start of the main process. Arg: the port, in decimal. Reply: {@link #KEY_ARMED}. */
	public static final String METHOD_ARM_JDWP = "armJdwp";

	/** Kills this process. The caller sees DeadObjectException instead of a reply; that is the death signal it waits for. */
	public static final String METHOD_EXIT_PROCESS = "exitProcess";

	/** Answers while the process lives. Reply: {@link #KEY_PID}. */
	public static final String METHOD_PING = "ping";

	/** Boolean: whether {@link #METHOD_ARM_JDWP} wrote the marker. False for a port outside 1-65535 or a failed write. */
	public static final String KEY_ARMED = "armed";

	/** Int: this process's pid. */
	public static final String KEY_PID = "pid";

	private static SecurityException noData() {
		return new SecurityException("The CoGo target runtime serves no data");
	}

	private volatile ProviderCalls calls;

	@Override
	public Bundle call(String method, String arg, Bundle extras) {
		return calls().call(Binder.getCallingUid(), method, arg);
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
		try {
			TargetRuntime.install((Application) getContext().getApplicationContext());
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
			boolean debuggable = (info.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
			// Debuggable only: a profileable release build (ADFA-7190 Phase 4) exposes nothing here.
			boolean eligible = TargetRuntime.isEligible(context.getPackageName(), debuggable, false);
			final Context appContext = context.getApplicationContext();
			current = new ProviderCalls(CallerCheck.forApp(context), eligible, new File(info.dataDir), ProcessNames.mainProcess(info), new Runnable() {

				@Override
				public void run() {
					ProcessExit.exit(appContext);
				}
			});
			calls = current;
		}
		return current;
	}
}
