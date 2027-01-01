package org.appdevforall.sqlitedebugger.engine;

/** Stands in for the Kotlin object, so that test.sh needs no Kotlin compiler. */
public class JavaScriptBridge {
	public static native byte[] check(byte[] source);

	public static native byte[] evaluate(byte[] source, Object[] args, Object[] names, Object[] stored, int limitMs, long run);

	public static native void stop(long run);
}
