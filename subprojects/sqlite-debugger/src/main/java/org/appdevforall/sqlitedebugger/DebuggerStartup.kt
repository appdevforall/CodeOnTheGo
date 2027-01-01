package org.appdevforall.sqlitedebugger

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import org.appdevforall.sqlitedebugger.engine.ExpressionCheck
import org.appdevforall.sqlitedebugger.engine.NativeDebugEngine
import org.appdevforall.sqlitedebugger.engine.NativeSqliteMessages
import org.appdevforall.sqlitedebugger.engine.QuickJs
import org.appdevforall.sqlitedebugger.engine.RequeryStatementHook
import org.appdevforall.sqlitedebugger.engine.ScriptIo
import org.appdevforall.sqlitedebugger.engine.StatementArrayEditor
import org.appdevforall.sqlitedebugger.engine.StatementArrayQuery
import org.appdevforall.sqlitedebugger.engine.StatementBreakpoints
import org.appdevforall.sqlitedebugger.engine.TableConditionCheck
import org.appdevforall.sqlitedebugger.mcp.BreakpointTools
import org.appdevforall.sqlitedebugger.mcp.DatabaseTools
import org.appdevforall.sqlitedebugger.mcp.McpHttp
import org.appdevforall.sqlitedebugger.mcp.McpProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Starts the debugger when the app's process starts. Refuses to run in a build that is not
 * debuggable, so a release build that includes this library by mistake crashes at once instead of
 * opening a local server.
 */
class DebuggerStartup : ContentProvider() {
	override fun onCreate(): Boolean {
		val context = context ?: return false
		check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
			"The SQLite debugger is in a build that is not debuggable. Remove it from release builds."
		}
		val screens = AppScreens()
		(context.applicationContext as? Application)?.registerActivityLifecycleCallbacks(screens)
		val databaseDir = File(context.applicationInfo.dataDir, "databases")
		// Throwable, not Exception: a missing library is an UnsatisfiedLinkError, and an Error that
		// escapes here kills the host app. A debugger that cannot start is disabled, never a crash.
		try {
			// Synchronous: an app that opens its database in Application.onCreate or another
			// provider would otherwise be missed.
			val engine = NativeDebugEngine()
			engine.install()
			// Not the main thread, which a breakpoint can hold.
			val handler = Handler(HandlerThread("sqlite-debugger-client").apply { start() }.looper)
			val notices = ConditionNotices(handler, NoticeWindow(context, screens))
			val breakpoints = breakpoints(context, engine, handler, screens, notices)
			thread(name = "sqlite-debugger-start", isDaemon = true) {
				try {
					startServer(context, engine, databaseDir, handler, breakpoints, notices)
				} catch (t: Throwable) {
					Log.e(TAG, "could not start the server", t)
				}
			}
		} catch (t: Throwable) {
			Log.e(TAG, "the SQLite debugger is disabled", t)
		}
		return true
	}

	/**
	 * With the breakpoints saved by an earlier process, so that they also pause what the app runs as it starts. That
	 * needs the file read here, on the main thread: a few kB, and only if there are any.
	 */
	private fun breakpoints(
		context: Context,
		engine: NativeDebugEngine,
		handler: Handler,
		screens: AppScreens,
		notices: ConditionNotices,
	): StatementBreakpoints {
		// Not in the app's backup: a breakpoint would come back on another phone.
		val file = BreakpointFile(File(context.noBackupFilesDir, BreakpointFile.NAME))
		return StatementBreakpoints(
			RequeryStatementHook,
			engine::tableAccess,
			engine::parameterColumns,
			engine::explainStatement,
			engine::changedRows,
			onMainThread = { Looper.myLooper() == Looper.getMainLooper() },
			log = { message, t -> Log.w(TAG, message, t) },
			strandedListener = StrandedCountdown(handler, CountdownWindow(context, screens), StrandedCrash()),
			conditionNotice = notices,
			save = file::save,
			scriptIo = ScriptIo { context.filesDir },
			messages = NativeSqliteMessages,
		).apply { restore(file.load()) }
	}

	private fun startServer(
		context: Context,
		engine: NativeDebugEngine,
		databaseDir: File,
		handler: Handler,
		breakpoints: StatementBreakpoints,
		notices: ConditionNotices,
	) {
		val app = appInfo(context)
		// One line per tool call (name, timings, outcome), so a slow or cancelled call can be traced in logcat.
		val tools =
			DatabaseTools(
				engine,
				databaseDir,
				environment = { JSONObject().put("app", app).put("device", deviceInfo()) },
				log = { Log.i(TAG, it) },
			)
		val clientLink = ClientLink(breakpoints::setClientLost)
		val breakpointTools =
			BreakpointTools(
				breakpoints,
				TableConditionCheck(engine),
				StatementArrayQuery(engine),
				StatementArrayEditor(engine),
				ExpressionCheck(engine),
				QuickJs,
				log = { Log.i(TAG, it) },
			)
		val token = McpHttp.newToken()
		val protocol =
			McpProtocol(
				tools.tools() + breakpointTools.tools(),
				"1",
				{ UUID.randomUUID().toString() },
				postTimeLimitMs = DatabaseTools.DEADLINE_MS,
				notices = notices::take,
			)
		val http = McpHttp(protocol, { token }, log = { Log.w(TAG, it) })
		http.start()
		port = http.boundPort
		endpointToken = token
		Log.i(TAG, "listening on 127.0.0.1:${http.boundPort} (pid ${Process.myPid()})")
		EndpointBroadcast.sendAndListen(context, token, http.boundPort, handler, clientLink::connect)
	}

	/**
	 * get_template_variables' app object. No build type: AGP 8 generates no BuildConfig by default, and nothing else
	 * tells the library the app's variant. Only the package when the package manager fails: the server still starts.
	 */
	private fun appInfo(context: Context): JSONObject {
		val app = JSONObject().put("package", context.packageName)
		val info =
			try {
				context.packageManager.getPackageInfo(context.packageName, 0)
			} catch (e: Exception) {
				Log.w(TAG, "could not read the app's version", e)
				return app
			}
		val versionCode =
			if (Build.VERSION.SDK_INT >= 28) {
				info.longVersionCode
			} else {
				@Suppress("DEPRECATION")
				info.versionCode.toLong()
			}
		return app
			.put("version_name", info.versionName ?: JSONObject.NULL)
			.put("version_code", versionCode)
	}

	/** Read on each call: the user can change the locale while the app runs. */
	private fun deviceInfo(): JSONObject =
		JSONObject()
			.put("api_level", Build.VERSION.SDK_INT)
			.put("abi", Build.SUPPORTED_ABIS.firstOrNull() ?: JSONObject.NULL)
			.put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
			.put("locale", Locale.getDefault().toLanguageTag())

	override fun query(
		uri: Uri,
		projection: Array<String>?,
		selection: String?,
		selectionArgs: Array<String>?,
		sortOrder: String?,
	): Cursor? = null

	override fun getType(uri: Uri): String? = null

	override fun insert(
		uri: Uri,
		values: ContentValues?,
	): Uri? = null

	override fun delete(
		uri: Uri,
		selection: String?,
		selectionArgs: Array<String>?,
	): Int = 0

	override fun update(
		uri: Uri,
		values: ContentValues?,
		selection: String?,
		selectionArgs: Array<String>?,
	): Int = 0

	companion object {
		private const val TAG = "SqliteDebugger"

		/** Set once the server listens. */
		@Volatile var port: Int = 0
			private set

		@Volatile var endpointToken: String? = null
			private set
	}
}
