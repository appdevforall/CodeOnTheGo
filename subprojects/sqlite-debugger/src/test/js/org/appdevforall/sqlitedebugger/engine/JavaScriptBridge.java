package org.appdevforall.sqlitedebugger.engine;

/** Stands in for the Kotlin object, so that test.sh needs no Kotlin compiler. */
public class JavaScriptBridge {
	/** As the Kotlin one. */
	public static Object[] call(JavaScriptHost host, String name, Object[] args) {
		try {
			return new Object[]{null, host.call(name, args)};
		} catch (Throwable t) {
			return new Object[]{t.getMessage(), null};
		}
	}

	public static native byte[] check(byte[] source);

	public static native byte[] evaluate(byte[] source, Object[] args, Object[] names, Object[] stored, JavaScriptHost host, int limitMs, long run);

	public static native void stop(long run);
}
