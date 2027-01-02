package org.appdevforall.codeonthego.gradle.quickbuild

import com.android.tools.r8.ArchiveClassFileProvider
import com.android.tools.r8.ClassFileResourceProvider
import com.android.tools.r8.DiagnosticsHandler
import com.android.tools.r8.DirectoryClassFileProvider
import com.android.tools.r8.ProgramResource
import org.gradle.api.GradleException
import java.io.Closeable
import java.io.File
import java.io.IOException

/**
 * A D8 classpath over several jars and class directories in which each class resolves from the
 * first entry that defines it, the way javac reads a classpath. D8 given the same entries as
 * plain classpath files fails with "Classpath type already present" on any class two of them
 * define. Resolving per class, not per entry, keeps every other class of a partially overlapping
 * entry visible: below API 24 D8 needs each classpath interface to forward its default methods.
 */
internal class FirstWinsClassFileProvider private constructor(
	private val providers: List<ClassFileResourceProvider>,
) : ClassFileResourceProvider,
	Closeable {
	private val ownerByDescriptor: Map<String, ClassFileResourceProvider> =
		buildMap {
			providers.forEach { entry ->
				entry.classDescriptors.forEach { descriptor -> putIfAbsent(descriptor, entry) }
			}
		}

	override fun getClassDescriptors(): Set<String> = ownerByDescriptor.keys

	override fun getProgramResource(descriptor: String): ProgramResource? = ownerByDescriptor[descriptor]?.getProgramResource(descriptor)

	override fun finished(handler: DiagnosticsHandler) {
		providers.forEach { it.finished(handler) }
	}

	override fun close() {
		providers.filterIsInstance<Closeable>().forEach { it.close() }
	}

	companion object {
		/**
		 * Opens [classpath] in order. D8's own archive reader decides what counts as a class, so
		 * `module-info.class` and `META-INF/` entries never shadow anything.
		 *
		 * @param classpath jars and class directories, earliest winning; a missing entry is skipped.
		 * @return a provider the caller closes once D8 is done with it.
		 * @throws GradleException when an existing entry cannot be read as an archive.
		 */
		fun open(classpath: List<File>): FirstWinsClassFileProvider {
			val opened = mutableListOf<ClassFileResourceProvider>()
			try {
				classpath.distinct().forEach { entry ->
					when {
						entry.isDirectory -> opened += DirectoryClassFileProvider.fromDirectory(entry.toPath())
						entry.isFile -> opened += ArchiveClassFileProvider(entry.toPath())
					}
				}
			} catch (e: IOException) {
				opened.filterIsInstance<Closeable>().forEach { it.close() }
				throw GradleException("Quick Build: cannot read a payload classpath entry: ${e.message}", e)
			}
			return FirstWinsClassFileProvider(opened)
		}
	}
}
