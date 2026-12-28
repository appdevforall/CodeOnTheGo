/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import com.sun.jdi.IncompatibleThreadStateException
import com.sun.jdi.InvalidStackFrameException
import com.sun.jdi.ObjectCollectedException
import com.sun.jdi.ThreadReference
import com.sun.jdi.VMDisconnectedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.appdevforall.codeonthego.lsp.java.debug.utils.EvaluationContext
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

class EvaluationContextTest {
	private lateinit var context: EvaluationContext

	@Before
	fun setUp() {
		context = EvaluationContext()
	}

	@After
	fun tearDown() {
		context.close()
	}

	private fun fakeThread(
		isSuspended: Boolean,
		name: String = "test-thread",
	): ThreadReference {
		val handler =
			object : InvocationHandler {
				override fun invoke(
					proxy: Any,
					method: Method,
					args: Array<out Any>?,
				): Any? =
					when (method.name) {
						"isSuspended" -> isSuspended
						"name" -> name
						"equals" -> args?.getOrNull(0) === proxy
						"hashCode" -> System.identityHashCode(proxy)
						"toString" -> "FakeThreadReference($name)"
						else -> null
					}
			}
		return Proxy.newProxyInstance(
			ThreadReference::class.java.classLoader,
			arrayOf(ThreadReference::class.java),
			handler,
		) as ThreadReference
	}

	@Test
	fun `evaluate returns result when thread is suspended`() =
		runBlocking {
			val thread = fakeThread(isSuspended = true, name = "suspended-thread")

			val result = context.evaluate(thread) { "computed-value" }

			assertThat(result).isEqualTo("computed-value")
		}

	@Test
	fun `evaluate returns null when thread is not suspended`() =
		runBlocking {
			val thread = fakeThread(isSuspended = false, name = "resumed-thread")

			val result = context.evaluate(thread) { "should-never-run" }

			assertThat(result).isNull()
		}

	@Test
	fun `evaluate returns null on InvalidStackFrameException`() =
		runBlocking {
			val thread = fakeThread(isSuspended = true)

			val result =
				context.evaluate<String>(thread) {
					throw InvalidStackFrameException("Thread has been resumed")
				}

			assertThat(result).isNull()
		}

	@Test
	fun `evaluate returns null on IncompatibleThreadStateException`() =
		runBlocking {
			val thread = fakeThread(isSuspended = true)

			val result =
				context.evaluate<String>(thread) {
					throw IncompatibleThreadStateException()
				}

			assertThat(result).isNull()
		}

	@Test
	fun `evaluate returns null on ObjectCollectedException`() =
		runBlocking {
			val thread = fakeThread(isSuspended = true)

			val result =
				context.evaluate<String>(thread) {
					throw ObjectCollectedException()
				}

			assertThat(result).isNull()
		}

	@Test
	fun `evaluate returns null on VMDisconnectedException`() =
		runBlocking {
			val thread = fakeThread(isSuspended = true)

			val result =
				context.evaluate<String>(thread) {
					throw VMDisconnectedException()
				}

			assertThat(result).isNull()
		}

	@Test
	fun `a resume of a thread drops its queued requests with null`() =
		runBlocking {
			val thread = fakeThread(isSuspended = true, name = "cancel-thread")

			val deferred =
				async(Dispatchers.Unconfined) {
					context.evaluate(thread) {
						"should-be-dropped"
					}
				}

			context.resumeAfterEvaluation(thread) {}

			assertThat(deferred.await()).isNull()
		}

	@Test
	fun `a resume of the app drops the queued requests of all threads with null`() =
		runBlocking {
			val thread1 = fakeThread(isSuspended = true, name = "thread-1")
			val thread2 = fakeThread(isSuspended = true, name = "thread-2")

			val first =
				async(Dispatchers.Unconfined) {
					context.evaluate(thread1) {
						"thread-1-val"
					}
				}
			val second =
				async(Dispatchers.Unconfined) {
					context.evaluate(thread2) {
						"thread-2-val"
					}
				}

			context.resumeAfterEvaluation(null) {}

			assertThat(first.await()).isNull()
			assertThat(second.await()).isNull()
		}

	@Test
	fun `a resume of a thread does not strand batches of other threads`() =
		runBlocking {
			val other = fakeThread(isSuspended = true, name = "other-thread")
			val stepped = fakeThread(isSuspended = true, name = "stepped-thread")

			val pending =
				async(Dispatchers.Unconfined) {
					context.evaluate(other) { "other-val" }
				}

			// Lands in the channel during the batching delay for `other`.
			context.resumeAfterEvaluation(stepped) {}

			val result = withTimeout(2_000) { pending.await() }
			assertThat(result).isEqualTo("other-val")
		}

	@Test
	fun `a resume waits for the evaluation that runs, and the ones behind it do not run`() =
		runBlocking {
			val thread = StoppedThread()
			val first = async(Dispatchers.IO) { context.evaluate(thread.ref) { thread.runMethod() } }
			thread.methodRuns.await()
			val second = async(Dispatchers.Unconfined) { context.evaluate(thread.ref) { "second" } }

			val resume = async(Dispatchers.IO) { context.resumeAfterEvaluation(thread.ref) { thread.goOn() } }
			delay(100)
			assertThat(thread.log).isEmpty()
			thread.methodCanEnd.countDown()

			withTimeout(5_000) { resume.await() }
			assertThat(first.await()).isEqualTo("method")
			assertThat(second.await()).isNull()
			assertThat(thread.log).containsExactly("method ends", "goes on").inOrder()
			assertThat(thread.suspended).isFalse()
		}

	@Test
	fun `a resume does not wait forever, and the thread goes on when its evaluation ends`() =
		runBlocking {
			val thread = StoppedThread()
			context.close()
			context = EvaluationContext(maxWaitMs = 50)
			val evaluation = async(Dispatchers.IO) { context.evaluate(thread.ref) { thread.runMethod() } }
			thread.methodRuns.await()

			withTimeout(5_000) { context.resumeAfterEvaluation(null) { thread.goOn() } }
			thread.methodCanEnd.countDown()

			withTimeout(5_000) { evaluation.await() }
			// The next evaluation runs only after the first one is over in every respect.
			context.resumeAfterEvaluation(null) {}
			assertThat(thread.log).containsExactly("goes on", "method ends", "goes on").inOrder()
			assertThat(thread.suspended).isFalse()
		}

	@Test
	fun `a thread stays stopped when another one goes on during its evaluation`() =
		runBlocking {
			val thread = StoppedThread()
			context.close()
			context = EvaluationContext(maxWaitMs = 50)
			val evaluation = async(Dispatchers.IO) { context.evaluate(thread.ref) { thread.runMethod() } }
			thread.methodRuns.await()

			withTimeout(5_000) { context.resumeAfterEvaluation(fakeThread(isSuspended = true)) {} }
			thread.methodCanEnd.countDown()

			withTimeout(5_000) { evaluation.await() }
			context.resumeAfterEvaluation(null) {}
			assertThat(thread.suspended).isTrue()
		}

	/** A stopped thread that the VM stops again when a method that it was made to run ends. */
	private class StoppedThread {
		@Volatile
		var suspended = true
		val log = CopyOnWriteArrayList<String>()
		val methodRuns = CountDownLatch(1)
		val methodCanEnd = CountDownLatch(1)

		val ref =
			Proxy.newProxyInstance(
				ThreadReference::class.java.classLoader,
				arrayOf(ThreadReference::class.java),
			) { self, method, args ->
				when (method.name) {
					"isSuspended" -> suspended
					"resume" -> goOn()
					"name" -> "stopped-thread"
					"equals" -> args[0] === self
					"hashCode" -> System.identityHashCode(self)
					"toString" -> "stopped-thread"
					else -> null
				}
			} as ThreadReference

		fun goOn() {
			suspended = false
			log += "goes on"
		}

		fun runMethod(): String {
			methodRuns.countDown()
			methodCanEnd.await()
			suspended = true
			log += "method ends"
			return "method"
		}
	}

	@Test
	fun `subsequent evaluations in a batch return null when thread resumes during batch`() =
		runBlocking {
			var isSuspended = true
			val handler =
				object : InvocationHandler {
					override fun invoke(
						proxy: Any,
						method: Method,
						args: Array<out Any>?,
					): Any? =
						when (method.name) {
							"isSuspended" -> isSuspended
							"name" -> "dynamic-thread"
							"equals" -> args?.getOrNull(0) === proxy
							"hashCode" -> System.identityHashCode(proxy)
							"toString" -> "FakeThreadReference(dynamic-thread)"
							else -> null
						}
				}
			val thread =
				Proxy.newProxyInstance(
					ThreadReference::class.java.classLoader,
					arrayOf(ThreadReference::class.java),
					handler,
				) as ThreadReference

			val first =
				async {
					context.evaluate(thread) {
						isSuspended = false
						"first"
					}
				}
			val second =
				async {
					context.evaluate(thread) {
						"second"
					}
				}

			assertThat(first.await()).isEqualTo("first")
			assertThat(second.await()).isNull()
		}

	@Test
	fun `processBatches completes remaining batches with null on CancellationException`() =
		runBlocking {
			val thread1 = fakeThread(isSuspended = true, name = "thread-1")
			val thread2 = fakeThread(isSuspended = true, name = "thread-2")

			val cancelled =
				async(Dispatchers.Unconfined) {
					context.evaluate(thread1) {
						throw CancellationException("evaluator cancelled")
					}
				}
			val sibling =
				async(Dispatchers.Unconfined) {
					context.evaluate(thread2) {
						"sibling-val"
					}
				}

			try {
				cancelled.await()
			} catch (_: CancellationException) {
			}

			val siblingResult = withTimeout(2_000) { sibling.await() }
			assertThat(siblingResult).isNull()
		}
}
