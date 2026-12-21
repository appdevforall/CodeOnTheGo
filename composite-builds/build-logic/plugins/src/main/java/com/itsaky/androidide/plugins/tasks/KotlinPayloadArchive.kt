package com.itsaky.androidide.plugins.tasks

import java.io.File
import java.security.MessageDigest
import java.time.LocalDateTime
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * The build side of the Kotlin payload (ADR 0020): its key, its archive and the checks on its inputs.
 * Debug builds load the payload through a `DexClassLoader` from `kotlin-payload-stable-<key>.jar` and
 * `kotlin-payload-volatile-<key>.jar`; `KotlinPayloadFiles` in `:lsp:kotlin-shim` is the device side.
 */
internal object KotlinPayloadArchive {
	const val DESUGAR_JSON = "META-INF/desugar/d8/desugar.json"
	const val TRACE_REFERENCES = "com/android/tools/r8/tracereferences/TraceReferences.class"

	private const val KEY_LENGTH = 16

	// DOS time has no zone; a LocalDateTime is written as is.
	private val ENTRY_TIME: LocalDateTime = LocalDateTime.of(1980, 2, 1, 0, 0)

	val STABLE_REQUIRED =
		listOf(
			"META-INF/extensions/compiler.xml",
			"META-INF/analysis-api/analysis-api-fir.xml",
			"META-INF/services/org.jetbrains.kotlin.builtins.BuiltInsLoader",
		)

	val VOLATILE_REQUIRED =
		listOf(
			"META-INF/kt-lsp/kt-lsp.xml",
			"org/appdevforall/codeonthego/lsp/kotlin/KotlinPayloadImpl.class",
		)

	/**
	 * The first 16 hex characters of a SHA-256 over what decides the dex: each input jar's content hash in
	 * order, the D8 version, the desugar configuration and the D8 arguments. A jar's content hash covers its
	 * entries' names and uncompressed bytes, not the jar's own name, its file or entry times, its entry order
	 * or its compression (as with Gradle's classpath normalization): a zlib other than stock compresses the
	 * same entries to other bytes, and the same inputs built elsewhere must give the same key.
	 */
	fun key(
		programJars: List<File>,
		resourceJars: List<File>,
		d8Version: String,
		desugarJson: ByteArray,
		compileSdk: Int,
		d8Args: List<String>,
	): String {
		val text =
			buildString {
				programJars.forEach { append("program ${contentHash(it)}\n") }
				resourceJars.forEach { append("resource ${contentHash(it)}\n") }
				append("d8 ${d8Version.trim()}\n")
				append("desugar ${sha256(desugarJson)}\n")
				// D8 desugars against android.jar (--lib). Its level counts, not its bytes: a platform
				// revision rebuilds that jar, and hashing it would split developers' keys from CI's.
				append("compileSdk $compileSdk\n")
				append("args ${d8Args.joinToString("\u0000")}\n")
			}
		return sha256(text.toByteArray()).take(KEY_LENGTH)
	}

	/** SHA-256 over each file entry's name and the SHA-256 of its uncompressed bytes, sorted by name. */
	private fun contentHash(jar: File): String {
		val lines = mutableListOf<String>()
		forEachFile(jar) { name, read -> lines += "$name\u0000${sha256(read())}\n" }
		lines.sort()
		val digest = MessageDigest.getInstance("SHA-256")
		lines.forEach { digest.update(it.toByteArray()) }
		return hex(digest.digest())
	}

	/** The key of a built part: its own content. Names the installed volatile part, which only this APK carries. */
	fun fileKey(file: File): String = sha256(file).take(KEY_LENGTH)

	fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

	private fun sha256(file: File): String {
		val digest = MessageDigest.getInstance("SHA-256")
		file.inputStream().use { input ->
			val buffer = ByteArray(1 shl 16)
			while (true) {
				val n = input.read(buffer)
				if (n < 0) break
				digest.update(buffer, 0, n)
			}
		}
		return hex(digest.digest())
	}

	private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

	fun readEntry(
		jar: File,
		name: String,
	): ByteArray =
		ZipFile(jar).use { zip ->
			val entry = zip.getEntry(name) ?: error("$jar has no $name")
			zip.getInputStream(entry).use { it.readBytes() }
		}

	fun hasEntry(
		jar: File,
		name: String,
	): Boolean = ZipFile(jar).use { it.getEntry(name) != null }

	/**
	 * Writes [out]: the `classes*.dex` files of [dexDir] STORED, so the runtime can map them, then every
	 * resource of [jars]. Entries are sorted and carry one fixed time, so equal inputs give equal bytes.
	 * Fails when two jars hold different files at one path; identical copies are kept once. A jar may be a directory.
	 */
	fun writeArchive(
		dexDir: File,
		jars: List<File>,
		out: File,
	) {
		val dexFiles =
			dexDir
				.listFiles { f -> f.isFile && DEX_NAME.matches(f.name) }
				.orEmpty()
				.sortedBy {
					DEX_NAME
						.find(it.name)!!
						.groupValues[1]
						.ifEmpty { "1" }
						.toInt()
				}
		require(dexFiles.isNotEmpty()) { "D8 wrote no classes*.dex to $dexDir" }

		val resources = sortedMapOf<String, Pair<ByteArray, File>>()
		for (jar in jars) {
			forEachFile(jar) { name, read ->
				if (!isResource(name)) return@forEachFile
				val bytes = read()
				val previous = resources[name]
				if (previous == null) {
					resources[name] = bytes to jar
				} else if (!previous.first.contentEquals(bytes)) {
					error("$name differs between ${previous.second.name} and ${jar.name}")
				}
			}
		}

		out.parentFile.mkdirs()
		ZipOutputStream(out.outputStream().buffered()).use { zip ->
			for (dex in dexFiles) {
				val bytes = dex.readBytes()
				val entry =
					ZipEntry(dex.name).apply {
						method = ZipEntry.STORED
						size = bytes.size.toLong()
						compressedSize = bytes.size.toLong()
						crc = CRC32().apply { update(bytes) }.value
						timeLocal = ENTRY_TIME
					}
				zip.putNextEntry(entry)
				zip.write(bytes)
				zip.closeEntry()
			}
			for ((name, value) in resources) {
				zip.putNextEntry(ZipEntry(name).apply { timeLocal = ENTRY_TIME })
				zip.write(value.first)
				zip.closeEntry()
			}
		}
	}

	/**
	 * What would break the payload, found from its inputs alone: a class in both parts or in a part and the
	 * app (the parent-first loader would silently use the app's), and a file the payload cannot work without.
	 * Lists at most [limit] classes per kind of problem.
	 */
	fun problems(
		stableJars: List<File>,
		volatileJars: List<File>,
		appJars: List<File>,
		limit: Int = 20,
	): List<String> {
		val stable = classes(stableJars)
		val volatile = classes(volatileJars)
		val app = classes(appJars)
		val result = mutableListOf<String>()

		fun overlap(
			what: String,
			a: Set<String>,
			b: Set<String>,
		) {
			val both = a.intersect(b).sorted()
			if (both.isNotEmpty()) {
				result += "${both.size} classes in $what, e.g.:\n" + both.take(limit).joinToString("\n") { "  $it" }
			}
		}
		overlap("both payload parts", stable, volatile)
		overlap("the stable part and the app", stable, app)
		overlap("the volatile part and the app", volatile, app)

		fun require(
			what: String,
			jars: List<File>,
			names: List<String>,
		) {
			val present = jars.flatMap { entryNames(it) }.toSet()
			names.filterNot { it in present }.forEach { result += "the $what inputs lack $it" }
		}
		require("stable", stableJars, STABLE_REQUIRED)
		require("volatile", volatileJars, VOLATILE_REQUIRED)
		return result
	}

	/**
	 * The modules a build that links `:lsp:kotlin` would resolve newer than the app does. The payload resolves
	 * consistently with the app, so it gets the app's older version, and code built against the newer one can
	 * fail at run time. [linked] and [app] map `group:module` to the resolved version.
	 */
	fun downgrades(
		linked: Map<String, String>,
		app: Map<String, String>,
	): List<String> =
		linked
			.filter { (module, version) -> app[module]?.let { it != version } == true }
			.toSortedMap()
			.map { (module, version) ->
				"$module: a build that links :lsp:kotlin resolves $version, the payload gets the app's ${app[module]}"
			}

	private val DEX_NAME = Regex("""classes(\d*)\.dex""")

	private fun isResource(name: String): Boolean =
		!name.endsWith(".class") &&
			name != "META-INF/MANIFEST.MF" &&
			!name.startsWith("META-INF/versions/") &&
			!SIGNATURE.matches(name)

	private val SIGNATURE = Regex("""META-INF/[^/]+\.(SF|RSA|DSA|EC)""")

	private fun entryNames(jar: File): List<String> {
		val names = mutableListOf<String>()
		forEachFile(jar) { name, _ -> names += name }
		return names
	}

	/**
	 * Calls [action] with the path and a reader of each file in [jar]. A project dependency's artifact can be
	 * a directory instead of a jar (`android-java-res` of `:lsp:kotlin` is), so a directory counts like a jar.
	 */
	private fun forEachFile(
		jar: File,
		action: (name: String, read: () -> ByteArray) -> Unit,
	) {
		if (jar.isDirectory) {
			jar
				.walk()
				.filter { it.isFile }
				.sortedBy { it.relativeTo(jar).invariantSeparatorsPath }
				.forEach { file -> action(file.relativeTo(jar).invariantSeparatorsPath, file::readBytes) }
		} else {
			ZipFile(jar).use { zip ->
				for (entry in zip.entries()) {
					if (!entry.isDirectory) action(entry.name) { zip.getInputStream(entry).use { it.readBytes() } }
				}
			}
		}
	}

	private fun classes(jars: List<File>): Set<String> =
		jars
			.flatMap { entryNames(it) }
			.filter { it.endsWith(".class") && !it.startsWith("META-INF/") && !it.endsWith("module-info.class") }
			.toSet()
}
