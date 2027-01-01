package org.appdevforall.sqlitedebugger.engine;

/** Stands in for the Kotlin interface. */
public interface JavaScriptHost {
	Object call(String name, Object[] args) throws Exception;
}
