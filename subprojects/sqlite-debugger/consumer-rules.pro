# JNI_OnLoad registers these by name, and the native code builds this exception
-keep class org.appdevforall.sqlitedebugger.engine.NativeBridge { *; }
-keep class org.appdevforall.sqlitedebugger.engine.DebugEngineException { <init>(int, java.lang.String); }
# An app's sqlite-android.aar can be older than this class; RequeryStatementHook handles that when it runs
-dontwarn io.requery.android.database.sqlite.SQLiteStatementHook
