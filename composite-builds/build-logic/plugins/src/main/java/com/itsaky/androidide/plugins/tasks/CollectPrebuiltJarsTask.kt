package com.itsaky.androidide.plugins.tasks

import com.aayushatharva.brotli4j.Brotli4jLoader
import com.aayushatharva.brotli4j.decoder.BrotliInputStream
import com.google.gson.JsonParser
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.w3c.dom.Element
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Collects the JARs whose symbols CoGo ships prebuilt (ADFA-7441) into [outputDirectory], with
 * `jars.txt` listing their names: the android.jar of the newest platform in the SDK archive, the `classes.jar` of every AAR
 * in the bundled Maven repository (Gradle extracts it unchanged on the phone), and every JAR of every
 * library those AARs depend on, following each library's Gradle module metadata (or, without it, its `.pom`)
 * through the repository. A library added to projects by the Android or Kotlin Gradle plugin rather than by
 * an AAR, such as kotlin-reflect, is not prebuilt; the phone scans it when a project uses it.
 *
 * [sdkArchives] and [mavenArchives] are candidates in order of preference, each a zip or a Brotli-compressed
 * zip (`.br`); the first that exists and is not empty is used. With neither archive present (a build without the
 * downloaded assets), the list is empty and the app ships no prebuilt libraries.
 */
abstract class CollectPrebuiltJarsTask : DefaultTask() {
	@get:InputFiles
	@get:PathSensitive(PathSensitivity.NAME_ONLY)
	abstract val sdkArchives: ConfigurableFileCollection

	@get:InputFiles
	@get:PathSensitive(PathSensitivity.NAME_ONLY)
	abstract val mavenArchives: ConfigurableFileCollection

	@get:OutputDirectory
	abstract val outputDirectory: DirectoryProperty

	@TaskAction
	fun collect() {
		val out = outputDirectory.get().asFile.apply { deleteRecursively() }
		val jarsDir = File(out, "jars").apply { mkdirs() }
		val jars = mutableListOf<File>()

		// A checkout holds empty placeholders for the archives until they are downloaded.
		val sdk = sdkArchives.files.firstOrNull { it.isFile && it.length() > 0 }
		val maven = mavenArchives.files.firstOrNull { it.isFile && it.length() > 0 }
		if (sdk == null || maven == null) {
			logger.warn("Prebuilt JVM symbols: no SDK or Maven repository archive; the app ships none.")
		} else {
			jars += extractAndroidJar(sdk, jarsDir)
			val repoDir = File(out, "repo")
			jars += collectRepository(maven, repoDir, jarsDir)
			repoDir.deleteRecursively()
		}
		// Names, not paths, so the list is the same in every checkout.
		File(out, "jars.txt").writeText(jars.joinToString("\n") { it.name })
		logger.lifecycle("Prebuilt JVM symbols: ${jars.size} JARs collected")
	}

	private fun open(archive: File): InputStream {
		val raw = archive.inputStream().buffered()
		if (!archive.name.endsWith(".br")) return raw
		Brotli4jLoader.ensureAvailability()
		return BrotliInputStream(raw)
	}

	/** Extracts the android.jar of the newest `platforms/android-<n>` in [sdk]. */
	private fun extractAndroidJar(
		sdk: File,
		jarsDir: File,
	): File {
		val pattern = Regex("""(?:^|/)platforms/android-(\d+)/android\.jar$""")
		val target = File(jarsDir, "android.jar")
		var newest = -1
		ZipInputStream(open(sdk)).use { zip ->
			while (true) {
				val entry = zip.nextEntry ?: break
				val level =
					pattern
						.find(entry.name)
						?.groupValues
						?.get(1)
						?.toInt() ?: continue
				if (level <= newest) continue
				newest = level
				target.outputStream().use { zip.copyTo(it) }
			}
		}
		check(newest >= 0) { "No platforms/android-<n>/android.jar in ${sdk.name}" }
		logger.lifecycle("Prebuilt JVM symbols: android.jar of android-$newest")
		return target
	}

	/**
	 * Unpacks [archive] to [repoDir], then returns the AARs' classes.jar files and the JARs of every library
	 * the AARs depend on, directly or not.
	 */
	private fun collectRepository(
		archive: File,
		repoDir: File,
		jarsDir: File,
	): List<File> {
		ZipInputStream(open(archive)).use { zip ->
			while (true) {
				val entry = zip.nextEntry ?: break
				if (entry.isDirectory) continue
				val target = File(repoDir, entry.name).canonicalFile
				check(target.path.startsWith(repoDir.canonicalPath + File.separator)) { "Entry outside the repository: ${entry.name}" }
				target.parentFile.mkdirs()
				target.outputStream().use { zip.copyTo(it) }
			}
		}
		// group:name -> the directory of each version the repository has
		val versions =
			repoDir
				.walkTopDown()
				.filter { it.isFile && (it.extension == "pom" || it.extension == "module") }
				.map { it.parentFile }
				.distinct()
				.groupBy { coordinateOf(repoDir, it) }
		val aars =
			repoDir
				.walkTopDown()
				.filter { it.isFile && it.extension == "aar" }
				.sortedBy { it.path }
				.toList()

		val result = aars.mapNotNull { extractClassesJar(it, repoDir, jarsDir) }.toMutableList()
		val seen = aars.mapTo(LinkedHashSet()) { coordinateOf(repoDir, it.parentFile) }
		val pending = ArrayDeque(seen)
		val reached = sortedSetOf<String>()
		while (pending.isNotEmpty()) {
			val coordinate = pending.removeFirst()
			for (dir in versions[coordinate].orEmpty()) {
				for (dep in dependenciesOf(dir)) {
					if (dep !in versions || !seen.add(dep)) continue
					pending += dep
					reached += dep
				}
			}
		}
		for (coordinate in reached) {
			for (dir in versions.getValue(coordinate).sortedBy { it.path }) {
				dir
					.listFiles(::isLibraryJar)
					.orEmpty()
					.sortedBy { it.name }
					.forEach { result += it.copyTo(File(jarsDir, flatName(repoDir, it)), overwrite = true) }
			}
		}
		return result
	}

	private fun extractClassesJar(
		aar: File,
		repoDir: File,
		jarsDir: File,
	): File? =
		ZipFile(aar).use { zip ->
			val entry = zip.getEntry("classes.jar") ?: return null
			val target = File(jarsDir, flatName(repoDir, aar) + ".classes.jar")
			zip.getInputStream(entry).use { input -> target.outputStream().use { input.copyTo(it) } }
			target
		}

	/** `group:name` of a repository version directory, from its path `group/as/dirs/name/version`. */
	private fun coordinateOf(
		repoDir: File,
		versionDir: File,
	): String {
		val parts = versionDir.relativeTo(repoDir).invariantSeparatorsPath.split('/')
		return parts.dropLast(2).joinToString(".") + ":" + parts[parts.size - 2]
	}

	private fun isLibraryJar(file: File) =
		file.isFile && file.extension == "jar" && !file.name.endsWith("-sources.jar") && !file.name.endsWith("-javadoc.jar")

	private fun flatName(
		repoDir: File,
		artifact: File,
	) = artifact.relativeTo(repoDir).invariantSeparatorsPath.replace('/', '_')

	/**
	 * The `group:name` of each library one version of a library depends on for an Android or JVM build.
	 * Versions are ignored: Gradle resolves each library to the highest version a project's graph asks for,
	 * which may be any version the repository has, so every version of a library that is reached is taken.
	 */
	private fun dependenciesOf(versionDir: File): List<String> {
		val files = versionDir.listFiles().orEmpty()
		files.firstOrNull { it.extension == "module" }?.let { return moduleDependencies(it) }
		return files.firstOrNull { it.extension == "pom" }?.let(::pomDependencies).orEmpty()
	}

	/**
	 * The libraries a Gradle module metadata file's Android or JVM library variants depend on or redirect to
	 * (a Kotlin Multiplatform library's JVM variant is `available-at` another module).
	 */
	private fun moduleDependencies(module: File): List<String> {
		val found = mutableListOf<String>()
		val variants = JsonParser.parseString(module.readText()).asJsonObject.getAsJsonArray("variants") ?: return found
		for (variant in variants.map { it.asJsonObject }) {
			val attributes = variant.getAsJsonObject("attributes")

			fun attribute(name: String) = attributes?.get(name)?.asString
			if ((attribute("org.gradle.category") ?: "library") != "library") continue
			if (attribute("org.gradle.usage")?.let { it != "java-api" && it != "java-runtime" } == true) continue
			if (attribute("org.jetbrains.kotlin.platform.type")?.let { it != "jvm" && it != "androidJvm" } == true) continue
			variant.getAsJsonObject("available-at")?.let { found += "${it["group"].asString}:${it["module"].asString}" }
			variant.getAsJsonArray("dependencies")?.forEach {
				val dep = it.asJsonObject
				found += "${dep["group"].asString}:${dep["module"].asString}"
			}
		}
		return found
	}

	/**
	 * The libraries a `.pom` depends on at compile or runtime scope, leaving out optional ones. Only the
	 * project's own `dependencies` count, not those of `dependencyManagement`, build plugins or profiles.
	 * `${project.groupId}`, `${project.artifactId}`, `${project.version}` and the pom's own properties are
	 * resolved.
	 */
	private fun pomDependencies(pom: File): List<String> {
		// A .pom is outside input: parse it without reading external entities or DTDs.
		val factory =
			DocumentBuilderFactory.newInstance().apply {
				setFeature("http://xml.org/sax/features/external-general-entities", false)
				setFeature("http://xml.org/sax/features/external-parameter-entities", false)
				setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
				isXIncludeAware = false
				isExpandEntityReferences = false
			}
		val project = factory.newDocumentBuilder().parse(pom).documentElement
		val parent = child(project, "parent")
		val properties = mutableMapOf<String, String?>()
		child(project, "properties")?.let { element ->
			elements(element).forEach { properties[it.nodeName] = it.textContent.trim() }
		}
		properties["project.groupId"] = text(project, "groupId") ?: parent?.let { text(it, "groupId") }
		properties["project.artifactId"] = text(project, "artifactId")
		properties["project.version"] = text(project, "version") ?: parent?.let { text(it, "version") }
		val property = Regex("""\$\{([^}]+)}""")

		fun resolved(value: String?) = value?.replace(property) { properties[it.groupValues[1]] ?: it.value }
		val found = mutableListOf<String>()
		for (dep in child(project, "dependencies")?.let(::elements).orEmpty()) {
			if (dep.nodeName != "dependency") continue
			val scope = text(dep, "scope") ?: "compile"
			if (scope != "compile" && scope != "runtime") continue
			if (text(dep, "optional") == "true") continue
			val group = resolved(text(dep, "groupId")) ?: continue
			val name = resolved(text(dep, "artifactId")) ?: continue
			found += "$group:$name"
		}
		return found
	}

	private fun elements(element: Element): List<Element> {
		val nodes = element.childNodes
		return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }
	}

	private fun child(
		element: Element,
		tag: String,
	): Element? = elements(element).firstOrNull { it.nodeName == tag }

	private fun text(
		element: Element,
		tag: String,
	): String? = child(element, tag)?.textContent?.trim()
}
