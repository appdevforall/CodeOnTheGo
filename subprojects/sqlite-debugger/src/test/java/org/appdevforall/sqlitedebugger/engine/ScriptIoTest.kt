package org.appdevforall.sqlitedebugger.engine

import com.google.common.truth.Truth.assertThat
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class ScriptIoTest {
	@get:Rule val folder = TemporaryFolder()

	private val io by lazy { ScriptIo { folder.root } }
	private val goOn = CountDownLatch(1)
	private val requests = CopyOnWriteArrayList<String>()
	private val types = CopyOnWriteArrayList<String>()
	private val server =
		HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
			executor = Executors.newCachedThreadPool()
			createContext("/") { exchange ->
				val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
				requests += "${exchange.requestMethod} ${exchange.requestHeaders.getFirst("X")} $body"
				types += exchange.requestHeaders.getFirst("Content-Type").orEmpty()
				if (exchange.requestURI.path == "/slow") goOn.await()
				val answer = if (exchange.requestURI.path == "/latin") byteArrayOf(0xe9.toByte()) else "caf\u00e9".toByteArray()
				if (exchange.requestURI.path == "/latin") {
					exchange.responseHeaders.add("Content-Type", "text/plain; Charset=\"ISO-8859-1\"; x=y")
				}
				exchange.sendResponseHeaders(if (exchange.requestURI.path == "/none") 404 else 200, answer.size.toLong())
				exchange.responseBody.use { it.write(answer) }
			}
			start()
		}
	private val address = "http://127.0.0.1:${server.address.port}"

	@After
	fun stop() {
		goOn.countDown()
		server.stop(0)
	}

	private fun call(
		name: String,
		vararg args: Any?,
	) = io.function(name)!!(arrayOf(*args))

	private fun get(
		path: String,
		limitMs: Long = 0,
	) = call("http", "GET", address + path, null, limitMs) as Array<*>

	@Test
	fun filesAreInTheAppsDirectoryUnlessThePathIsAbsolute() {
		assertThat(call("file.exists", "a.txt")).isEqualTo(false)
		call("file.write", "a.txt", "caf\u00e9")
		call("file.append", "a.txt", "!")
		assertThat(folder.root.resolve("a.txt").readText()).isEqualTo("caf\u00e9!")
		assertThat(call("file.read", folder.root.resolve("a.txt").path)).isEqualTo("caf\u00e9!")
		call("file.write", "b", byteArrayOf(1, -1))
		assertThat(call("file.readBytes", "b") as ByteArray).isEqualTo(byteArrayOf(1, -1))
		assertThat(call("file.list", ".") as Array<*>).isEqualTo(arrayOf("a.txt", "b"))
		assertThrows(IOException::class.java) { call("file.read", "c") }
		assertThrows(IOException::class.java) { call("file.list", "b") }
		assertThrows(IllegalArgumentException::class.java) { call("file.read", 5L) }
		folder.root.resolve("big").writeBytes(ByteArray((8 shl 20) + 1))
		assertThat(assertThrows(IOException::class.java) { call("file.read", "big") }).hasMessageThat().contains("more than 8 MB")
		assertThat(io.function("file.delete")).isNull()
	}

	@Test
	fun aRequestGivesItsAnswerAlsoForAnError() {
		val (status, headers, text) = get("/")
		assertThat(status).isEqualTo(200L)
		assertThat(text).isEqualTo("caf\u00e9")
		assertThat((headers as Array<*>).toList()).containsAtLeast("content-length", "5").inOrder()
		assertThat(get("/latin")[2]).isEqualTo("\u00e9")
		assertThat(get("/none").let { it[0] to it[2] }).isEqualTo(404L to "caf\u00e9")
		call("http", "POST", "$address/", "b\u00f6dy", 0L, "Content-Type", "application/json", "X", "y", "content-type", "a/b")
		assertThat(requests.last()).isEqualTo("POST y b\u00f6dy")
		// The script's own comes after the one it has without.
		assertThat(types.last()).isEqualTo("a/b")
		assertThrows(IllegalArgumentException::class.java) { call("http", "GET", "file:///etc/hosts", null, 0L) }
	}

	@Test
	fun aRequestEndsAtItsTimeLimit() {
		val start = System.nanoTime()
		val error = assertThrows(IOException::class.java) { get("/slow", 200) }
		assertThat(error).hasMessageThat().isAnyOf("no answer within 200 ms", "Read timed out")
		assertThat((System.nanoTime() - start) / 1_000_000).isIn(190L..3000L)
	}

	@Test
	fun anInterruptFromBeforeIsTheAppsOwn() {
		Thread.currentThread().interrupt()
		try {
			assertThat(get("/")[0]).isEqualTo(200L)
		} finally {
			assertThat(Thread.interrupted()).isTrue()
		}
	}

	@Test
	fun anInterruptEndsTheWaitAndStays() {
		var message: String? = null
		var interrupted = false
		val app =
			thread {
				message = runCatching { get("/slow", 60_000) }.exceptionOrNull()?.message
				interrupted = Thread.currentThread().isInterrupted
			}
		while (requests.isEmpty()) Thread.sleep(5)
		app.interrupt()
		app.join(5_000)
		assertThat(app.isAlive).isFalse()
		assertThat(message).isEqualTo("interrupted")
		assertThat(interrupted).isTrue()
	}
}
