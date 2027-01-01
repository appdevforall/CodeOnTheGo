package org.appdevforall.codeonthego.gradle.sqlite

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.appdevforall.codeonthego.utils.FileProvider
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.LineNumberNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode

/** Adds the checks to functions that never return, and ends them with the real `LoopChecks` of the debugger. The JVM verifies the classes as it loads them. */
class LoopCheckWriterTest {
	/** Each `static void` function of it runs until it is stopped, and returns or throws. */
	private val app =
		JavaSource(
			"x.App",
			"""
			package x;
			import java.util.*;
			import java.util.stream.*;
			public class App {
				public static volatile int sink;
				public static final Object LOCK = new Object();
				public static final java.util.concurrent.locks.ReentrantLock OTHER = new java.util.concurrent.locks.ReentrantLock();
				public static int cleaned, caught, fine;
				static int leaf(int a) { return a + 1; }
				static Object creates(int a) { return new StringBuilder(a > 0 ? a : leaf(a)); }
				static void empty() { while (true) { } }
				static void counted() { for (int i = 0; i >= 0; i = (i + 1) & 1023) sink = i; }
				static void tail() { do { sink++; } while (sink != -1); }
				static void skips() { for (long a = 0;; a++) { if ((a & 1) == 0) continue; sink++; } }
				static void choice() { int s = 0; while (true) { switch (s) { case 0: s = 1; continue; case 1: s = 2; continue; default: s = 0; } } }
				static void words() { String s = "a"; while (true) { switch (s) { case "a": s = "b"; continue; case "b": s = "a"; continue; } } }
				static void deepStack() { int a = 1; while (true) { a = a + (sink > 0 ? leaf(a) : a > 3 ? 2 : 1); } }
				static void nested() { while (true) { for (int i = 0; i < 1000; i++) sink += i; } }
				static void catches() { while (true) { try { while (true) sink++; } catch (Throwable t) { caught++; } } }
				static void locked() { synchronized (LOCK) { while (true) sink++; } }
				static void lockedOther() { OTHER.lock(); try { while (true) sink++; } finally { OTHER.unlock(); } }
				static void cleans() { try { while (true) sink++; } finally { for (int i = 0; i < 1000; i++) cleaned++; } }
				static long fib(long n) { return n < 2 ? n : fib(n - 1) + fib(n - 2); }
				static void recursion() { fib(90); }
				static void library() { Stream.iterate(1, i -> i + 1).forEach(i -> { sink = i.intValue(); }); }
				static class Slow {
					static int value = 1;
					static { long end = System.nanoTime() + 400000000L; while (System.nanoTime() < end) sink++; }
				}
				static void initializer() { sink = Slow.value; fine = Slow.value; while (true) sink++; }
				App() { while (sink != -1) sink++; }
				static void constructor() { new App(); }
			}
			""".trimIndent(),
		)

	/** In the debugger's package, whose frames mark where the condition was called. */
	private val harness =
		JavaSource(
			"org.appdevforall.sqlitedebugger.engine.Harness",
			"""
			package org.appdevforall.sqlitedebugger.engine;
			public class Harness {
				/** What ended it, or null after 20 s. */
				public static String stop(java.lang.reflect.Method f) throws Exception {
					Throwable[] thrown = new Throwable[1];
					Thread t = new Thread(() -> {
						try { f.invoke(null); } catch (java.lang.reflect.InvocationTargetException e) { thrown[0] = e.getCause(); }
						catch (Throwable e) { thrown[0] = e; }
					});
					t.setDaemon(true);
					t.start();
					t.join(100);
					if (!t.isAlive()) return "ended by itself: " + thrown[0];
					LoopChecks.stop(new Thread());
					t.join(150);
					if (!t.isAlive()) return "ended with another thread: " + thrown[0];
					LoopChecks.stop(t);
					t.join(20000);
					LoopChecks.clear(t);
					return thrown[0] == null ? null : thrown[0].getClass().getSimpleName();
				}
			}
			""".trimIndent(),
		)

	private val checks by lazy {
		val name = LoopCheckWriter.HELPER
		val source = FileProvider.projectRoot().resolve("subprojects/sqlite-debugger/src/main/java/$name.java").toFile()
		JavaSource(name.replace('/', '.'), source.readText())
	}

	private val compiled by lazy { Compiler.compile(listOf(app, harness, checks)) }

	private fun rewrite(
		bytes: ByteArray,
		readerFlags: Int = 0,
	): ByteArray {
		val writer = ClassWriter(0)
		ClassReader(bytes).accept(LoopCheckWriter.createVisitor(writer), readerFlags)
		return writer.toByteArray()
	}

	private fun loader(readerFlags: Int): ClassLoader {
		val all = compiled.mapValues { (name, bytes) -> if (name.startsWith("x/")) rewrite(bytes, readerFlags) else bytes }
		return object : ClassLoader(javaClass.classLoader) {
			override fun findClass(name: String): Class<*> {
				val bytes = all[name.replace('.', '/')] ?: throw ClassNotFoundException(name)
				return defineClass(name, bytes, 0, bytes.size)
			}
		}
	}

	private fun checksIn(
		bytes: ByteArray,
		method: String,
	): Int {
		val node = ClassNode().also { ClassReader(bytes).accept(it, 0) }
		return node.methods
			.single { it.name == method }
			.instructions
			.count { it is MethodInsnNode && it.owner == LoopCheckWriter.HELPER }
	}

	/** AGP reads the classes with expanded frames or without, by its frames mode. */
	@Test
	fun `a function that never returns can be stopped, and its locks are free`() {
		for (flags in listOf(0, ClassReader.EXPAND_FRAMES)) {
			val loader = loader(flags)
			val stop =
				loader
					.loadClass("org.appdevforall.sqlitedebugger.engine.Harness")
					.getMethod("stop", java.lang.reflect.Method::class.java)
			val app = loader.loadClass("x.App")
			val functions =
				app.declaredMethods.filter { it.returnType == Void.TYPE && it.parameterCount == 0 && !it.isSynthetic }.sortedBy { it.name }
			assertThat(functions.size).isEqualTo(16)
			for (function in functions) {
				function.isAccessible = true
				assertWithMessage(function.name).that(stop.invoke(null, function)).isEqualTo("StoppedError")
			}

			fun field(name: String) = app.getField(name).get(null)
			assertThat(field("cleaned")).isEqualTo(1000)
			assertThat(field("caught")).isEqualTo(2)
			assertWithMessage("the class whose initializer ran works").that(field("fine")).isEqualTo(1)
			val free =
				Thread {
					synchronized(field("LOCK")) { }
					(field("OTHER") as java.util.concurrent.locks.ReentrantLock).lock()
				}.apply {
					isDaemon = true
					start()
					join(10_000)
				}
			assertThat(free.isAlive).isFalse()
		}
	}

	@Test
	fun `only loops and methods that call something are checked`() {
		val bytes = rewrite(compiled.getValue("x/App"))
		assertThat(checksIn(bytes, "leaf")).isEqualTo(0)
		assertThat(checksIn(bytes, "fib")).isEqualTo(1)
		assertThat(checksIn(bytes, "empty")).isEqualTo(1)
		assertThat(checksIn(bytes, "<clinit>")).isEqualTo(0)
	}

	/** D8 of AGP 9.3 fails on the class otherwise, and the JVM too. */
	@Test
	fun `a method that begins with a new object and a choice stays valid`() {
		val creates = loader(0).loadClass("x.App").getDeclaredMethod("creates", Int::class.java).apply { isAccessible = true }
		assertThat((creates.invoke(null, 5) as StringBuilder).capacity()).isEqualTo(5)
		val node = ClassNode().also { ClassReader(rewrite(compiled.getValue("x/App"))).accept(it, 0) }
		val code = node.methods.single { it.name == "creates" }.instructions
		val firstLine = code.first { it is LineNumberNode || it.opcode >= 0 }
		assertThat(firstLine).isInstanceOf(LineNumberNode::class.java)
	}

	@Test
	fun `a method at the limit of the size stays as it is`() {
		fun bytes(size: Int): ByteArray {
			val node = ClassNode(Opcodes.ASM9)
			node.visit(Opcodes.V1_5, Opcodes.ACC_PUBLIC, "x/Big", null, "java/lang/Object", null)
			val m = MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "big", "()V", null, null)
			repeat(size - 4) { m.visitInsn(Opcodes.NOP) }
			m.visitMethodInsn(Opcodes.INVOKESTATIC, "x/Big", "big", "()V", false)
			m.visitInsn(Opcodes.RETURN)
			node.methods.add(m)
			return ClassWriter(0).also(node::accept).toByteArray()
		}
		assertThat(checksIn(rewrite(bytes(65_532)), "big")).isEqualTo(1)
		assertThat(checksIn(rewrite(bytes(65_533)), "big")).isEqualTo(0)
	}

	@Test
	fun `the debugger, requery, androidx and Kotlin are left alone`() {
		assertThat(LoopCheckWriter.handles("x.App")).isTrue()
		assertThat(LoopCheckWriter.handles("com.google.gson.Gson")).isTrue()
		for (name in listOf(
			"org.appdevforall.sqlitedebugger.engine.LoopChecks",
			"io.requery.android.database.sqlite.SQLiteDatabase",
			"androidx.room.Room",
			"kotlin.text.Regex",
			"kotlinx.coroutines.BuildersKt",
		)) {
			assertWithMessage(name).that(LoopCheckWriter.handles(name)).isFalse()
		}
	}
}
