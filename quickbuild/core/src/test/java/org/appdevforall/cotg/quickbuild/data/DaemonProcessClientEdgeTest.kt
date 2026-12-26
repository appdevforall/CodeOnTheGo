package org.appdevforall.cotg.quickbuild.data

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.appdevforall.cotg.quickbuild.domain.reload.BuildDiagnostic
import org.appdevforall.cotg.quickbuild.protocol.ConfigureRequest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Edge and failure paths of [DaemonProcessClient] against scripted fake daemons, in the
 * style of [DaemonProcessClientTest]: a shell script stands in for the java binary and
 * plays back canned protocol lines (optionally capturing what the client wrote, so
 * tests can assert the wire contract).
 */
class DaemonProcessClientEdgeTest {
	@TempDir
	lateinit var tmp: File

	private class ScriptedPaths(
		base: File,
		override val javaBinary: File,
		/** Runs inside the spawn, so a test can hold [DaemonProcessClient.start] mid-spawn. */
		private val onEnvironment: () -> Unit = {},
	) : QuickBuildPaths {
		override val daemonJar = File(base, "daemon/quickbuild-daemon.jar")
		override val runtimeAar = File(base, "quickbuild-runtime.aar")
		override val aapt2 = File(base, "aapt2")
		override val d8Jar = File(base, "d8.jar")
		override val composeCompilerPlugin = File(base, "compose-compiler-plugin.jar")
		override val androidJar = File(base, "android.jar")
		override val projectScratchRoot = File(base, "app-private/quickbuild-scratch")

		override fun daemonEnvironment(): Map<String, String> {
			onEnvironment()
			return mapOf("PATH" to "/usr/bin:/bin")
		}
	}

	/** Writes a fake-java script with [body] as its full shell text and returns paths using it. */
	private fun scriptedPaths(
		body: String,
		onEnvironment: () -> Unit = {},
	): ScriptedPaths {
		val script = File(tmp, "fake-java.sh")
		script.writeText("#!/bin/sh\n$body\n")
		script.setExecutable(true)
		File(tmp, "daemon").mkdirs()
		return ScriptedPaths(tmp, script, onEnvironment)
	}

	/**
	 * @param pid a pid the fake daemon wrote for itself.
	 * @return true while that pid is still a live process. Uses the shell's own kill builtin so
	 *   it needs no /bin/kill and no java.lang.ProcessHandle (absent from the Android API).
	 */
	private fun isProcessAlive(pid: String): Boolean = ProcessBuilder("/bin/sh", "-c", "kill -0 $pid 2>/dev/null").start().waitFor() == 0

	/**
	 * Shell prelude defining `reply`, which answers one request line with an ok response
	 * carrying that request's own id - so a script can serve any number of requests without
	 * knowing where the client's id counter has got to.
	 */
	private val replyOk =
		"""
		reply() {
			id=${'$'}(printf '%s' "${'$'}1" | sed 's/.*"id":\([0-9]*\).*/\1/')
			printf '{"id":%s,"ok":true,"protocolVersion":%s}\n' \
				"${'$'}id" '${DaemonProcessClient.EXPECTED_PROTOCOL_VERSION}'
		}
		""".trimIndent()

	/** @return paths to a fake-java script that runs [body] with `reply` already defined. */
	private fun replyingPaths(body: String): ScriptedPaths = scriptedPaths("$replyOk\n$body")

	/** @return the current spawn's deliberate-stop marker, which has no public surface. */
	private fun DaemonProcessClient.stopMarker(): AtomicBoolean {
		val spawnField = DaemonProcessClient::class.java.getDeclaredField("spawn")
		spawnField.isAccessible = true
		val spawn = spawnField.get(this)!!
		val markerField = spawn.javaClass.getDeclaredField("deliberateStop")
		markerField.isAccessible = true
		return markerField.get(spawn) as AtomicBoolean
	}

	private fun okConfigure(extra: String = "") =
		"""{"id":1,"ok":true,"protocolVersion":${DaemonProcessClient.EXPECTED_PROTOCOL_VERSION}$extra}"""

	private fun config(
		compilerPlugins: List<File> = emptyList(),
		minApi: Int = ConfigureRequest.DEFAULT_MIN_API,
		sameBaseline: Boolean = false,
	): DaemonConfig =
		DaemonConfig(
			projectRoot = tmp,
			classpath = emptyList(),
			outDir = File(tmp, "out"),
			aapt2 = File(tmp, "aapt2"),
			d8Jar = File(tmp, "d8.jar"),
			androidJar = File(tmp, "android.jar"),
			compilerPlugins = compilerPlugins,
			minApi = minApi,
			sameBaseline = sameBaseline,
		)

	private fun <T> withClient(
		paths: QuickBuildPaths,
		timeoutMillis: Long = 10_000,
		block: suspend (DaemonProcessClient) -> T,
	): T {
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
		val client = DaemonProcessClient(paths, scope, requestTimeoutMillis = timeoutMillis)
		return try {
			runBlocking { block(client) }
		} finally {
			runBlocking { client.shutdown() }
			scope.cancel()
		}
	}

	@Test
	fun `a java binary that cannot spawn fails with daemonDied`() {
		val paths = ScriptedPaths(tmp, File(tmp, "no-such-java"))
		File(tmp, "daemon").mkdirs()

		val reply = withClient(paths) { it.start(config()) }

		assertThat(reply).isInstanceOf(DaemonReply.Failed::class.java)
		val failed = reply as DaemonReply.Failed
		assertThat(failed.message).contains("Failed to spawn daemon")
		assertThat(failed.daemonDied).isTrue()
	}

	@Test
	fun `a daemon that rejects configure hands back its diagnostics without claiming death`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '{"id":1,"ok":false,"diagnostics":[{"severity":"ERROR","message":"unsupported minApi 19"}]}'
				read line
				printf '%s\n' '{"id":2,"ok":true}'
				""".trimIndent(),
			)

		val reply = withClient(paths) { it.start(config()) }

		// A BuildFailed, not a Failed: the daemon is healthy and said why, and the session
		// manager needs the why to tell the user - and must not respawn for it.
		assertThat(reply).isInstanceOf(DaemonReply.BuildFailed::class.java)
		val rejected = reply as DaemonReply.BuildFailed
		assertThat(rejected.diagnostics.map { it.message }).containsExactly("unsupported minApi 19")
	}

	@Test
	fun `a start cancelled mid configure kills the child it spawned`() {
		val paths =
			scriptedPaths(
				"""
				printf '%s' "${'$'}${'$'}" > '$tmp/daemon.pid'
				read line
				sleep 30
				""".trimIndent(),
			)
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
		val client = DaemonProcessClient(paths, scope)
		val pidFile = File(tmp, "daemon.pid")

		try {
			runBlocking {
				val startJob = scope.launch { client.start(config()) }
				withTimeout(30_000) { while (!pidFile.exists()) delay(20) }
				// The child has read nothing back yet, so the start is parked in its configure
				// round trip - the window where nothing but the start itself can stop the child.
				delay(200)
				startJob.cancelAndJoin()
			}

			val pid = pidFile.readText().trim()
			// The kill is complete when cancelAndJoin returns, but the OS reaps the child a
			// beat later, so give it a moment before declaring the child leaked.
			var attempts = 0
			while (isProcessAlive(pid) && attempts++ < 50) Thread.sleep(100)
			assertThat(isProcessAlive(pid)).isFalse()
		} finally {
			runBlocking { client.shutdown() }
			scope.cancel()
		}
	}

	@Test
	fun `a non-integer protocol version reads as no protocolVersion`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '{"id":1,"ok":true,"protocolVersion":"vintage"}'
				read line
				printf '%s\n' '{"id":2,"ok":true}'
				""".trimIndent(),
			)

		val reply = withClient(paths) { it.start(config()) }

		assertThat(reply).isInstanceOf(DaemonReply.Failed::class.java)
		assertThat((reply as DaemonReply.Failed).message).contains("no protocolVersion")
	}

	@Test
	fun `a non-primitive protocol version reads as no protocolVersion`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '{"id":1,"ok":true,"protocolVersion":{"v":3}}'
				read line
				printf '%s\n' '{"id":2,"ok":true}'
				""".trimIndent(),
			)

		val reply = withClient(paths) { it.start(config()) }

		assertThat(reply).isInstanceOf(DaemonReply.Failed::class.java)
		assertThat((reply as DaemonReply.Failed).message).contains("no protocolVersion")
	}

	@Test
	fun `a non-primitive scratchFsType stays null instead of crashing configure`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure(""","scratchFsType":["fuse"]""")}'
				read line
				printf '%s\n' '{"id":2,"ok":true}'
				""".trimIndent(),
			)

		withClient(paths) { client ->
			assertThat(client.start(config())).isEqualTo(DaemonReply.Ok(Unit))
			assertThat(client.scratchFsType).isNull()
		}
	}

	@Test
	fun `isRunning tracks configure and shutdown`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":true}'
				""".trimIndent(),
			)
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
		val client = DaemonProcessClient(paths, scope)
		try {
			assertThat(client.isRunning).isFalse()
			runBlocking { client.start(config()) }
			assertThat(client.isRunning).isTrue()
			runBlocking { client.shutdown() }
			assertThat(client.isRunning).isFalse()
		} finally {
			runBlocking { client.shutdown() }
			scope.cancel()
		}
	}

	@Test
	fun `a request before start fails as not running`() {
		val paths = scriptedPaths("read line")

		val reply = withClient(paths) { it.ping() }

		// ping maps the Failed reply to false - and the client must not have spawned.
		assertThat(reply).isFalse()
	}

	@Test
	fun `a request after shutdown fails as not running with daemonDied`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":true}'
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.shutdown()
				client.compile(emptyList(), emptyList())
			}

		assertThat(reply).isInstanceOf(DaemonReply.Failed::class.java)
		val failed = reply as DaemonReply.Failed
		assertThat(failed.message).contains("Daemon is not running")
		assertThat(failed.daemonDied).isTrue()
	}

	@Test
	fun `an unanswered request times out naming the op with the daemon still alive`() {
		// Configure is answered; the compile request is swallowed while the script sleeps.
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				sleep 30
				""".trimIndent(),
			)

		val reply =
			withClient(paths, timeoutMillis = 300) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.compile(emptyList(), emptyList())
			}

		assertThat(reply).isInstanceOf(DaemonReply.Failed::class.java)
		val failed = reply as DaemonReply.Failed
		assertThat(failed.message).contains("did not answer 'compile'")
		assertThat(failed.daemonDied).isFalse()
	}

	@Test
	fun `a daemon that dies mid-request fails the pending request as dead`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				exit 3
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.compile(emptyList(), emptyList())
			}

		assertThat(reply).isInstanceOf(DaemonReply.Failed::class.java)
		val failed = reply as DaemonReply.Failed
		assertThat(failed.message).contains("did not answer 'compile'")
		assertThat(failed.daemonDied).isTrue()
	}

	@Test
	fun `a reply written in the same breath as the exit is delivered, not discarded`() {
		// The child answers and exits at once, so the reply bytes are still in the pipe
		// when waitFor returns. The watcher must let the pump drain before it fails the
		// pending request; without that join the written reply lands as a response for an
		// unknown id and the caller sees a dead daemon instead of its Ok. The burst of
		// id-less lines ahead of the reply is what makes the race lose deterministically:
		// the child exits with the pipe buffer full, so the pump is still parsing when
		// waitFor returns and the reply is the last thing it reads.
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				i=0
				while [ ${'$'}i -lt 4000 ]; do printf '%s\n' '{"noise":"the pump must parse this line before the reply"}'; i=${'$'}((i+1)); done
				printf '%s\n' '{"id":2,"ok":true,"classesDir":"/out/classes"}'
				exit 0
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.compile(emptyList(), emptyList())
			}

		assertThat(reply).isInstanceOf(DaemonReply.Ok::class.java)
	}

	@Test
	fun `a replaced child's watcher frees its own in-flight request instead of orphaning it`() {
		// A request holds requestMutex for its whole round trip. When the child dies while
		// one is in flight and the watcher wakes only after the NEXT child is spawned, it
		// must still fail its own spawn's pending requests - an orphan would burn the full
		// request timeout with the mutex held, and the replacement's configure would queue
		// behind it for the same time.
		val paths =
			replyingPaths(
				"""
				read line
				reply "${'$'}line"
				read line
				sleep 60
				""".trimIndent(),
			)

		withClient(paths, timeoutMillis = 30_000) { client ->
			check(client.start(config()) is DaemonReply.Ok)
			coroutineScope {
				val orphan = async(Dispatchers.IO) { client.compile(emptyList(), emptyList()) }
				delay(500) // let the compile take the request slot
				val startedAt = System.currentTimeMillis()

				val restart = client.start(config())
				val orphanReply = orphan.await()
				val elapsed = System.currentTimeMillis() - startedAt

				assertThat(restart).isInstanceOf(DaemonReply.Ok::class.java)
				assertThat(orphanReply).isInstanceOf(DaemonReply.Failed::class.java)
				// Freed by the dead child's watcher (the restart path takes a few seconds
				// of polite-shutdown budget), NOT by burning the 30 s request timeout.
				assertThat(elapsed).isLessThan(15_000L)
			}
		}
	}

	@Test
	fun `an unexpected daemon exit fires the death listener with the exit code`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				exit 7
				""".trimIndent(),
			)
		val latch = CountDownLatch(1)
		var reportedCode = Int.MIN_VALUE

		withClient(paths) { client ->
			client.setDeathListener { code ->
				reportedCode = code
				latch.countDown()
			}
			check(client.start(config()) is DaemonReply.Ok)
			assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue()
		}

		assertThat(reportedCode).isEqualTo(7)
	}

	@Test
	fun `a requested shutdown does not fire the death listener`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":true}'
				""".trimIndent(),
			)
		var died = false
		// Own scope rather than withClient's, so the test can join the client's coroutines
		// before they are cancelled.
		val supervisor = SupervisorJob()
		val scope = CoroutineScope(supervisor + Dispatchers.IO)
		val client = DaemonProcessClient(paths, scope)

		try {
			runBlocking {
				client.setDeathListener { died = true }
				check(client.start(config()) is DaemonReply.Ok)
				client.shutdown()
				// The death watcher is a child of this scope and ends only after proc.waitFor()
				// returned and it decided whether to fire, so joining it is the real signal a
				// fixed sleep was standing in for: a listener firing late cannot escape the
				// join, because the coroutine that would call it has completed.
				withTimeout(30_000) { supervisor.children.toList().forEach { it.join() } }
			}
			assertThat(died).isFalse()
		} finally {
			runBlocking { client.shutdown() }
			scope.cancel()
		}
	}

	@Test
	fun `noise on stdout and stderr does not derail response matching`() {
		// Garbage line, a JSON line without id, an unknown-id response - then the real reply.
		val paths =
			scriptedPaths(
				"""
				read line
				echo 'not json at all'
				printf '%s\n' '{"progress":"still warming"}'
				printf '%s\n' '{"id":999,"ok":true}'
				echo 'daemon stderr chatter' >&2
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":true}'
				""".trimIndent(),
			)

		val reply = withClient(paths) { it.start(config()) }

		assertThat(reply).isEqualTo(DaemonReply.Ok(Unit))
	}

	@Test
	fun `a response without ok true is a build failure with parsed diagnostics`() {
		val diagnostics =
			"""[
				{"severity":"warning","message":"shadowed","file":"A.kt","line":3,"column":9},
				{"severity":"ERROR","message":"broken"},
				{"message":"defaults to error"},
				{"severity":"ERROR"},
				"not an object",
				{"severity":"ERROR","message":"odd shapes","file":{"x":1},"line":"3","column":[1]}
			]""".replace(Regex("\\s+"), "")
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":false,"diagnostics":$diagnostics}'
				read line
				printf '%s\n' '{"id":3,"ok":true}'
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.compile(emptyList(), emptyList())
			}

		val failure = reply as DaemonReply.BuildFailed
		assertThat(failure.diagnostics).hasSize(5)
		val (warning, error, defaulted, noMessage, oddShapes) = failure.diagnostics
		assertThat(warning.severity).isEqualTo(BuildDiagnostic.Severity.WARNING)
		assertThat(warning.file).isEqualTo("A.kt")
		assertThat(warning.line).isEqualTo(3)
		assertThat(warning.column).isEqualTo(9)
		assertThat(error.severity).isEqualTo(BuildDiagnostic.Severity.ERROR)
		assertThat(defaulted.severity).isEqualTo(BuildDiagnostic.Severity.ERROR)
		assertThat(noMessage.message).isEqualTo("unknown error")
		assertThat(oddShapes.file).isNull()
		// "3" is a JSON primitive; gson coerces it - the guard is about non-primitives.
		assertThat(oddShapes.line).isEqualTo(3)
		assertThat(oddShapes.column).isNull()
	}

	@Test
	fun `a non-primitive severity or message degrades instead of throwing out of compile`() {
		// asString on an object or array throws UnsupportedOperationException, which unguarded
		// escaped parseDiagnostics straight out of compile() - the facade's no-throw contract
		// says a malformed diagnostic must degrade (severity -> ERROR, message -> the default).
		val diagnostics =
			"""[
				{"severity":{"level":"WARNING"},"message":"kept"},
				{"severity":"ERROR","message":["broken","in","parts"]}
			]""".replace(Regex("\\s+"), "")
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":false,"diagnostics":$diagnostics}'
				read line
				printf '%s\n' '{"id":3,"ok":true}'
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.compile(emptyList(), emptyList())
			}

		val failure = reply as DaemonReply.BuildFailed
		assertThat(failure.diagnostics).hasSize(2)
		val (objectSeverity, arrayMessage) = failure.diagnostics
		assertThat(objectSeverity.severity).isEqualTo(BuildDiagnostic.Severity.ERROR)
		assertThat(objectSeverity.message).isEqualTo("kept")
		assertThat(arrayMessage.severity).isEqualTo(BuildDiagnostic.Severity.ERROR)
		assertThat(arrayMessage.message).isEqualTo("unknown error")
	}

	@Test
	fun `a non-numeric line or column string reads as absent instead of throwing`() {
		// "abc" IS a JSON primitive, so the isJsonPrimitive guard passes and asInt throws
		// NumberFormatException - the crash path the "odd shapes" test stopped short of
		// (its "3" coerces cleanly). The message must still come through untouched.
		val diagnostics =
			"""[{"severity":"ERROR","message":"bad positions","file":"A.kt","line":"abc","column":"1.5"}]"""
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":false,"diagnostics":$diagnostics}'
				read line
				printf '%s\n' '{"id":3,"ok":true}'
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.compile(emptyList(), emptyList())
			}

		val failure = reply as DaemonReply.BuildFailed
		assertThat(failure.diagnostics).hasSize(1)
		val diagnostic = failure.diagnostics.single()
		assertThat(diagnostic.message).isEqualTo("bad positions")
		assertThat(diagnostic.file).isEqualTo("A.kt")
		assertThat(diagnostic.line).isNull()
		assertThat(diagnostic.column).isNull()
	}

	@Test
	fun `a malformed stats value on a build failure degrades instead of throwing`() {
		// Same crash class as line/column: "slow" IS a JSON primitive, so a primitive guard
		// alone lets asLong throw NumberFormatException out of the BuildFailed arm; a
		// non-primitive value must degrade too. The readable key still comes through.
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":false,"diagnostics":[],"preSnapMillis":"slow","nKotlinToCompile":[3],"compileOrdinal":2}'
				read line
				printf '%s\n' '{"id":3,"ok":true}'
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.compile(emptyList(), emptyList())
			}

		val failure = reply as DaemonReply.BuildFailed
		val stats = failure.stats
		assertThat(stats).isNotNull()
		assertThat(stats!!.compileOrdinal).isEqualTo(2)
		assertThat(stats.preSnapMillis).isEqualTo(0)
		assertThat(stats.kotlinToCompile).isEqualTo(0)
	}

	@Test
	fun `a request the daemon never reads times out instead of wedging the client`() {
		// After configure the script stops reading stdin, so a request larger than the pipe
		// buffer blocks the write forever while it holds the request mutex - unfixed, every
		// later request parks on the mutex and shutdown() deadlocks on the writer's monitor.
		// The client must bound the write, kill the wedged child, and report a Failed reply.
		val paths =
			scriptedPaths(
				"""
				printf '%s' "${'$'}${'$'}" > '$tmp/daemon.pid'
				read line
				printf '%s\n' '${okConfigure()}'
				exec sleep 120
				""".trimIndent(),
			)
		// ~4MB of source paths: far past any pipe buffer, so the write reliably blocks.
		val bigSources = (1..40_000).map { File(tmp, "src/deeply/nested/pkg/SourceFile$it.kt") }
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
		val client = DaemonProcessClient(paths, scope, requestTimeoutMillis = 500)
		var reply: DaemonReply<CompileOutput>? = null

		try {
			runBlocking {
				check(client.start(config()) is DaemonReply.Ok)
				// On [scope], not runBlocking's: unfixed, the call never returns, and a
				// structured child would deadlock runBlocking itself on the way out.
				val call = scope.async { client.compile(bigSources, emptyList()) }
				reply = withTimeoutOrNull(30_000) { call.await() }
			}
			// null means the client sat on the wedged write - the hang this test pins.
			assertThat(reply).isNotNull()
			assertThat(reply).isInstanceOf(DaemonReply.Failed::class.java)
			val failed = reply as DaemonReply.Failed
			assertThat(failed.message).contains("compile")
			assertThat(failed.message).contains("write timed out")
			assertThat(failed.daemonDied).isTrue()
		} finally {
			// Unwedge a stuck writer before shutdown: killing the child closes the pipe, so
			// a still-blocked write (the unfixed case) throws instead of deadlocking
			// writer.close() and hanging the test run in teardown.
			runCatching {
				val pid = File(tmp, "daemon.pid").readText().trim()
				ProcessBuilder("/bin/sh", "-c", "kill -9 $pid 2>/dev/null").start().waitFor()
			}
			runBlocking { client.shutdown() }
			scope.cancel()
		}
	}

	@Test
	fun `shutdown is not deadlocked by a write the daemon never reads`() {
		// The wedged-write scenario again, but teardown-first: with the write still blocked
		// (its own timeout deliberately far off), shutdown() used to park on the
		// BufferedWriter monitor in writer.close() and never reach destroyForcibly.
		val paths =
			scriptedPaths(
				"""
				printf '%s' "${'$'}${'$'}" > '$tmp/daemon.pid'
				read line
				printf '%s\n' '${okConfigure()}'
				exec sleep 120
				""".trimIndent(),
			)
		val bigSources = (1..40_000).map { File(tmp, "src/deeply/nested/pkg/SourceFile$it.kt") }
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
		val client = DaemonProcessClient(paths, scope, requestTimeoutMillis = 120_000)

		try {
			val completed =
				runBlocking {
					check(client.start(config()) is DaemonReply.Ok)
					scope.async { client.compile(bigSources, emptyList()) }
					// Long enough for the compile write to fill the pipe and block; a
					// shutdown that won the race to the writer would close it cleanly
					// and pass even unfixed.
					delay(2_000)
					// On [scope]: unfixed, shutdown never returns, and neither a structured
					// child nor withTimeoutOrNull could pull the test out of it.
					val shutdownJob = scope.async { client.shutdown() }
					withTimeoutOrNull(30_000) {
						shutdownJob.await()
						true
					}
				}
			// null means shutdown deadlocked behind the wedged writer.
			assertThat(completed).isNotNull()
			assertThat(client.isRunning).isFalse()
		} finally {
			// Frees the blocked write in the unfixed case so teardown can finish - see the
			// wedged-request test above.
			runCatching {
				val pid = File(tmp, "daemon.pid").readText().trim()
				ProcessBuilder("/bin/sh", "-c", "kill -9 $pid 2>/dev/null").start().waitFor()
			}
			runBlocking { client.shutdown() }
			scope.cancel()
		}
	}

	@Test
	fun `a build failure without a diagnostics array reports none`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":false}'
				read line
				printf '%s\n' '{"id":3,"ok":true}'
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.dex(emptyList())
			}

		assertThat(reply).isInstanceOf(DaemonReply.BuildFailed::class.java)
		assertThat((reply as DaemonReply.BuildFailed).diagnostics).isEmpty()
	}

	@Test
	fun `ping is false when the daemon answers not-ok`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":false}'
				read line
				printf '%s\n' '{"id":3,"ok":true}'
				""".trimIndent(),
			)

		val alive =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.ping()
			}

		assertThat(alive).isFalse()
	}

	@Test
	fun `compile reply without classesDir fails naming the key instead of guessing a path`() {
		// The conventional guess would have been <outDir>/classes - the daemon's real classes
		// tree, still holding the PREVIOUS build's output. Deploying that reports success with
		// the user's edit missing, so an absent key has to fail.
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":true}'
				read line
				printf '%s\n' '{"id":3,"ok":true}'
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.compile(emptyList(), emptyList())
			}

		assertThat(reply).isInstanceOf(DaemonReply.Failed::class.java)
		assertThat((reply as DaemonReply.Failed).message).contains("missing 'classesDir'")
	}

	@Test
	fun `a non-primitive classesDir fails naming the key`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":true,"classesDir":["/out/classes"]}'
				read line
				printf '%s\n' '{"id":3,"ok":true}'
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.compile(emptyList(), emptyList())
			}

		assertThat(reply).isInstanceOf(DaemonReply.Failed::class.java)
		assertThat((reply as DaemonReply.Failed).message).contains("missing 'classesDir'")
	}

	@Test
	fun `compile reply keeps only primitive classesChanged entries`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":true,"classesDir":"/out/classes","classesChanged":["com/a/A",{"weird":1},"com/a/B"]}'
				read line
				printf '%s\n' '{"id":3,"ok":true}'
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.compile(emptyList(), emptyList())
			}

		val output = (reply as DaemonReply.Ok).value
		assertThat(output.classesDir).isEqualTo(File("/out/classes"))
		assertThat(output.changedClassFiles).containsExactly("com/a/A", "com/a/B").inOrder()
	}

	@Test
	fun `a non-numeric timing field reads as not measured`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":true,"classesDir":"/out/classes","kotlinMillis":"fast","javaMillis":[1]}'
				read line
				printf '%s\n' '{"id":3,"ok":true}'
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.compile(emptyList(), emptyList())
			}

		val output = (reply as DaemonReply.Ok).value
		assertThat(output.kotlinMillis).isNull()
		assertThat(output.javaMillis).isNull()
	}

	@Test
	fun `dex reply without dexFile fails naming the key instead of guessing a path`() {
		// Guessing <outDir>/classes.dex is not even where the daemon writes (it writes
		// <outDir>/dex/classes.dex), so it would resolve nothing or an unrelated leftover.
		// Either way the reply has to fail, not guess.
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":true}'
				read line
				printf '%s\n' '{"id":3,"ok":true}'
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.dex(emptyList())
			}

		assertThat(reply).isInstanceOf(DaemonReply.Failed::class.java)
		assertThat((reply as DaemonReply.Failed).message).contains("missing 'dexFile'")
	}

	@Test
	fun `relink reply maps the resources apk and its timings`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":true,"resourcesArsc":"/out/res/linked-res.apk","aapt2CompileMillis":40,"aapt2LinkMillis":140}'
				read line
				printf '%s\n' '{"id":3,"ok":true}'
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.relink(
					RelinkInputs(
						resDirs = listOf(File(tmp, "res")),
						manifest = File(tmp, "AndroidManifest.xml"),
					),
				)
			}

		val output = (reply as DaemonReply.Ok).value
		assertThat(output.resourceApk).isEqualTo(File("/out/res/linked-res.apk"))
		assertThat(output.aapt2CompileMillis).isEqualTo(40)
		assertThat(output.aapt2LinkMillis).isEqualTo(140)
	}

	@Test
	fun `relink reply without a path fails naming the key instead of guessing a path`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":true}'
				read line
				printf '%s\n' '{"id":3,"ok":true}'
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.relink(
					RelinkInputs(
						resDirs = listOf(File(tmp, "res")),
						manifest = File(tmp, "AndroidManifest.xml"),
					),
				)
			}

		assertThat(reply).isInstanceOf(DaemonReply.Failed::class.java)
		assertThat((reply as DaemonReply.Failed).message).contains("missing 'resourcesArsc'")
	}

	@Test
	fun `the wire carries optional fields only when present`() {
		// The script captures every request line so the test can assert the JSON contract:
		// omitted-when-empty fields stay off the wire, present ones make it on.
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s' "${'$'}line" > '$tmp/configure-request.txt'
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s' "${'$'}line" > '$tmp/compile-request.txt'
				printf '%s\n' '{"id":2,"ok":true,"classesDir":"/out/classes"}'
				read line
				printf '%s' "${'$'}line" > '$tmp/relink-request.txt'
				printf '%s\n' '{"id":3,"ok":true,"resourcesArsc":"/out/res/linked-res.apk"}'
				read line
				printf '%s\n' '{"id":4,"ok":true}'
				""".trimIndent(),
			)

		withClient(paths) { client ->
			val plugin = File(tmp, "compose-plugin.jar")
			check(client.start(config(compilerPlugins = listOf(plugin))) is DaemonReply.Ok)
			check(
				client.compile(
					allSources = listOf(File(tmp, "A.kt")),
					changedFiles = listOf(File(tmp, "A.kt")),
					removedFiles = listOf(File(tmp, "Gone.kt")),
				) is DaemonReply.Ok,
			)
			check(
				client.relink(
					RelinkInputs(
						resDirs = listOf(File(tmp, "res")),
						manifest = File(tmp, "AndroidManifest.xml"),
						stableIdsFile = File(tmp, "stableIds.txt"),
						libraryResources = listOf(File(tmp, "lib.flat")),
						namespace = "demo.app",
					),
				) is DaemonReply.Ok,
			)
		}

		val configureRequest = File(tmp, "configure-request.txt").readText()
		assertThat(configureRequest).contains("compilerPlugins")
		assertThat(configureRequest).contains("compose-plugin.jar")
		val compileRequest = File(tmp, "compile-request.txt").readText()
		assertThat(compileRequest).contains("removedFiles")
		assertThat(compileRequest).contains("Gone.kt")
		val relinkRequest = File(tmp, "relink-request.txt").readText()
		assertThat(relinkRequest).contains("stableIds")
		assertThat(relinkRequest).contains("libraryResources")
		assertThat(relinkRequest).contains("\"namespace\":\"demo.app\"")
	}

	@Test
	fun `empty optional fields stay off the wire`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s' "${'$'}line" > '$tmp/configure-request.txt'
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s' "${'$'}line" > '$tmp/compile-request.txt'
				printf '%s\n' '{"id":2,"ok":true,"classesDir":"/out/classes"}'
				read line
				printf '%s' "${'$'}line" > '$tmp/relink-request.txt'
				printf '%s\n' '{"id":3,"ok":true,"resourcesArsc":"/out/res/linked-res.apk"}'
				read line
				printf '%s\n' '{"id":4,"ok":true}'
				""".trimIndent(),
			)

		withClient(paths) { client ->
			check(client.start(config()) is DaemonReply.Ok)
			check(client.compile(emptyList(), emptyList()) is DaemonReply.Ok)
			check(
				client.relink(
					RelinkInputs(
						resDirs = listOf(File(tmp, "res")),
						manifest = File(tmp, "AndroidManifest.xml"),
					),
				) is DaemonReply.Ok,
			)
		}

		assertThat(File(tmp, "configure-request.txt").readText()).doesNotContain("compilerPlugins")
		assertThat(File(tmp, "compile-request.txt").readText()).doesNotContain("removedFiles")
		val relinkRequest = File(tmp, "relink-request.txt").readText()
		assertThat(relinkRequest).doesNotContain("stableIds")
		assertThat(relinkRequest).doesNotContain("libraryResources")
		assertThat(relinkRequest).doesNotContain("namespace")
	}

	@Test
	fun `a protocol-mismatch start shuts the child down instead of orphaning it`() {
		// Nothing downstream cleans up after a failed start - the controller's and the
		// provisioner's failure arms only report - so the child would survive holding its heap
		// and later fire the death listener for a session that never had a daemon.
		val paths =
			scriptedPaths(
				"""
				printf '%s' "${'$'}${'$'}" > '$tmp/daemon.pid'
				read line
				printf '%s\n' '{"id":1,"ok":true,"protocolVersion":99}'
				read line
				printf '%s\n' '{"id":2,"ok":true}'
				""".trimIndent(),
			)
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
		val client = DaemonProcessClient(paths, scope, requestTimeoutMillis = 2_000)
		try {
			val reply = runBlocking { client.start(config()) }
			assertThat(reply).isInstanceOf(DaemonReply.Failed::class.java)
			assertThat(client.isRunning).isFalse()
			assertThat(isProcessAlive(File(tmp, "daemon.pid").readText().trim())).isFalse()
		} finally {
			runBlocking { client.shutdown() }
			scope.cancel()
		}
	}

	@Test
	fun `a daemon that rejects configure is shut down too`() {
		val paths =
			scriptedPaths(
				"""
				printf '%s' "${'$'}${'$'}" > '$tmp/daemon.pid'
				read line
				printf '%s\n' '{"id":1,"ok":false,"diagnostics":[]}'
				read line
				printf '%s\n' '{"id":2,"ok":true}'
				""".trimIndent(),
			)
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
		val client = DaemonProcessClient(paths, scope, requestTimeoutMillis = 2_000)
		try {
			val reply = runBlocking { client.start(config()) }
			assertThat(reply).isInstanceOf(DaemonReply.BuildFailed::class.java)
			assertThat(isProcessAlive(File(tmp, "daemon.pid").readText().trim())).isFalse()
		} finally {
			runBlocking { client.shutdown() }
			scope.cancel()
		}
	}

	@Test
	fun `a response with an unreadable id does not kill the response pump`() {
		// A non-numeric and a nested id both throw out of the pump's forEachLine, which the
		// surrounding IOException catch does not handle - unguarded, the pump dies and every
		// later request burns its full timeout while still reporting the daemon alive.
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":"two","ok":true}'
				printf '%s\n' '{"id":{"nested":2},"ok":true}'
				printf '%s\n' '{"id":2,"ok":true,"classesDir":"/out/classes"}'
				read line
				printf '%s\n' '{"id":3,"ok":true}'
				""".trimIndent(),
			)

		val reply =
			withClient(paths, timeoutMillis = 3_000) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.compile(emptyList(), emptyList())
			}

		assertThat((reply as DaemonReply.Ok).value.classesDir).isEqualTo(File("/out/classes"))
	}

	@Test
	fun `a non-primitive ok is a build failure instead of an exception`() {
		// asBoolean on an object throws, and this facade promises never to throw for a build
		// problem - the exception escaped request() straight out of compile().
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":{"really":true}}'
				read line
				printf '%s\n' '{"id":3,"ok":true}'
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.compile(emptyList(), emptyList())
			}

		assertThat(reply).isInstanceOf(DaemonReply.BuildFailed::class.java)
		assertThat((reply as DaemonReply.BuildFailed).diagnostics).isEmpty()
	}

	@Test
	fun `a respawn does not fire the death listener for the child it replaced`() {
		// Every child answers the polite shutdown and then ignores stdin EOF, so shutdown() has
		// to destroyForcibly it - which returns before the exit. The replaced child's death
		// watcher therefore wakes around the moment start() installs the replacement, straddling
		// the two reads it makes: the identity guard, then the deliberate-stop decision. One
		// shared flag let start() reset it between those reads, so the watcher reported a death
		// for a daemon that was deliberately replaced (and cleared the new session's pending
		// configure with it). A per-spawn marker makes that unreadable rather than unlikely.
		//
		// The cycle repeats because losing that race is a scheduling accident - a single-cycle
		// test can pass by luck and certify a regression as fixed. Each pass is an independent
		// shot at the same interleaving; the client must be green on every one of them however
		// the threads land.
		val respawns = 4
		val paths =
			replyingPaths(
				"""
				read line
				reply "${'$'}line"
				read line
				reply "${'$'}line"
				exec sleep 60
				""".trimIndent(),
			)
		var died = false
		// Own scope so the test can join the client's coroutines - including every replaced
		// child's death watcher - instead of sleeping and hoping.
		val supervisor = SupervisorJob()
		val scope = CoroutineScope(supervisor + Dispatchers.IO)
		val client = DaemonProcessClient(paths, scope, requestTimeoutMillis = 2_000)

		try {
			runBlocking {
				client.setDeathListener { died = true }
				check(client.start(config()) is DaemonReply.Ok)
				repeat(respawns) {
					assertThat(client.start(config())).isEqualTo(DaemonReply.Ok(Unit))
				}
				client.shutdown()
				withTimeout(60_000) { supervisor.children.toList().forEach { it.join() } }
			}
			assertThat(died).isFalse()
		} finally {
			runBlocking { client.shutdown() }
			scope.cancel()
		}
	}

	@Test
	fun `each spawn gets its own deliberate-stop marker`() {
		// The respawn test above can only catch a shared flag when the threads interleave badly;
		// this pins the mechanism that removes the race, and does it on every run. shutdown()
		// must mark the child it is stopping, and start() must install a NEW marker rather than
		// clear that one - the replaced child's watcher goes on reading the old instance.
		val paths =
			replyingPaths(
				"""
				while read line; do
					reply "${'$'}line"
				done
				""".trimIndent(),
			)

		withClient(paths) { client ->
			check(client.start(config()) is DaemonReply.Ok)
			val first = client.stopMarker()
			check(client.start(config()) is DaemonReply.Ok)
			val second = client.stopMarker()

			assertThat(second).isNotSameInstanceAs(first)
			assertThat(first.get()).isTrue()
			assertThat(second.get()).isFalse()
		}
	}

	@Test
	fun `a daemon that dies after a restart still fires the death listener`() {
		// The mirror of the respawn test, and why start() installs a fresh marker instead of
		// leaving the stopped child's one in place: suppressing a later child's real death is
		// the failure mode a "never clear it" fix would introduce, and it is the worse one -
		// the session would sit on a dead daemon with nothing to trigger the respawn.
		//
		// The second child exits only after reading the ping, so its configure has certainly
		// been answered first: no interleaving decides what this test observes.
		val paths =
			replyingPaths(
				"""
				if [ -f '$tmp/first-spawn' ]; then
					read line
					reply "${'$'}line"
					read line
					exit 7
				fi
				: > '$tmp/first-spawn'
				while read line; do
					reply "${'$'}line"
				done
				""".trimIndent(),
			)
		val deaths = CopyOnWriteArrayList<Int>()
		val latch = CountDownLatch(1)
		val supervisor = SupervisorJob()
		val scope = CoroutineScope(supervisor + Dispatchers.IO)
		val client = DaemonProcessClient(paths, scope, requestTimeoutMillis = 2_000)

		try {
			runBlocking {
				client.setDeathListener { code ->
					deaths.add(code)
					latch.countDown()
				}
				check(client.start(config()) is DaemonReply.Ok)
				client.shutdown()
				// Join the stopped child's readers before spawning its successor: pending and
				// configured are shared across spawns, so a watcher still in flight could fail
				// the second configure and turn a listener assertion into a spawn failure.
				withTimeout(30_000) { supervisor.children.toList().forEach { it.join() } }
				check(client.start(config()) is DaemonReply.Ok)
				assertThat(client.ping()).isFalse()
				assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue()
			}
		} finally {
			runBlocking { client.shutdown() }
			scope.cancel()
		}

		// Exactly one death: the deliberate shutdown of the first child reported nothing.
		assertThat(deaths).containsExactly(7)
	}

	@Test
	fun `a response missing the ok field is a build failure, not a success`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2}'
				read line
				printf '%s\n' '{"id":3,"ok":true}'
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.dex(emptyList())
			}

		assertThat(reply).isInstanceOf(DaemonReply.BuildFailed::class.java)
		assertThat((reply as DaemonReply.BuildFailed).diagnostics).isEmpty()
	}

	@Test
	fun `relink sends each optional field independently`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s' "${'$'}line" > '$tmp/relink-ids-only.txt'
				printf '%s\n' '{"id":2,"ok":true,"resourcesArsc":"/out/res/linked-res.apk"}'
				read line
				printf '%s' "${'$'}line" > '$tmp/relink-flats-only.txt'
				printf '%s\n' '{"id":3,"ok":true,"resourcesArsc":"/out/res/linked-res.apk"}'
				read line
				printf '%s\n' '{"id":4,"ok":true}'
				""".trimIndent(),
			)

		withClient(paths) { client ->
			check(client.start(config()) is DaemonReply.Ok)
			check(
				client.relink(
					RelinkInputs(
						resDirs = listOf(File(tmp, "res")),
						manifest = File(tmp, "AndroidManifest.xml"),
						stableIdsFile = File(tmp, "stableIds.txt"),
					),
				) is DaemonReply.Ok,
			)
			check(
				client.relink(
					RelinkInputs(
						resDirs = listOf(File(tmp, "res")),
						manifest = File(tmp, "AndroidManifest.xml"),
						libraryResources = listOf(File(tmp, "lib.flat")),
					),
				) is DaemonReply.Ok,
			)
		}

		val idsOnly = File(tmp, "relink-ids-only.txt").readText()
		assertThat(idsOnly).contains("stableIds")
		assertThat(idsOnly).doesNotContain("libraryResources")
		val flatsOnly = File(tmp, "relink-flats-only.txt").readText()
		assertThat(flatsOnly).doesNotContain("stableIds")
		assertThat(flatsOnly).contains("libraryResources")
	}

	@Test
	fun `shutdown before start is a no-op`() {
		val paths = scriptedPaths("read line")
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
		val client = DaemonProcessClient(paths, scope)
		try {
			runBlocking { client.shutdown() }
			assertThat(client.isRunning).isFalse()
		} finally {
			scope.cancel()
		}
	}

	@Test
	fun `shutdown force-kills a daemon that ignores the polite stop`() {
		// The script never reads the shutdown request and never exits on stdin EOF; the
		// client must escalate to destroyForcibly instead of hanging.
		val paths =
			scriptedPaths(
				"""
				trap '' TERM
				read line
				printf '%s\n' '${okConfigure()}'
				sleep 60
				""".trimIndent(),
			)
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
		val client = DaemonProcessClient(paths, scope, requestTimeoutMillis = 300)
		try {
			runBlocking {
				check(client.start(config()) is DaemonReply.Ok)
				val elapsed =
					kotlin.system.measureTimeMillis {
						client.shutdown()
					}
				// Polite request times out (3s cap) + 2s waitFor, then the hard kill; well
				// under the script's 60s sleep.
				assertThat(elapsed).isLessThan(30_000)
			}
			assertThat(client.isRunning).isFalse()
		} finally {
			runBlocking { client.shutdown() }
			scope.cancel()
		}
	}

	@Test
	fun `the configure request carries the project's dex min API`() {
		// The daemon defaults to its own floor when the key is absent, so a project whose
		// seed payload was dexed at another level needs the value actually on the wire -
		// a config field that never reaches the daemon leaves the baseline and its
		// increments desugared against different targets.
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s' "${'$'}line" > '$tmp/configure-request.txt'
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":true}'
				""".trimIndent(),
			)

		withClient(paths) { client ->
			check(client.start(config(minApi = 26)) is DaemonReply.Ok)
		}

		val configureRequest = File(tmp, "configure-request.txt").readText()
		assertThat(configureRequest).contains("\"minApi\":26")
	}

	@Test
	fun `the configure request states the min API even at the protocol default`() {
		// Sending it unconditionally is what makes the daemon's own fallback dead code
		// rather than a second, silently-diverging source of the level.
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s' "${'$'}line" > '$tmp/configure-request.txt'
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":true}'
				""".trimIndent(),
			)

		withClient(paths) { client ->
			check(client.start(config()) is DaemonReply.Ok)
		}

		assertThat(File(tmp, "configure-request.txt").readText())
			.contains("\"minApi\":${ConfigureRequest.DEFAULT_MIN_API}")
	}

	@Test
	fun `the configure request says when the baseline is unchanged`() {
		// The daemon drops the session's generated R and resource ids unless told the baseline
		// is the one they were made against, so a respawn's flag has to reach the wire.
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s' "${'$'}line" > '$tmp/configure-request.txt'
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":true}'
				""".trimIndent(),
			)

		withClient(paths) { client ->
			check(client.start(config(sameBaseline = true)) is DaemonReply.Ok)
		}

		assertThat(File(tmp, "configure-request.txt").readText()).contains("\"sameBaseline\":true")
	}

	/**
	 * The orphan window: startLocked's own shutdown nulls the handle, and nothing re-installs
	 * it until the child is spawned. An unlocked shutdown landing in there reads null, returns
	 * a no-op, and the child start then installs has no death watcher and nothing holding it.
	 */
	@Test
	fun `a shutdown landing mid-spawn still stops the child that spawn installs`() {
		val inSpawn = CountDownLatch(1)
		val releaseSpawn = CountDownLatch(1)
		val paths =
			scriptedPaths(
				replyOk +
					"\n" +
					"""
					printf '%s' "${'$'}${'$'}" > '$tmp/daemon.pid'
					while read line; do reply "${'$'}line"; done
					""".trimIndent(),
				onEnvironment = {
					inSpawn.countDown()
					check(releaseSpawn.await(30, TimeUnit.SECONDS))
				},
			)
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
		val client = DaemonProcessClient(paths, scope)

		try {
			runBlocking {
				val startJob = scope.async { client.start(config()) }
				check(inSpawn.await(30, TimeUnit.SECONDS))
				val shutdownJob = scope.async { client.shutdown() }
				// Unfixed, shutdown finishes here on a null handle, before the child exists;
				// fixed, it is parked on the start mutex for the whole spawn.
				delay(500)
				releaseSpawn.countDown()
				assertThat(startJob.await()).isInstanceOf(DaemonReply.Ok::class.java)
				withTimeout(30_000) { shutdownJob.await() }
			}

			val pid = File(tmp, "daemon.pid").readText().trim()
			assertThat(isProcessAlive(pid)).isFalse()
		} finally {
			releaseSpawn.countDown()
			runBlocking { client.shutdown() }
			scope.cancel()
		}
	}

	/**
	 * The polite request runs inside the uncancellable block, so a teardown cancelled while it
	 * is in flight still reaches the kill. Outside it, request() rethrows the cancellation and
	 * the kill, the pipe close and the handle clear are all skipped.
	 */
	@Test
	fun `a shutdown cancelled during the polite request still kills the child`() {
		val paths =
			scriptedPaths(
				"""
				printf '%s' "${'$'}${'$'}" > '$tmp/daemon.pid'
				read line
				printf '%s\n' '${okConfigure()}'
				exec sleep 120
				""".trimIndent(),
			)
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
		val client = DaemonProcessClient(paths, scope)

		try {
			runBlocking {
				check(client.start(config()) is DaemonReply.Ok)
				val shutdownJob = scope.async { client.shutdown() }
				// Parked in the polite request, which this daemon never answers.
				delay(500)
				shutdownJob.cancel()
				// join, not await: the body still has its own shutdown timeout to spend.
				withTimeout(30_000) { shutdownJob.join() }
			}

			val pid = File(tmp, "daemon.pid").readText().trim()
			assertThat(isProcessAlive(pid)).isFalse()
		} finally {
			runBlocking { client.shutdown() }
			scope.cancel()
		}
	}

	@Test
	fun `a child that dies during configure fails the start without firing the death listener`() {
		// The child exits before answering configure - a corrupt staged jar, an OEM image that
		// aborts the JVM. start() reports the failure itself, so a death report on top would
		// name a session that never had a daemon. Without the marker set for the duration of
		// start() this was a coin flip between the watcher's read and start()'s own cleanup.
		val paths =
			scriptedPaths(
				"""
				read line
				exit 5
				""".trimIndent(),
			)
		val deaths = CopyOnWriteArrayList<Int>()
		val supervisor = SupervisorJob()
		val scope = CoroutineScope(supervisor + Dispatchers.IO)
		val client = DaemonProcessClient(paths, scope, requestTimeoutMillis = 10_000)

		val reply =
			try {
				runBlocking {
					client.setDeathListener { deaths.add(it) }
					val reply = client.start(config())
					// The watcher is the only thing that could call the listener; once it has
					// completed, a late call is impossible rather than merely unobserved.
					withTimeout(30_000) { supervisor.children.toList().forEach { it.join() } }
					reply
				}
			} finally {
				runBlocking { client.shutdown() }
				scope.cancel()
			}

		assertThat(reply).isInstanceOf(DaemonReply.Failed::class.java)
		assertThat((reply as DaemonReply.Failed).daemonDied).isTrue()
		assertThat(deaths).isEmpty()
	}

	@Test
	fun `a successful compile carries the daemon's warnings`() {
		// The daemon sends diagnostics on an ok reply too (a build can succeed with warnings);
		// a client that reads them only off failures shows the user a clean build for an edit
		// Gradle would have warned about.
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":true,"classesDir":"/out/classes","diagnostics":[{"severity":"WARNING","message":"deprecated","file":"/src/A.kt","line":3,"column":9}]}'
				read line
				printf '%s\n' '{"id":3,"ok":true}'
				""".trimIndent(),
			)

		val reply =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				client.compile(emptyList(), emptyList())
			}

		val output = (reply as DaemonReply.Ok).value
		assertThat(output.diagnostics)
			.containsExactly(
				BuildDiagnostic(BuildDiagnostic.Severity.WARNING, "deprecated", "/src/A.kt", 3, 9),
			)
	}

	@Test
	fun `every op reports the daemon's own duration beside its phase timings`() {
		val paths =
			scriptedPaths(
				"""
				read line
				printf '%s\n' '${okConfigure()}'
				read line
				printf '%s\n' '{"id":2,"ok":true,"classesDir":"/out/classes","durationMillis":1200,"kotlinMillis":900}'
				read line
				printf '%s\n' '{"id":3,"ok":true,"dexFile":"/out/dex/classes.dex","durationMillis":300}'
				read line
				printf '%s\n' '{"id":4,"ok":true,"resourcesArsc":"/out/res/linked-res.apk","durationMillis":450}'
				read line
				printf '%s\n' '{"id":5,"ok":true}'
				""".trimIndent(),
			)

		val (compile, dex, relink) =
			withClient(paths) { client ->
				check(client.start(config()) is DaemonReply.Ok)
				Triple(
					client.compile(emptyList(), emptyList()),
					client.dex(emptyList()),
					client.relink(RelinkInputs(resDirs = emptyList(), manifest = File(tmp, "AndroidManifest.xml"))),
				)
			}

		assertThat((compile as DaemonReply.Ok).value.daemonMillis).isEqualTo(1200)
		assertThat(compile.value.kotlinMillis).isEqualTo(900)
		assertThat((dex as DaemonReply.Ok).value.daemonMillis).isEqualTo(300)
		assertThat((relink as DaemonReply.Ok).value.daemonMillis).isEqualTo(450)
	}
}
