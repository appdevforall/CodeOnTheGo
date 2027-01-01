package org.appdevforall.sqlitedebugger.engine

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.util.concurrent.ExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Files and network for a breakpoint's JavaScript (ADFA-7872). Android allows no network on the main thread, and an app's StrictMode can
 * forbid files there, so each call runs on a thread of its own while the script waits. That wait can always be ended.
 *
 * @param root where a relative path starts.
 */
class ScriptIo(
	private val root: () -> File,
) {
	private val threads =
		ThreadPoolExecutor(0, Int.MAX_VALUE, 10, TimeUnit.SECONDS, SynchronousQueue()) { task ->
			Thread(task, "sqlite-debugger-script").apply { isDaemon = true }
		}

	/** As [JavaScriptHost.call]; null if it has no function [name]. */
	fun function(name: String): ((Array<Any?>) -> Any?)? =
		when (name) {
			"file.read" -> { a -> wait { file(a).inputStream().use(::readAll).toString(Charsets.UTF_8) } }
			"file.readBytes" -> { a -> wait { file(a).inputStream().use(::readAll) } }
			"file.write" -> { a -> wait { write(a, append = false) } }
			"file.append" -> { a -> wait { write(a, append = true) } }
			"file.exists" -> { a -> wait { file(a).exists() } }
			"file.list" -> { a -> wait { list(a) } }
			"http" -> ::http
			else -> null
		}

	private fun file(args: Array<Any?>): File {
		val path = args.getOrNull(0) as? String ?: throw IllegalArgumentException("the path must be a text")
		// Resolves an absolute path to itself.
		return root().resolve(path)
	}

	private fun write(
		args: Array<Any?>,
		append: Boolean,
	): Any? {
		FileOutputStream(file(args), append).use { it.write(bytes(args[1])) }
		return true
	}

	private fun list(args: Array<Any?>): Any? {
		val file = file(args)
		val names = file.list() ?: throw IOException("$file: not a directory that the app can read")
		return arrayOf<Any?>(*names.sortedArray())
	}

	/** Method, URL, body or null, time limit or 0, and then each header's name and value. Returns status, headers in the same way, and text. */
	private fun http(args: Array<Any?>): Any? {
		val url = args[1] as? String ?: throw IllegalArgumentException("the URL must be a text")
		val limitMs = ((args[3] as? Number)?.toLong() ?: 0).let { if (it <= 0) HTTP_LIMIT_MS else it.coerceAtMost(MAX_HTTP_LIMIT_MS) }
		val connection =
			URL(url).openConnection() as? HttpURLConnection ?: throw IllegalArgumentException("$url: not an http or https address")
		connection.connectTimeout = limitMs.toInt()
		connection.readTimeout = limitMs.toInt()
		connection.requestMethod = args[0] as String
		for (i in 4 until args.size - 1 step 2) connection.setRequestProperty(args[i].toString(), args[i + 1].toString())
		return wait(limitMs, { connection.disconnect() }) {
			try {
				args[2]?.let { body ->
					connection.doOutput = true
					connection.outputStream.use { it.write(bytes(body)) }
				}
				val status = connection.responseCode
				val body = (if (status >= 400) connection.errorStream else connection.inputStream)?.use(::readAll) ?: ByteArray(0)
				val headers =
					connection.headerFields.filterKeys { it != null }.flatMap { (name, values) ->
						listOf(name.lowercase(), values.joinToString(", "))
					}
				arrayOf(status.toLong(), arrayOf<Any?>(*headers.toTypedArray()), body.toString(charsetOf(connection.contentType)))
			} finally {
				connection.disconnect()
			}
		}
	}

	private fun charsetOf(contentType: String?): Charset {
		val name =
			contentType
				?.split(';')
				?.map(String::trim)
				?.firstOrNull { it.startsWith("charset=", ignoreCase = true) }
				?.substringAfter('=')
				?.trim(' ', '"')
				.orEmpty()
		return runCatching { Charset.forName(name) }.getOrDefault(Charsets.UTF_8)
	}

	private fun bytes(value: Any?) = value as? ByteArray ?: value.toString().toByteArray(Charsets.UTF_8)

	private fun readAll(from: InputStream): ByteArray {
		val all = java.io.ByteArrayOutputStream()
		val buffer = ByteArray(8192)
		while (true) {
			val n = from.read(buffer)
			if (n < 0) return all.toByteArray()
			all.write(buffer, 0, n)
			if (all.size() > MAX_BYTES) throw IOException("more than ${MAX_BYTES shr 20} MB, too much for a script")
		}
	}

	/** What [work] returns or throws on another thread. An interrupt ends the wait, and [cancel] the work, if that can be. */
	private fun wait(
		limitMs: Long = 0,
		cancel: () -> Unit = {},
		work: () -> Any?,
	): Any? {
		val task = threads.submit(work)
		// One from before is the app's and would end every wait at once. ConditionRuns interrupts again and again.
		val interrupted = Thread.interrupted()

		fun giveUp() {
			task.cancel(true)
			// It can wait for what the work does.
			threads.execute { runCatching(cancel) }
		}
		try {
			return if (limitMs > 0) task.get(limitMs, TimeUnit.MILLISECONDS) else task.get()
		} catch (e: ExecutionException) {
			throw e.cause ?: e
		} catch (e: TimeoutException) {
			giveUp()
			throw IOException("no answer within $limitMs ms")
		} catch (e: InterruptedException) {
			giveUp()
			Thread.currentThread().interrupt()
			throw IOException("interrupted")
		} finally {
			if (interrupted) Thread.currentThread().interrupt()
		}
	}

	private companion object {
		const val HTTP_LIMIT_MS = 10_000L
		const val MAX_HTTP_LIMIT_MS = 600_000L
		const val MAX_BYTES = 8 shl 20
	}
}
