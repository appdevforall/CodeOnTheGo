package org.appdevforall.codeonthego.gradle

import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.dsl.ApplicationBaseFlavor
import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.CommonExtension
import com.android.build.api.dsl.VariantDimension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.android.build.api.variant.ApplicationVariant
import com.android.build.gradle.internal.tasks.MergeJavaResourceTask
import com.android.build.gradle.internal.tasks.MergeNativeLibsTask
import com.itsaky.androidide.buildinfo.BuildInfo
import org.gradle.api.Action
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.w3c.dom.Element
import java.io.File
import java.util.concurrent.Callable
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Puts CoGo's wrap.sh into the debuggable variants of a Debug build (ADFA-7162), so the app starts
 * with a JDWP agent when CoGo has armed that start. Applied when `cotg.wrapsh.enabled` is true,
 * which only the Debug action sets: a Run build of the same variant carries no wrap.sh.
 *
 * Android runs `lib/<abi>/wrap.sh` only from the ABI it installs, and installs only the ABIs that
 * hold the app's native libraries, so ours goes into exactly those (all of them for an app with
 * none). A wrap.sh the project already has in its Java resources is renamed to
 * `lib/<abi>/libcotg_user_wrap.so` and added as a native library, so it is extracted executable and
 * ours runs it.
 *
 * How it hooks AGP, chosen by reading AGP 7.3.0 and 9.3.1 (the oldest supported and the repo's):
 * - The public API cannot do it. `variant.packaging.jniLibs.useLegacyPackaging` is a read-only
 *   Provider, so legacy packaging is set on the DSL in finalizeDsl. The merged Java resources
 *   (`MERGED_JAVA_RES`) are not Transformable in 7.3, and the merged native libs are internal in both.
 * - The project's wrap.sh is copied from `process<Variant>JavaRes` (a Sync of the source resources
 *   in both versions) into a generated jniLibs directory, a public API. Reading it from the merged
 *   Java resources instead would be a cycle: placing ours needs the merged native libs first.
 * - Ours is written by a doLast on `merge<Variant>JavaResource` (MergeJavaResourceTask: outputFile,
 *   a jar, in both; never skipped as empty, not cacheable), which reads the ABIs from
 *   `merge<Variant>NativeLibs` (MergeNativeLibsTask: outputDir holding `lib/<abi>/` in both). The
 *   APK takes its native libs from `strip<Variant>DebugSymbols` downstream of that merge.
 */
class WrapShPlugin : Plugin<Project> {
	companion object {
		private val logger = Logging.getLogger(WrapShPlugin::class.java)

		const val TEMPLATE_RESOURCE = "/cotg/wrap.sh"
		const val USER_WRAP_SO = "libcotg_user_wrap.so"

		/** The ABIs an app with no ABI filter can be installed as. */
		val ALL_ABIS = listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")

		const val EXTRACT_NATIVE_LIBS_MESSAGE =
			"Debug needs android:extractNativeLibs to be true or unset. Remove extractNativeLibs=\"false\" " +
				"from AndroidManifest.xml, or turn off the experiment to debug with wireless pairing."

		const val ABI_SPLITS_MESSAGE =
			"The \"Debug without pairing\" experiment (ADFA-7723) does not support ABI splits " +
				"(splits.abi). Turn off ABI splits, or turn off the experiment to debug with wireless pairing."

		internal fun template(): String =
			WrapShPlugin::class.java.getResourceAsStream(TEMPLATE_RESOURCE)?.use { it.readBytes().decodeToString() }
				?: throw GradleException("wrap.sh template '$TEMPLATE_RESOURCE' is missing from the CoGo Gradle plugin")
	}

	override fun apply(target: Project) {
		if (!target.plugins.hasPlugin(APP_PLUGIN)) {
			return
		}

		if (target.isTestEnv) {
			logger.lifecycle("Applying {} to project '{}'", javaClass.simpleName, target.path)
		}

		val components = target.extensions.getByType(ApplicationAndroidComponentsExtension::class.java)
		val template = template()
		var isCogo = false
		var abiSplits = false
		val abiFilters = AbiFilters()

		components.finalizeDsl { ext ->
			// Through CommonExtension: ApplicationExtension's own getter returns another type on AGP 9.
			val defaultConfig = CommonExtension::class.java.getMethod("getDefaultConfig").invoke(ext) as VariantDimension
			val applicationId = (defaultConfig as? ApplicationBaseFlavor)?.applicationId ?: ext.namespace
			if (applicationId == BuildInfo.PACKAGE_NAME) {
				isCogo = true
				logger.lifecycle("Skipping wrap.sh for project '{}': this is CoGo itself", target.path)
				return@finalizeDsl
			}

			// Java resources are not split per ABI, so v7's wrap.sh would reach the v8 APK and
			// change which ABI the phone installs. Only read here: cotg.wrapsh.enabled is
			// build-wide, so failing here would fail a module that is not being debugged.
			abiSplits = ext.splits.abi.isEnable

			configureJniPackaging(ext)
			abiFilters.read(ext, defaultConfig)
		}

		components.onDebuggableVariants { variant ->
			if (!isCogo) {
				configureVariant(target, variant, abiFilters.forVariant(variant), template, abiSplits)
			}
		}
	}

	/**
	 * Legacy packaging (P0: API 28 and 30 run wrap.sh only from an extracted lib dir), global to the
	 * module, which only a Debug build applies this plugin to. By reflection: AGP 8 replaced
	 * `packagingOptions: PackagingOptions` with `packaging: Packaging`, so a call compiled against
	 * either fails on the other.
	 */
	private fun configureJniPackaging(ext: ApplicationExtension) {
		val getter =
			CommonExtension::class.java.methods.firstOrNull { it.name == "getPackaging" && it.parameterCount == 0 }
				?: CommonExtension::class.java.getMethod("getPackagingOptions")
		val getJniLibs = getter.returnType.getMethod("getJniLibs")
		val jniLibs = getJniLibs.invoke(getter.invoke(ext))
		getJniLibs.returnType.getMethod("setUseLegacyPackaging", Boolean::class.javaObjectType).invoke(jniLibs, true)
		// The project's wrap.sh is a script, not an ELF file.
		@Suppress("UNCHECKED_CAST")
		val keep = getJniLibs.returnType.getMethod("getKeepDebugSymbols").invoke(jniLibs) as MutableSet<String>
		keep += "**/$USER_WRAP_SO"
	}

	private fun configureVariant(
		project: Project,
		variant: ApplicationVariant,
		allowedAbis: Set<String>,
		template: String,
		abiSplits: Boolean,
	) {
		val variantCap = variant.name.replaceFirstChar { it.uppercase() }
		val processJavaRes = "process${variantCap}JavaRes"
		val mergeJavaRes = "merge${variantCap}JavaResource"
		val mergeNativeLibs = "merge${variantCap}NativeLibs"
		val packageTask = "package$variantCap"
		val outDir = project.layout.buildDirectory.dir("intermediates/cotg_wrap_sh/${variant.name}")

		val userScripts =
			project.tasks.register(
				variant.generateTaskName("extract", "CotgUserWrapSh"),
				ExtractUserWrapShTask::class.java,
			) { task ->
				// A Callable, since AGP registers its tasks only after onVariants.
				task.javaResources.from(Callable { project.tasks.named(processJavaRes) })
				task.allowedAbis.set(allowedAbis)
				task.outputDir.set(outDir.map { it.dir("user-scripts") })
			}
		val jniLibs =
			variant.sources.jniLibs
				?: throw GradleException("wrap.sh cannot be added to variant '${variant.name}': it has no jniLibs sources")
		jniLibs.addGeneratedSourceDirectory(userScripts, ExtractUserWrapShTask::outputDir)

		// Fails when the variant is built, not when it is configured, and before the task that
		// starts producing its wrap.sh.
		val splitsCheck =
			project.tasks.register(
				variant.generateTaskName("check", "CotgAbiSplits"),
				CheckAbiSplitsTask::class.java,
			) { task ->
				task.abiSplitsEnabled.set(abiSplits)
				task.result.set(outDir.map { it.file("abi-splits-checked") })
			}
		userScripts.configure { it.dependsOn(splitsCheck) }

		val check =
			project.tasks.register(
				variant.generateTaskName("check", "CotgExtractNativeLibs"),
				CheckExtractNativeLibsTask::class.java,
			) { task ->
				task.mergedManifest.set(variant.artifacts.get(SingleArtifact.MERGED_MANIFEST))
				task.result.set(outDir.map { it.file("extract-native-libs-checked") })
			}

		project.tasks.configureEach { task ->
			when (task.name) {
				// Before AGP's own check in the package task, whose message names no experiment.
				packageTask -> {
					task.dependsOn(check)
				}

				mergeJavaRes -> {
					val mergedNativeLibs =
						project.tasks.named(mergeNativeLibs, MergeNativeLibsTask::class.java).flatMap { it.outputDir }
					task.inputs
						.files(mergedNativeLibs)
						.withPropertyName("cotgMergedNativeLibs")
						.withPathSensitivity(PathSensitivity.RELATIVE)
					task.inputs.property("cotgAllowedAbis", allowedAbis.sorted())
					task.inputs.property("cotgWrapSh", template)
					task.doLast(PlaceWrapShAction(mergedNativeLibs, allowedAbis, template))
				}
			}
		}
	}

	/** The variant's `ndk.abiFilters`: the union of defaultConfig, its flavors and its build type, as AGP merges them. */
	private class AbiFilters {
		private var defaults = emptySet<String>()
		private val byDimensionValue = mutableMapOf<String, Set<String>>()
		private val byBuildType = mutableMapOf<String, Set<String>>()

		fun read(
			ext: ApplicationExtension,
			defaultConfig: VariantDimension,
		) {
			defaults = defaultConfig.ndk.abiFilters.toSet()
			ext.productFlavors.forEach { byDimensionValue[it.name] = it.ndk.abiFilters.toSet() }
			ext.buildTypes.forEach { byBuildType[it.name] = it.ndk.abiFilters.toSet() }
		}

		fun forVariant(variant: ApplicationVariant): Set<String> {
			val filters = defaults.toMutableSet()
			variant.productFlavors.forEach { (_, flavor) -> filters += byDimensionValue[flavor].orEmpty() }
			filters += byBuildType[variant.buildType].orEmpty()
			return filters.ifEmpty { ALL_ABIS.toSet() }
		}
	}
}

/**
 * Copies the project's `lib/<abi>/wrap.sh` Java resources into a jniLibs directory as
 * `<abi>/libcotg_user_wrap.so`, for the ABIs the variant allows. A wrap.sh from a library is not
 * seen (disclosed limit).
 */
abstract class ExtractUserWrapShTask : DefaultTask() {
	@get:InputFiles
	@get:PathSensitive(PathSensitivity.RELATIVE)
	abstract val javaResources: ConfigurableFileCollection

	@get:Input
	abstract val allowedAbis: SetProperty<String>

	@get:OutputDirectory
	abstract val outputDir: DirectoryProperty

	@TaskAction
	fun extract() {
		val out = outputDir.get().asFile
		out.deleteRecursively()
		out.mkdirs()
		val allowed = allowedAbis.get()
		javaResources.files
			.filter { it.isDirectory }
			.forEach { root ->
				root.resolve("lib").listFiles().orEmpty().forEach { abiDir ->
					val script = abiDir.resolve("wrap.sh")
					if (abiDir.name in allowed && script.isFile) {
						val target = out.resolve("${abiDir.name}/${WrapShPlugin.USER_WRAP_SO}")
						target.parentFile.mkdirs()
						script.copyTo(target, overwrite = true)
					}
				}
			}
	}
}

/** Fails a Debug build of a module with ABI splits, whose wrap.sh would reach every split APK. */
abstract class CheckAbiSplitsTask : DefaultTask() {
	@get:Input
	abstract val abiSplitsEnabled: Property<Boolean>

	@get:OutputFile
	abstract val result: RegularFileProperty

	@TaskAction
	fun check() {
		if (abiSplitsEnabled.get()) {
			throw GradleException(WrapShPlugin.ABI_SPLITS_MESSAGE)
		}
		result.get().asFile.writeText("ok\n")
	}
}

/** Fails a Debug build whose merged manifest turns off native library extraction, which wrap.sh needs. */
abstract class CheckExtractNativeLibsTask : DefaultTask() {
	@get:InputFile
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val mergedManifest: RegularFileProperty

	@get:OutputFile
	abstract val result: RegularFileProperty

	@TaskAction
	fun check() {
		val factory =
			DocumentBuilderFactory.newInstance().apply {
				isNamespaceAware = true
				setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
				setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
				setFeature("http://xml.org/sax/features/external-general-entities", false)
				setFeature("http://xml.org/sax/features/external-parameter-entities", false)
				setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
			}
		val document = factory.newDocumentBuilder().parse(mergedManifest.get().asFile)
		val application = document.getElementsByTagName("application").item(0) as? Element
		val extract = application?.getAttributeNS("http://schemas.android.com/apk/res/android", "extractNativeLibs")
		if (extract?.trim() == "false") {
			throw GradleException(WrapShPlugin.EXTRACT_NATIVE_LIBS_MESSAGE)
		}
		result.get().asFile.writeText("ok\n")
	}
}

/**
 * The doLast on `merge<Variant>JavaResource`: replaces `lib/<abi>/wrap.sh` in its jar with ours for
 * every ABI that holds a native library (the project's renamed wrap.sh counts), or for every
 * allowed ABI when none does. A class, not a lambda, so the configuration cache can store it.
 */
internal class PlaceWrapShAction(
	private val mergedNativeLibs: Provider<Directory>,
	private val allowedAbis: Set<String>,
	private val template: String,
) : Action<Task> {
	override fun execute(task: Task) {
		val jar = (task as MergeJavaResourceTask).outputFile.get().asFile
		val abis = chooseAbis(mergedNativeLibs.get().asFile.resolve("lib"), allowedAbis)
		rewriteJar(jar, abis, template.toByteArray())
		task.logger.info("Added CoGo's wrap.sh for {} to {}", abis.sorted(), jar)
	}

	companion object {
		/** 1980-02-01, the time AGP gives the entries it writes, so the jar does not change between builds. */
		private const val ENTRY_TIME = 315_532_800_000L

		internal fun chooseAbis(
			nativeLibsRoot: File,
			allowed: Set<String>,
		): Set<String> {
			val withLibs =
				nativeLibsRoot
					.listFiles()
					.orEmpty()
					.filter { dir -> dir.listFiles().orEmpty().any { it.isFile && it.name.endsWith(".so") } }
					.map { it.name }
					.toSet()
			return (withLibs intersect allowed).ifEmpty { allowed }
		}

		internal fun rewriteJar(
			jar: File,
			abis: Set<String>,
			script: ByteArray,
		) {
			val ours = abis.map { "lib/$it/wrap.sh" }.toSet()
			val temp = File(jar.parentFile, "${jar.name}.cotg-tmp")
			ZipOutputStream(temp.outputStream()).use { out ->
				if (jar.isFile) {
					ZipFile(jar).use { zip ->
						for (entry in zip.entries()) {
							if (entry.name in ours) {
								continue
							}
							out.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
							if (!entry.isDirectory) {
								zip.getInputStream(entry).use { it.copyTo(out) }
							}
							out.closeEntry()
						}
					}
				}
				for (name in ours.sorted()) {
					out.putNextEntry(ZipEntry(name).apply { time = ENTRY_TIME })
					out.write(script)
					out.closeEntry()
				}
			}
			if ((jar.exists() && !jar.delete()) || !temp.renameTo(jar)) {
				throw GradleException("Could not replace '$jar' with the one that holds CoGo's wrap.sh")
			}
		}
	}
}
