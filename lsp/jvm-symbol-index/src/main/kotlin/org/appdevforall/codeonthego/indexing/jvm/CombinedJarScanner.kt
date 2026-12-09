package org.appdevforall.codeonthego.indexing.jvm

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.appdevforall.codeonthego.indexing.util.SourceChangedException
import org.jetbrains.kotlin.analysis.api.KaImplementationDetail
import org.jetbrains.kotlin.analysis.api.impl.base.util.LibraryUtils
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VfsUtilCore
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.org.objectweb.asm.AnnotationVisitor
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.ClassVisitor
import org.jetbrains.org.objectweb.asm.Opcodes
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.jar.JarFile
import kotlin.io.path.notExists
import kotlin.io.path.pathString

/**
 * Scans a JAR and routes each class to the appropriate scanner:
 * [KotlinMetadataScanner] for Kotlin classes, [JarSymbolScanner] for Java.
 */
object CombinedJarScanner {
	private val log = LoggerFactory.getLogger(CombinedJarScanner::class.java)

	@OptIn(KaImplementationDetail::class)
	fun scan(
		rootVf: VirtualFile,
		sourceId: String = rootVf.path,
	): Sequence<JvmSymbol> =
		sequence {
			val allFiles = LibraryUtils.getAllVirtualFilesFromRoot(rootVf, includeRoot = true)
			for (vf in allFiles) {
				val relativePath = VfsUtilCore.getRelativePath(vf, rootVf)?.takeIf { it.isNotEmpty() } ?: vf.name
				if (!isIndexableClassEntry(relativePath)) continue
				try {
					val bytes = vf.contentsToByteArray()
					val symbols =
						if (hasKotlinMetadata(bytes)) {
							KotlinMetadataScanner.parseKotlinClass(bytes.inputStream(), sourceId)
						} else {
							JarSymbolScanner.parseClassFile(bytes.inputStream(), sourceId)
						}
					symbols?.forEach { yield(it) }
				} catch (e: Exception) {
					log.debug("Failed to parse {}: {}", vf.path, e.message)
				}
			}
		}

	/**
	 * Scans [jarPath], routing each class to [KotlinMetadataScanner] or [JarSymbolScanner]. The JAR is
	 * closed when collection completes, fails or is cancelled.
	 *
	 * @throws UnreadableJarException if [jarPath] cannot be opened as a JAR (a truncated download,
	 * corrupt file, etc.). A per-entry parse failure is logged and skipped instead, since the JAR as
	 * a whole is still readable. A JAR that no longer exists (deleted after the caller listed it)
	 * rethrows the open failure unwrapped instead, since the file is gone rather than unreadable.
	 */
	fun scan(
		jarPath: Path,
		sourceId: String = jarPath.pathString,
	): Flow<JvmSymbol> = scan(jarPath, sourceId, expectedIdentity = null)

	/**
	 * [scan], and with an [expectedIdentity], also checks that the JAR it reads still has it.
	 *
	 * @throws UnreadableJarException as [scan] does, and also if the open JAR's entries cannot be read
	 * to compute its identity.
	 * @throws JarChangedException with an [expectedIdentity], if the open JAR's
	 * [identity][JarContentIdentity] is another, before anything is emitted, or if the file's
	 * [stat][jarFingerprint] changed while it was read, after the last emit. The scan reads the file
	 * it opened, which a rewrite of the path after the identity was read may have replaced, so this
	 * keeps rows of other classes from being stored under [expectedIdentity] and shown for every
	 * path with that identity. The source then gets no fingerprint, and the next pass reads the
	 * path's identity again. A JAR replaced by a rename during the scan fails the stat check the same
	 * way, and is rescanned on the next refresh.
	 */
	internal fun scan(
		jarPath: Path,
		sourceId: String,
		expectedIdentity: String?,
	): Flow<JvmSymbol> =
		flow {
			val file = jarPath.toFile()
			// Taken before the open, so a rewrite in place at any time after it changes the stat.
			val statBefore = if (expectedIdentity != null) jarFingerprint(file) else null
			val jar =
				try {
					JarFile(file)
				} catch (e: Exception) {
					if (jarPath.notExists()) throw e
					throw UnreadableJarException(jarPath, e)
				}

			jar.use {
				if (expectedIdentity != null) {
					val identity =
						try {
							JarContentIdentity.identityOf(jar, file)
						} catch (e: Exception) {
							throw UnreadableJarException(jarPath, e)
						}
					if (identity != expectedIdentity) {
						throw JarChangedException(jarPath, "identity $identity, expected $expectedIdentity")
					}
				}
				val entries = jar.entries()
				while (entries.hasMoreElements()) {
					val entry = entries.nextElement()
					if (!isIndexableClassEntry(entry.name)) continue

					// emit stays outside the try so cancellation is not swallowed.
					val symbols =
						try {
							val bytes =
								jar.getInputStream(entry).use { input ->
									val buf = ByteArrayOutputStream(entry.size.toInt().coerceAtLeast(1024))
									input.copyTo(buf)
									buf.toByteArray()
								}

							if (hasKotlinMetadata(bytes)) {
								KotlinMetadataScanner.parseKotlinClass(bytes.inputStream(), sourceId)
							} else {
								JarSymbolScanner.parseClassFile(bytes.inputStream(), sourceId)
							}
						} catch (e: Exception) {
							log.debug("Failed to parse {}: {}", entry.name, e.message)
							null
						}

					symbols?.forEach { emit(it) }
				}
			}
			if (statBefore != null) {
				val statAfter = jarFingerprint(file)
				if (statAfter != statBefore) throw JarChangedException(jarPath, "stat $statAfter, was $statBefore")
			}
		}

	/*
	 * Everything under META-INF is skipped. A multi-release JAR's META-INF/versions/<n>/ copy of a
	 * class shares the base class's key within one source, so indexing it would replace the base
	 * row.
	 *
	 * JarContentIdentity hashes exactly these entries, so equal identities give equal rows only while
	 * the scanner reads nothing but class entries. A change that makes it read anything else (for
	 * example META-INF's `*.kotlin_module` for facades) needs a `c2:` identity or a FORMAT_VERSION bump
	 * (ADFA-7435, agreed with ADFA-7441).
	 */
	internal fun isIndexableClassEntry(relativePath: String): Boolean {
		if (!relativePath.endsWith(".class")) return false
		if (relativePath.startsWith("META-INF/")) return false
		val fileName = relativePath.substringAfterLast('/')
		return fileName != "module-info.class" && fileName != "package-info.class"
	}

	private fun hasKotlinMetadata(classBytes: ByteArray): Boolean {
		var found = false
		try {
			ClassReader(classBytes).accept(
				object : ClassVisitor(Opcodes.ASM9) {
					override fun visitAnnotation(
						descriptor: String?,
						visible: Boolean,
					): AnnotationVisitor? {
						if (descriptor == "Lkotlin/Metadata;") found = true
						return null
					}
				},
				ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
			)
		} catch (_: Exception) {
		}
		return found
	}
}

/** Thrown by [CombinedJarScanner.scan] when [path] cannot be opened as a JAR. */
class UnreadableJarException(
	val path: Path,
	cause: Throwable,
) : Exception("Failed to open JAR: $path", cause)

/**
 * Thrown by [CombinedJarScanner.scan] when the JAR at [path] no longer has the identity its scan was
 * submitted under, or was rewritten while the scan read it.
 */
internal class JarChangedException(
	val path: Path,
	message: String,
) : SourceChangedException("JAR changed since it was identified: $path ($message)")
