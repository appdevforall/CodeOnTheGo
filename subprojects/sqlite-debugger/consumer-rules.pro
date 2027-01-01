# JNI_OnLoad registers these by name, and the native code builds this exception
-keep class org.appdevforall.sqlitedebugger.engine.NativeBridge { *; }
-keep class org.appdevforall.sqlitedebugger.engine.JavaScriptBridge { *; }
-keep class org.appdevforall.sqlitedebugger.engine.JavaScriptHost { *; }
-keep class org.appdevforall.sqlitedebugger.engine.DebugEngineException { <init>(int, java.lang.String); }
# An app's sqlite-android.aar can be older than this class; RequeryStatementHook handles that when it runs
-dontwarn io.requery.android.database.sqlite.SQLiteStatementHook
# RoomArrayPlan and RoomArrayReader find these by name
-keep class androidx.room.util.SQLiteConnectionUtil { *; }
-keep interface androidx.sqlite.SQLiteConnection
-keep interface androidx.sqlite.SQLiteStatement { *; }
-keepclassmembers interface androidx.sqlite.db.SupportSQLiteProgram { *; }
-keepclassmembers class androidx.room.EntityInsertionAdapter, androidx.room.EntityDeletionOrUpdateAdapter, androidx.room.EntityInsertAdapter, androidx.room.EntityDeleteOrUpdateAdapter, androidx.room.SharedSQLiteStatement {
	*** createQuery();
	*** bind(...);
}
