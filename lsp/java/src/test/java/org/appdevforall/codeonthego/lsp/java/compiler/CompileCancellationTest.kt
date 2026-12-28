package org.appdevforall.codeonthego.lsp.java.compiler

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.javac.services.CancelAbort
import org.appdevforall.codeonthego.javac.services.CancelService
import org.appdevforall.codeonthego.lsp.java.JavaLSPTest
import org.appdevforall.codeonthego.progress.ProgressManager
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** ADFA-7539: cancelling a thread through ProgressManager stops its javac compile. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class CompileCancellationTest {
	@Before
	fun setup() {
		JavaLSPTest.setup()
		JavaLSPTest.openFile("completion/MembersCompletionTest")
	}

	/** Runs [block] on a new thread and returns what it threw, or null. */
	private fun thrownOnFreshThread(block: () -> Unit): Throwable? {
		var error: Throwable? = null
		val thread = Thread { error = runCatching(block).exceptionOrNull() }
		thread.start()
		thread.join()
		ProgressManager.instance.unregister(thread)
		return error
	}

	private fun compileCancelled(compiler: JavaCompilerService): Throwable? {
		// The file is unchanged since the last compile, so without this the request is served from cache
		// and javac never runs.
		compiler.invalidateCompile()
		return thrownOnFreshThread {
			ProgressManager.instance.cancel(Thread.currentThread())
			compiler.compile(JavaLSPTest.file!!).run { }
		}
	}

	private fun causes(error: Throwable?) = generateSequence(error) { it.cause }

	@Test
	fun `a cancelled thread's compile stops at javac's first cancel point`() {
		val compiler = JavaLSPTest.getCompiler()

		val error = compileCancelled(compiler)

		assertThat(error).isNotNull()
		assertThat(causes(error).any { it is CancelAbort }).isTrue()
	}

	@Test
	fun `the compiler compiles again after a cancelled compile`() {
		val compiler = JavaLSPTest.getCompiler()
		assertThat(thrownOnFreshThread { compiler.compile(JavaLSPTest.file!!).run { } }).isNull()
		assertThat(compileCancelled(compiler)).isNotNull()

		var batchClosed = true
		var roots = 0
		val error =
			thrownOnFreshThread {
				compiler.compile(JavaLSPTest.file!!).run {
					batchClosed = it.compileBatch.closed
					roots = it.roots.size
				}
			}

		// Without the fixes this throws "Compiler is already in-use!", or hands back the closed batch.
		assertThat(error).isNull()
		assertThat(batchClosed).isFalse()
		assertThat(roots).isGreaterThan(0)
	}

	@Test
	fun `a javac abort while reading a compile makes the next request recompile`() {
		val compiler = JavaLSPTest.getCompiler()
		var aborted: CompileBatch? = null
		val error =
			thrownOnFreshThread {
				compiler.compile(JavaLSPTest.file!!).get {
					aborted = it.compileBatch
					// What completion's attribution (Trees.getScope) hits when its thread is cancelled.
					ProgressManager.instance.cancel(Thread.currentThread())
					CancelService.instance(it.task.context).abortIfCanceled()
				}
			}
		assertThat(causes(error).any { it is CancelAbort }).isTrue()

		var next: CompileBatch? = null
		assertThat(thrownOnFreshThread { compiler.compile(JavaLSPTest.file!!).run { next = it.compileBatch } }).isNull()

		// Unchanged files would otherwise be served the aborted, possibly half-attributed batch from cache.
		assertThat(next).isNotSameInstanceAs(aborted)
		assertThat(next!!.closed).isFalse()
	}
}
