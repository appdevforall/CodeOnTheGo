package org.appdevforall.cotg.quickbuild.daemon

import org.appdevforall.cotg.quickbuild.daemon.compile.JavaCompileStep
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** Writes every `.class` under [classesDir] into a jar at [target], keeping their relative paths. */
fun writeJar(
	classesDir: File,
	target: File,
) {
	JarOutputStream(target.outputStream()).use { jar ->
		classesDir
			.walkTopDown()
			.filter { it.isFile && it.extension == "class" }
			.forEach { classFile ->
				jar.putNextEntry(JarEntry(classFile.relativeTo(classesDir).invariantSeparatorsPath))
				jar.write(classFile.readBytes())
				jar.closeEntry()
			}
	}
}

/**
 * Compiles `lib.Greeter`, an interface with a default method, into `<dir>/lib.jar`.
 *
 * Below API 24 a class implementing it needs a forwarding method to the desugared `lib.Greeter$-CC`,
 * which d8 writes only when it sees this jar on its classpath (ADFA-5425).
 */
fun greeterLibJar(dir: File): File {
	val source =
		File(dir, "greeter-src/lib/Greeter.java").apply {
			parentFile!!.mkdirs()
			writeText("package lib;\n\npublic interface Greeter {\n\tdefault String greet() { return \"hi\"; }\n}\n")
		}
	val classes = File(dir, "greeter-classes").apply { mkdirs() }
	val compiled = JavaCompileStep.compile(listOf(source), emptyList(), classes)
	check(compiled.success) { "fixture lib compile failed: ${compiled.diagnostics}" }
	return File(dir, "lib.jar").also { writeJar(classes, it) }
}
