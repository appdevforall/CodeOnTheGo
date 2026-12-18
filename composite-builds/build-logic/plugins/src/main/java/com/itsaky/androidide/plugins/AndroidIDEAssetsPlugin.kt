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

package com.itsaky.androidide.plugins

import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.android.build.api.variant.Variant
import com.itsaky.androidide.build.config.BuildConfig
import com.itsaky.androidide.build.config.downloadVersion
import com.itsaky.androidide.plugins.conf.hasBundledAssets
import com.itsaky.androidide.plugins.tasks.AddBrotliFileToAssetsTask
import com.itsaky.androidide.plugins.tasks.AddFileToAssetsTask
import com.itsaky.androidide.plugins.tasks.CompressPrebuiltJvmSymbolsTask
import com.itsaky.androidide.plugins.tasks.GenerateInitScriptTask
import com.itsaky.androidide.plugins.tasks.GradleWrapperGeneratorTask
import com.itsaky.androidide.plugins.util.capitalized
import org.adfa.constants.GRADLE_DISTRIBUTION_VERSION
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.wrapper.Wrapper
import org.gradle.kotlin.dsl.register

/**
 * Handles asset copying and generation.
 *
 * @author Akash Yadav
 */
class AndroidIDEAssetsPlugin : Plugin<Project> {
	override fun apply(target: Project) {
		target.run {
			val wrapperFilesDirectory = layout.buildDirectory.dir("intermediates/gradle-wrapper")
			val wrapperFilesTaskProvider =
				tasks.register("generateGradleWrapperFiles", Wrapper::class.java) {
					val directory = wrapperFilesDirectory.get().asFile
					setScriptFile(directory.resolve("gradlew"))
					setJarFile(directory.resolve("gradle/wrapper/gradle-wrapper.jar"))
					gradleVersion = GRADLE_DISTRIBUTION_VERSION
					distributionType = Wrapper.DistributionType.BIN
					networkTimeout.set(10_000)
					validateDistributionUrl.set(false)
				}

			val wrapperGeneratorTaskProvider =
				tasks.register(
					"generateGradleWrapper",
					GradleWrapperGeneratorTask::class.java,
				) {
					wrapperDirectory.fileProvider(wrapperFilesTaskProvider.map { it.scriptFile.parentFile })
				}

			val androidComponentsExtension =
				extensions.getByType(ApplicationAndroidComponentsExtension::class.java)

			// ADFA-7441: the library symbols the app ships prebuilt, the same for every variant.
			evaluationDependsOn(":lsp:jvm-symbol-index")
			val prebuiltJvmSymbols =
				tasks.register("compressPrebuiltJvmSymbols", CompressPrebuiltJvmSymbolsTask::class.java) {
					val generator = ":lsp:jvm-symbol-index:generatePrebuiltJvmSymbols"
					dependsOn(generator)
					val symbolIndexBuild = rootProject.project(":lsp:jvm-symbol-index").layout.buildDirectory
					inputDirectory.set(symbolIndexBuild.dir("prebuilt-jvm-symbols/generated"))
					jarList.set(symbolIndexBuild.file("prebuilt-jvm-symbols/jars/jars.txt"))
				}

			androidComponentsExtension.onVariants { variant ->
				val variantNameCapitalized = variant.name.capitalized()
				variant.sources.assets?.addGeneratedSourceDirectory(
					wrapperGeneratorTaskProvider,
					GradleWrapperGeneratorTask::outputDirectory,
				)

				variant.sources.assets?.addGeneratedSourceDirectory(
					prebuiltJvmSymbols,
					CompressPrebuiltJvmSymbolsTask::outputDirectory,
				)

				// Add android-init.gradle to assets
				registerInitScriptGeneratorTask(variant, variantNameCapitalized)

				// Add tooling-api-aal.jar
				registerToolingApiJarCopierTask(variant, variantNameCapitalized)

				// Add cogo-plugin.jar
				registerCoGoPluginApiJarCopierTask(variant, variantNameCapitalized)

				// Add logsender.aar
				registerLogSenderAarCopierTask(variant, variantNameCapitalized)

				// Add target-runtime.aar (ADFA-7720)
				registerTargetRuntimeAarCopierTask(variant, variantNameCapitalized)

				// Plugin zips are skipped for split-assets variants (see registerAppZipCopierTask).
				registerAppZipCopierTask(
					variant = variant,
					variantName = variantNameCapitalized,
					taskSuffix = "PluginArtifacts",
					projectTask = "createPluginArtifactsZip",
					zipName = "plugin-artifacts.zip",
				)
				registerAppZipCopierTask(
					variant = variant,
					variantName = variantNameCapitalized,
					taskSuffix = "PluginMavenRepo",
					projectTask = "createPluginMavenRepoZip",
					zipName = "plugin-maven-repo.zip",
				)
			}
		}
	}

	/**
	 * Copies a zip built by an `:app` task into the APK assets as Brotli.
	 *
	 * Split-assets variants (debug, profileable) read the plugin zips from the split-assets zip
	 * (SplitAssetsInstaller), built by `:app:assembleAssets`. Copying them into the APK would only pull
	 * the plugin-api release pipeline into every debug build (ADFA-7419), so they are skipped here.
	 */
	private fun Project.registerAppZipCopierTask(
		variant: Variant,
		variantName: String,
		taskSuffix: String,
		projectTask: String,
		zipName: String,
	) {
		if (!hasBundledAssets(variant)) return

		val inputFile: (Project) -> Provider<RegularFile> =
			{ _ -> rootProject.providers.provider { rootProject.layout.projectDirectory.file("assets/$zipName") } }

		addProjectArtifactToAssets<AddBrotliFileToAssetsTask>(
			variant = variant,
			taskName = "copy$variantName$taskSuffix",
			projectPath = ":app",
			projectTask = projectTask,
			onGetInputFile = inputFile,
		)
	}

	private fun Project.registerInitScriptGeneratorTask(
		variant: Variant,
		variantName: String,
	) {
		val generateInitScript =
			tasks.register(
				"generate${variantName}InitScript",
				GenerateInitScriptTask::class.java,
			) {
				mavenGroupId.set(BuildConfig.PACKAGE_NAME)
				downloadVersion.set(this@registerInitScriptGeneratorTask.downloadVersion)
			}

		variant.sources.assets?.addGeneratedSourceDirectory(
			generateInitScript,
			GenerateInitScriptTask::outputDir,
		)
	}

	private fun Project.registerToolingApiJarCopierTask(
		variant: Variant,
		variantName: String,
	) {
		val taskName = "copy${variantName}ToolingApiJar"
		val projectPath = ":subprojects:tooling-api-impl"
		val projectTask = "copyJar"
		val inputFile: (Project) -> Provider<RegularFile> =
			{ project -> project.layout.buildDirectory.file("libs/tooling-api-all.jar") }

		if (hasBundledAssets(variant)) {
			addProjectArtifactToAssets<AddBrotliFileToAssetsTask>(
				variant = variant,
				taskName = taskName,
				projectPath = projectPath,
				projectTask = projectTask,
				onGetInputFile = inputFile,
			)
		} else {
			addProjectArtifactToAssets<AddFileToAssetsTask>(
				variant = variant,
				taskName = taskName,
				projectPath = projectPath,
				projectTask = projectTask,
				onGetInputFile = inputFile,
			)
		}
	}

	private fun Project.registerCoGoPluginApiJarCopierTask(
		variant: Variant,
		variantName: String,
	) {
		evaluationDependsOn(":gradle-plugin")
		addProjectArtifactToAssets<AddFileToAssetsTask>(
			variant = variant,
			taskName = "copy${variantName}CogoPluginJar",
			projectPath = ":gradle-plugin",
			projectTask = "jar",
		) { project ->
			project.tasks.named("jar", Jar::class.java).flatMap { it.archiveFile }
		}
	}

	private fun Project.registerLogSenderAarCopierTask(
		variant: Variant,
		variantName: String,
	) {
		val flavorName = variant.flavorName!!
		addProjectArtifactToAssets<AddFileToAssetsTask>(
			variant = variant,
			taskName = "copy${variantName}LogSenderAar",
			projectPath = ":logsender",
			projectTask = "assemble${flavorName.capitalized()}Release",
		) { project ->
			project.layout.buildDirectory.file("outputs/aar/logsender-$flavorName-release.aar")
		}
	}

	/**
	 * The control-channel runtime, extracted by ToolsManager and injected into apps by
	 * TargetRuntimePlugin. Pure Java, so both flavors' AARs are identical and the asset name is
	 * flavor-agnostic, like quickbuild-runtime.aar. :app does not depend on the module (its
	 * manifest must not merge into CoGo), hence the evaluationDependsOn.
	 */
	private fun Project.registerTargetRuntimeAarCopierTask(
		variant: Variant,
		variantName: String,
	) {
		evaluationDependsOn(":subprojects:target-runtime")
		val flavorName = variant.flavorName!!
		val copyArtifactTask =
			tasks.register<AddFileToAssetsTask>("copy${variantName}TargetRuntimeAar") {
				val runtimeProject = project.rootProject.project(":subprojects:target-runtime")
				dependsOn(runtimeProject.tasks.named("assemble${flavorName.capitalized()}Release"))
				inputFile.set(runtimeProject.layout.buildDirectory.file("outputs/aar/target-runtime-$flavorName-release.aar"))
				baseAssetsPath.set("data/common")
				fileName.set("target-runtime.aar")
			}

		variant.sources.assets?.addGeneratedSourceDirectory(
			copyArtifactTask,
			AddFileToAssetsTask::outputDirectory,
		)
	}

	private inline fun <reified T : AddFileToAssetsTask> Project.addProjectArtifactToAssets(
		variant: Variant,
		taskName: String,
		projectPath: String,
		projectTask: String,
		baseAssetsPath: String = "data/common",
		crossinline onGetInputFile: (Project) -> Provider<RegularFile>,
	) {
		val copyArtifactTask =
			tasks.register<T>(taskName) {
				val project =
					project.rootProject.findProject(projectPath)
						?: throw GradleException("Project with path '$projectPath' not found")

				val task = project.tasks.getByName(projectTask)
				dependsOn(task)

				val inputFile = onGetInputFile(project)
				this.inputFile.set(inputFile)
				this.baseAssetsPath.set(baseAssetsPath)
			}

		variant.sources.assets?.addGeneratedSourceDirectory(
			copyArtifactTask,
			AddFileToAssetsTask::outputDirectory,
		)
	}
}
