package com.itsaky.androidide.app

import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * ADFA-7339: with several IDEApplication instances in one JVM, an IDE handler must never be kept as
 * the "previous" handler, or a crash is passed around until StackOverflowError.
 */
class IdeUncaughtExceptionHandlerTest {
	private var original: Thread.UncaughtExceptionHandler? = null

	@Before
	fun setUp() {
		original = Thread.getDefaultUncaughtExceptionHandler()
	}

	@After
	fun tearDown() {
		Thread.setDefaultUncaughtExceptionHandler(original)
	}

	@Test
	fun otherHandlersAreNotIdeHandlers() {
		assertThat(IdeUncaughtExceptionHandler.isIdeHandler(null)).isFalse()
		assertThat(IdeUncaughtExceptionHandler.isIdeHandler(Thread.UncaughtExceptionHandler { _, _ -> })).isFalse()
		assertThat(IdeUncaughtExceptionHandler.isIdeHandler(IdeUncaughtExceptionHandler { _, _ -> })).isTrue()
	}

	@Test
	fun installNeverReturnsAnIdeHandlerAsPrevious() {
		val system = Thread.UncaughtExceptionHandler { _, _ -> }
		Thread.setDefaultUncaughtExceptionHandler(system)

		val saved = List(3) { IdeUncaughtExceptionHandler.install { _, _ -> } }

		assertThat(saved[0]).isSameInstanceAs(system)
		assertThat(saved.drop(1)).containsExactly(null, null)
		assertThat(IdeUncaughtExceptionHandler.isIdeHandler(Thread.getDefaultUncaughtExceptionHandler())).isTrue()
	}

	@Test
	fun installRecognisesAnIdeHandlerFromAnotherClassLoader() {
		val foreignClass = ChildFirstLoader().loadClass(IdeUncaughtExceptionHandler::class.java.name)
		val delegate: (Thread, Throwable) -> Unit = { _, _ -> }
		val foreign =
			foreignClass
				.getConstructor(Function2::class.java)
				.newInstance(delegate) as Thread.UncaughtExceptionHandler
		// proves the class loaders differ, as in different Robolectric sandboxes
		assertThat(foreign is IdeUncaughtExceptionHandler).isFalse()
		Thread.setDefaultUncaughtExceptionHandler(foreign)

		assertThat(IdeUncaughtExceptionHandler.install { _, _ -> }).isNull()
	}

	/** Defines the IDE handler classes itself and delegates every other class to its parent. */
	private class ChildFirstLoader : ClassLoader(IdeUncaughtExceptionHandlerTest::class.java.classLoader) {
		override fun loadClass(
			name: String,
			resolve: Boolean,
		): Class<*> {
			if (name != HANDLER && name != "$HANDLER\$Companion") return super.loadClass(name, resolve)
			synchronized(this) {
				findLoadedClass(name)?.let { return it }
				val bytes =
					parent
						.getResourceAsStream(name.replace('.', '/') + ".class")!!
						.use { it.readBytes() }
				return defineClass(name, bytes, 0, bytes.size)
			}
		}

		private companion object {
			const val HANDLER = "com.itsaky.androidide.app.IdeUncaughtExceptionHandler"
		}
	}
}
