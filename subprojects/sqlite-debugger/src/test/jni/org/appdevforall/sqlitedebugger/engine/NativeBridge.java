package org.appdevforall.sqlitedebugger.engine;

/**
 * Stands in for NativeBridge.kt in the host JNI test (test.sh): the same class name and native signatures, which sqlitedbg_jni.c registers by name in JNI_OnLoad, so a Java-only toolchain can run the real C. test.sh checks that the native names here match the ones in NativeBridge.kt.
 */
public final class NativeBridge {
	public static native void abortTransaction(long sqlite3) throws DebugEngineException;

	public static native boolean beginUndo(long sqlite3, byte[] sqlUtf8) throws DebugEngineException;

	public static native long changedRows(long sqlite3, byte[] sqlUtf8) throws DebugEngineException;

	public static native void close(long handle);

	public static native String columnType(long sqlite3, byte[] table, byte[] column);

	public static native Object[] connections();

	public static native void endAbortedTransaction(long sqlite3) throws DebugEngineException;

	public static native void endUndo(long sqlite3, boolean undo) throws DebugEngineException;

	public static native boolean evaluate(long sqlite3, String sql, Object[] args) throws DebugEngineException;

	public static native Object[] execute(long handle, String sql, Object[] args, byte[][] names, int maxRows, int maxTextBytes,
			int maxBlobBytes, int maxTotalBytes, long deadlineMillis) throws DebugEngineException;

	public static native String[] explainStatement(long sqlite3, byte[] sqlUtf8, int maxBytes) throws DebugEngineException;

	public static native int install();

	public static native boolean interrupt(long handle);

	public static native void interruptApp(long sqlite3);

	public static native void keepMessages(boolean on);

	public static native long openServer(byte[] path, boolean writable) throws DebugEngineException;

	public static native String[] parameterColumns(long sqlite3, String sql, int count) throws DebugEngineException;

	public static native String parseTree(long handle, String sql, int maxBytes) throws DebugEngineException;

	public static native void pauseWithLocks(boolean begins);

	public static native Object[] query(long handle, String sql, Object[] args, byte[][] names, long offset, int maxRows, int maxTextBytes,
			int maxBlobBytes, int maxTotalBytes, long deadlineMillis)
			throws DebugEngineException;

	public static native void readEvents(long after, byte[] buf, long[] out);

	public static native Object[] runAsGuest(long sqlite3, String sql, byte[] sqlUtf8, Object[] args, byte[][] names, long offset,
			int maxRows, int maxTextBytes, int maxBlobBytes, int maxTotalBytes, long deadlineMillis, boolean writes) throws DebugEngineException;

	public static native boolean running(long sqlite3);

	public static native void setClientConnected(boolean connected);

	public static native void setRowCapture(int maxRowsPerStatement, int maxValueBytes, int maxRowBytes);

	public static native String[] suggestIndexes(long handle, byte[] sqlUtf8, int sample, long deadlineMillis) throws DebugEngineException;

	public static native Object[] tableAccess(long sqlite3, String sql) throws DebugEngineException;

	public static native String[] takeMessages();

	public static native void trackChanges(long sqlite3, boolean on) throws DebugEngineException;

	public static native int transaction(long sqlite3);

	public static native long waitedOutMs(long sqlite3);

	public static native void waitOutPauses(long sqlite3, boolean on) throws DebugEngineException;

	private NativeBridge() {}
}
