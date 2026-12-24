package org.appdevforall.codeonthego.git.core

import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.errors.CompoundException
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.ProgressMonitor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

class StopOnReadTest {
	@get:Rule
	val tmp = TemporaryFolder()

	private lateinit var server: ServerSocket

	@Before
	fun setup() {
		mockkStatic(android.util.Log::class)
		every { android.util.Log.e(any(), any()) } returns 0
		every { android.util.Log.e(any(), any(), any()) } returns 0
	}

	@After
	fun tearDown() {
		unmockkStatic(android.util.Log::class)
		if (::server.isInitialized) server.close()
	}

	@Test
	fun `a stream reads until stopped, and then fails`() {
		var stopped = false
		val stream = StopOnRead.Stream(ByteArrayInputStream(ByteArray(10) { it.toByte() }), { stopped })

		assertEquals(0, stream.read())
		assertEquals(4, stream.read(ByteArray(4)))
		stopped = true

		assertThrows(InterruptedIOException::class.java) { stream.read() }
		assertThrows(InterruptedIOException::class.java) { stream.read(ByteArray(4)) }
		assertThrows(InterruptedIOException::class.java) { stream.skip(1) }
	}

	@Test
	fun `a stopped clone fails at its next read, inside one large object`() {
		val pack = servedRepository(tmp.newFolder("repo.git"))
		val dest = File(tmp.root, "clone")
		val stopped = AtomicBoolean(false)
		val clone =
			Thread {
				// Even a monitor that asks to cancel cannot act inside one object: only a read can.
				val monitor =
					object : ProgressMonitor {
						override fun start(totalTasks: Int) = Unit

						override fun beginTask(
							title: String?,
							totalWork: Int,
						) = Unit

						override fun update(completed: Int) = Unit

						override fun endTask() = Unit

						override fun isCancelled() = stopped.get()

						override fun showDuration(enabled: Boolean) = Unit
					}
				runBlocking {
					GitRepositoryManager.cloneRepository(url, dest, progressMonitor = monitor) { stopped.get() }
				}
			}
		val thrown = AtomicReference<Throwable>()
		clone.setUncaughtExceptionHandler { _, e -> thrown.set(e) }

		clone.start()
		val deadline = System.currentTimeMillis() + 10_000
		while (sent.get() < 200_000 && System.currentTimeMillis() < deadline) Thread.sleep(10)
		// Else what follows would pass for a clone that failed on its own, before the large object.
		assertTrue("the pack did not start to arrive", sent.get() >= 200_000)
		assertTrue("the clone ended before its stop", clone.isAlive)
		stopped.set(true)
		clone.join(3_000)

		assertFalse("the clone ran on after its stop", clone.isAlive)
		assertTrue(
			"the clone did not fail at a stopped read: ${thrown.get()}",
			failures(thrown.get()).any { it is InterruptedIOException },
		)
		assertTrue("the whole pack was sent", sent.get() < pack.length() / 2)
	}

	/**
	 * [t] and every failure behind it. JGit's dumb fetch tries an object more than one way, and when more
	 * than one way fails it keeps them all in a [CompoundException], which is not a cause chain.
	 */
	private fun failures(t: Throwable?): Sequence<Throwable> =
		if (t == null) {
			emptySequence()
		} else {
			sequenceOf(t) + failures(t.cause) +
				(t as? CompoundException)
					?.allCauses
					.orEmpty()
					.asSequence()
					.flatMap { failures(it) }
		}

	private val sent = AtomicLong()
	private lateinit var url: String

	/**
	 * A bare repository holding one 4 MB object, served over dumb HTTP at about 400 KB a second, so its pack
	 * takes some ten seconds to send. Returns the pack.
	 */
	private fun servedRepository(bare: File): File {
		val work = tmp.newFolder("work")
		val me = PersonIdent("test", "test@example.invalid")
		Git.init().setDirectory(work).setInitialBranch("main").call().use { git ->
			File(work, "blob.bin").writeBytes(Random(1).nextBytes(4_000_000))
			git.add().addFilepattern(".").call()
			git
				.commit()
				.setMessage("init")
				.setAuthor(me)
				.setCommitter(me)
				.setSign(false)
				.call()
		}
		bare.deleteRecursively()
		Git
			.cloneRepository()
			.setURI(work.toURI().toString())
			.setDirectory(bare)
			.setBare(true)
			.call()
			.use { git ->
				val head = git.repository.resolve("refs/heads/main").name
				File(bare, "info").mkdirs()
				File(bare, "info/refs").writeText("$head\trefs/heads/main\n")
			}
		val pack = File(bare, "objects/pack").listFiles()!!.single { it.name.endsWith(".pack") }
		File(bare, "objects/info").mkdirs()
		File(bare, "objects/info/packs").writeText("P ${pack.name}\n\n")

		server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
		url = "http://127.0.0.1:${server.localPort}/"
		Thread {
			while (!server.isClosed) {
				val socket = runCatching { server.accept() }.getOrNull() ?: break
				Thread { serve(socket, bare) }.start()
			}
		}.start()
		return pack
	}

	private fun serve(
		socket: Socket,
		root: File,
	) {
		socket.use { serveOn(it, root) }
	}

	private fun serveOn(
		socket: Socket,
		root: File,
	) {
		val input = socket.getInputStream().bufferedReader()
		val path =
			input
				.readLine()
				?.split(" ")
				?.getOrNull(1)
				?.substringBefore('?') ?: return
		while (!input.readLine().isNullOrEmpty()) Unit
		val file = File(root, path.trimStart('/'))
		val out = socket.getOutputStream()
		if (!file.isFile) {
			out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
			return
		}
		out.write("HTTP/1.1 200 OK\r\nContent-Length: ${file.length()}\r\nConnection: close\r\n\r\n".toByteArray())
		val slow = file.name.endsWith(".pack")
		runCatching {
			file.inputStream().use { body ->
				val buf = ByteArray(8192)
				while (true) {
					val n = body.read(buf)
					if (n < 0) break
					out.write(buf, 0, n)
					out.flush()
					if (slow) {
						sent.addAndGet(n.toLong())
						Thread.sleep(20)
					}
				}
			}
		}
	}
}
