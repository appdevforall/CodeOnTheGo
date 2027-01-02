package org.appdevforall.codeonthego.lsp.java.debug

import android.net.TrafficStats
import com.google.common.truth.Truth.assertThat
import com.sun.jdi.Bootstrap
import com.sun.jdi.VirtualMachine
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Who gets through the debugger's port, against a real VM of this computer's JDK (ADFA-7720). */
class JDWPListenerThreadTest {
	private val state = ListenerState(mockk(relaxed = true))
	private val vms = LinkedBlockingQueue<VirtualMachine>()
	private val cutOff = LinkedBlockingQueue<Int>()
	private val processes = mutableListOf<Process>()
	private val sockets = mutableListOf<Socket>()
	private val commands = AtomicInteger()

	@Before
	fun openPort() {
		mockkStatic(TrafficStats::class)
		every { TrafficStats.getThreadStatsTag() } returns 0
		every { TrafficStats.setThreadStatsTag(any()) } just runs
		state.startListening()
	}

	@After
	fun tearDown() {
		state.close()
		sockets.forEach { it.close() }
		processes.forEach { it.destroyForcibly() }
		unmockkAll()
	}

	@Test
	fun `a stranger that says nothing keeps the app out for no moment`() {
		connect()
		listen(limit = 60.seconds)
		startApp()

		val app = checkNotNull(vms.poll(30, SECONDS))
		assertThat(cutOff).isEmpty()

		// Each command is announced, so that a frozen app can be woken for it.
		val before = commands.get()
		app.allThreads()
		assertThat(commands.get()).isGreaterThan(before)
	}

	@Test
	fun `strangers that say nothing, at once or after the greeting, are cut off, and the app gets in after them`() {
		listen(limit = 3.seconds)
		val silent = connect()
		val greeting = connect().apply { getOutputStream().write("JDWP-Handshake".toByteArray()) }

		val ports = listOf(cutOff.poll(20, SECONDS), cutOff.poll(20, SECONDS))
		assertThat(ports).containsExactly(silent.localPort, greeting.localPort)
		// JDI has sent the second one commands, but it is not the app.
		assertThat(commands.get()).isEqualTo(0)
		silent.assertClosed()
		greeting.assertClosed()

		startApp()
		assertThat(vms.poll(30, SECONDS)).isNotNull()
	}

	@Test
	fun `an error while a silent stranger is cut off does not keep the app out`() {
		// Connected at both ends, so that a read waits.
		val silence = PipedOutputStream()
		val nothing = PipedInputStream(silence)
		val broken =
			object : Socket() {
				override fun getInputStream() = nothing

				override fun getOutputStream() = ByteArrayOutputStream()

				override fun close(): Unit = throw IOException("broken")
			}
		val listener =
			mockk<ListenerState> {
				every { isListening } answers { state.isListening }
				every { accept() } returns broken andThenAnswer { state.accept() }
			}
		listen(limit = 1.seconds, listener = listener)
		connect()

		// Both are cut off by the same timer, one after the other.
		silence.use { assertThat(cutOff.poll(20, SECONDS)).isNotNull() }
		startApp()
		assertThat(vms.poll(30, SECONDS)).isNotNull()
	}

	@Test
	fun `more connections than CoGo serves at a time are closed at once, and there is room again later`() {
		listen(limit = 6.seconds)
		repeat(JDWPListenerThread.MAX_UNPROVEN) { connect() }
		val oneTooMany = connect()

		oneTooMany.assertClosed()
		assertThat(cutOff).isEmpty()

		repeat(JDWPListenerThread.MAX_UNPROVEN) { assertThat(cutOff.poll(20, SECONDS)).isNotNull() }
		startApp()
		assertThat(vms.poll(30, SECONDS)).isNotNull()
	}

	@Test
	fun `a stranger that speaks something else is closed at once, and that is nothing to report`() {
		listen(limit = 60.seconds)
		val stranger = connect().apply { getOutputStream().write("GET / HTTP/1.1\r\n\r\n".toByteArray()) }

		stranger.assertClosed()
		assertThat(cutOff).isEmpty()
	}

	@Test
	fun `the app stays connected, also when attaching it takes longer than the limit, and one that is let go is closed`() {
		var accept = true
		listen(limit = 3.seconds, attach = { Thread.sleep(3_500) }) { accept }
		startApp()
		val app = checkNotNull(vms.poll(20, SECONDS))
		accept = false
		val late = startApp()

		assertThat(late.waitFor(20, SECONDS)).isTrue()
		assertThat(app.allThreads()).isNotEmpty()
		assertThat(cutOff).isEmpty()
	}

	@Test
	fun `a VM that is ready only after its connection was cut off is not accepted`() {
		val accepted = LinkedBlockingQueue<Boolean>()
		JDWPListenerThread(
			listener = state,
			createVm = Bootstrap.virtualMachineManager()::createVirtualMachine,
			onConnect = { _, _, accept ->
				cutOff.put(state.port)
				Thread.sleep(3_500)
				accepted += accept()
			},
			onSilent = {},
			limit = 3.seconds,
		).start()
		startApp()

		assertThat(cutOff.poll(30, SECONDS)).isNotNull()
		assertThat(accepted.poll(30, SECONDS)).isFalse()
	}

	@Test
	fun `the listener ends when the port is closed`() {
		val thread = listen(limit = 1.seconds)

		state.close()
		thread.join(5_000)

		assertThat(thread.isAlive).isFalse()
		assertThat(state.port).isNull()
	}

	@Test
	fun `the port is open on 127_0_0_1 only`() {
		ListenerState.openLoopback().use { assertThat(it.inetAddress.hostAddress).isEqualTo("127.0.0.1") }
	}

	@Test
	fun `another greeting is refused`() {
		val stranger = connect()
		val connection = JdwpConnection(state.accept().also { sockets += it })
		stranger.getOutputStream().write("JDWP-handshake".toByteArray())

		assertThrows(IOException::class.java) { connection.handshake() }
	}

	@Test(timeout = 10_000)
	fun `a length that is no packet's is refused before memory is taken for it`() {
		val stranger = connect()
		val connection = JdwpConnection(state.accept().also { sockets += it })
		stranger.getOutputStream().write(ByteBuffer.allocate(4).putInt(Int.MAX_VALUE).array())

		assertThrows(IOException::class.java) { connection.readPacket() }
	}

	@Test(timeout = 10_000)
	fun `only the accepted app may send a large packet`() {
		val peer = connect()
		var accepted = false
		val connection = JdwpConnection(state.accept().also { sockets += it }, { accepted })
		val size = 2 * 1024 * 1024
		peer.getOutputStream().write(ByteBuffer.allocate(4).putInt(size).array())
		assertThrows(IOException::class.java) { connection.readPacket() }

		accepted = true
		thread { peer.getOutputStream().write(ByteBuffer.allocate(size).putInt(size).array()) }
		assertThat(connection.readPacket()).hasLength(size)
	}

	@Test
	fun `a stranger that greets like an app and then announces a large packet is closed at once`() {
		listen(limit = 60.seconds)
		val stranger = connect()

		stranger.getOutputStream().write("JDWP-Handshake".toByteArray() + ByteBuffer.allocate(4).putInt(2 * 1024 * 1024).array())

		stranger.assertClosed()
		assertThat(cutOff).isEmpty()
	}

	private fun listen(
		limit: Duration,
		listener: ListenerState = state,
		attach: () -> Unit = {},
		accept: () -> Boolean = { true },
	) = JDWPListenerThread(
		listener = listener,
		createVm = Bootstrap.virtualMachineManager()::createVirtualMachine,
		onConnect = { vm, _, accepted ->
			if (accept() && accepted()) {
				attach()
				vms += vm
			}
		},
		onSilent = { cutOff += it },
		onCommand = { commands.incrementAndGet() },
		limit = limit,
	).also { it.start() }

	private fun connect() = Socket("127.0.0.1", checkNotNull(state.port)).also { sockets += it }

	/** A Java program with the debugger's agent. It ends soon after the debugger lets it go. */
	private fun startApp(): Process {
		val java = System.getProperty("java.home") + "/bin/java"
		val agent = "-agentlib:jdwp=transport=dt_socket,server=n,suspend=y,address=127.0.0.1:${state.port}"
		return ProcessBuilder(java, agent, "-version").start().also { processes += it }
	}

	/** Reads what the listener sent, and then the end of the connection. */
	private fun Socket.assertClosed() {
		soTimeout = 10_000
		val input = DataInputStream(getInputStream())
		try {
			while (input.read() >= 0) Unit
		} catch (e: SocketException) {
			// Reset: closed with something of ours unread.
		}
	}
}
