package org.appdevforall.codeonthego.targetruntime;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * The app's {@link ITargetControl}. One instance serves both routes CoGo can reach it by: the {@link ITargetControlHost#connect} callback and a direct bind of {@link TargetControlService}.
 *
 * Every call first checks the caller with {@link CallerCheck} (CoGo's package and its baked signing certificate), because the exported service lets any app on the device bind this binder.
 */
final class TargetControlBinder extends ITargetControl.Stub {

	static boolean isProfileableByShell(ApplicationInfo info) {
		return Build.VERSION.SDK_INT >= 29 && info.isProfileableByShell();
	}

	private final Context appContext;

	/** Built on the first call, so the runtime's start-up does no PackageManager lookups. */
	private volatile CallerCheck callers;

	TargetControlBinder(Context appContext) {
		this.appContext = appContext;
	}

	@Override
	public boolean armJdwp(int port) {
		enforceIde("armJdwp");
		ApplicationInfo info = appContext.getApplicationInfo();
		DebugGate.require(info.flags, "armJdwp");
		return JdwpMarker.arm(new File(info.dataDir), port, ProcessNames.mainProcess(info));
	}

	@Override
	public String cpuStat() {
		enforceIde("cpuStat");
		FileInputStream in = null;
		try {
			in = new FileInputStream("/proc/self/stat");
			ByteArrayOutputStream bytes = new ByteArrayOutputStream();
			Streams.copy(in, bytes);
			return bytes.toString("US-ASCII");
		} catch (IOException e) {
			RuntimeLog.w("Could not read /proc/self/stat", e);
			return null;
		} finally {
			Streams.closeQuietly(in);
		}
	}

	/**
	 * Dumps through a file in the app's cache, because the public Debug.dumpHprofData takes a path. Whether the hidden file-descriptor overload can be used instead is ADFA-7719's S3.
	 */
	@Override
	public void dumpHeap(ParcelFileDescriptor out) {
		// The descriptor belongs to this process from the moment it arrives, so close it on every
		// exit, including a rejected caller.
		File dump = null;
		InputStream in = null;
		OutputStream sink = null;
		try {
			enforceIde("dumpHeap");
			if (out == null) {
				throw new IllegalArgumentException("No file descriptor to dump into");
			}
			dump = new File(appContext.getCacheDir(), "cotg-heap-" + Process.myPid() + ".hprof");
			sink = new ParcelFileDescriptor.AutoCloseOutputStream(out);
			Debug.dumpHprofData(dump.getAbsolutePath());
			in = new FileInputStream(dump);
			Streams.copy(in, sink);
		} catch (IOException e) {
			RuntimeLog.w("Heap dump failed", e);
			throw new IllegalStateException("Heap dump failed: " + e.getMessage());
		} finally {
			Streams.closeQuietly(in);
			// Closing the stream closes the descriptor it wraps; close the descriptor directly only
			// when no stream was made.
			Streams.closeQuietly(sink != null ? sink : out);
			if (dump != null) {
				dump.delete();
			}
		}
	}

	@Override
	public void exitProcess() {
		enforceIde("exitProcess");
		DebugGate.require(appContext.getApplicationInfo().flags, "exitProcess");
		RuntimeLog.i("CoGo asked this process to exit");
		ProcessExit.exit(appContext);
	}

	@Override
	public Bundle getProcessInfo() {
		enforceIde("getProcessInfo");
		ApplicationInfo info = appContext.getApplicationInfo();
		Bundle bundle = new Bundle();
		bundle.putInt("pid", Process.myPid());
		bundle.putInt("uid", Process.myUid());
		bundle.putString("packageName", appContext.getPackageName());
		bundle.putString("processName", ProcessNames.current());
		bundle.putBoolean("debuggable", (info.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0);
		bundle.putBoolean("profileableByShell", isProfileableByShell(info));
		return bundle;
	}

	@Override
	public int interfaceVersion() {
		enforceIde("interfaceVersion");
		return INTERFACE_VERSION;
	}

	private void enforceIde(String op) {
		CallerCheck current = callers;
		if (current == null) {
			current = CallerCheck.forApp(appContext);
			callers = current;
		}
		current.enforce(Binder.getCallingUid(), op);
	}
}
