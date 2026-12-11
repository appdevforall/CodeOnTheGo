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

package org.appdevforall.codeonthego.projects.api

import com.google.protobuf.MessageLite
import org.appdevforall.codeonthego.project.GradleModels
import org.appdevforall.codeonthego.project.JavaModels
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.projects.models.ArtifactScope
import org.appdevforall.codeonthego.projects.models.buildDir
import org.appdevforall.codeonthego.projects.models.directory
import org.appdevforall.codeonthego.projects.models.jarFile
import java.io.File

/**
 * A [GradleProject] model implementation for Java library modules which is exposed to other modules and
 * provides additional helper methods.
 * @author Akash Yadav
 */
class JavaModule(
	delegate: GradleModels.GradleProject,
) : ModuleProject(delegate),
	JavaModels.JavaProjectOrBuilder by delegate.javaProject {
	companion object {
		const val SCOPE_COMPILE = "COMPILE"
		const val SCOPE_RUNTIME = "RUNTIME"
		const val SCOPE_TEST = "TEST"
	}

	init {
		check(delegate.hasJavaProject()) {
			"Project '${delegate.path}' is not a Java project"
		}
	}

	/**
	 * Returns this module's built JAR under `build/libs`, or a non-existent sentinel file when it
	 * has not been built.
	 *
	 * Resolved on every call, since a build can create the JAR after the first lookup. Stats the
	 * filesystem, so never call it on the main thread.
	 */
	fun getClassesJar(): File {
		val libs = File(delegate.buildDir, "libs")
		val named = File(libs, "${delegate.name}.jar")
		if (named.exists()) {
			return named
		}

		return libs
			.listFiles()
			?.firstOrNull { delegate.name?.let(it.name::startsWith) ?: false }
			?: File("module-jar-does-not-exist.jar")
	}

	override fun isInitialized(): Boolean = super.isInitialized()

	override fun getDefaultInstanceForType(): MessageLite? = super.getDefaultInstanceForType()

	override fun getClassPaths(): Set<File> = getModuleClasspaths()

	override fun getArtifactScopes(): List<ArtifactScope> = listOf(ArtifactScope.Main, ArtifactScope.UNIT_TEST)

	override fun getSourceDirectories(scope: ArtifactScope): Set<File> =
		when (scope) {
			ArtifactScope.Main -> mainSourceDirectories()
			ArtifactScope.UNIT_TEST -> contentRootList.flatMap { root -> root.testDirectoryList.map { it.directory } }.toSet()
			else -> emptySet()
		}

	private fun mainSourceDirectories(): Set<File> {
		val sources = mutableSetOf<File>()
		contentRootList.forEach { contentRoot ->
			sources.addAll(
				contentRoot.sourceDirectoryList.map { sourceDirectory ->
					sourceDirectory.directory
				},
			)
		}
		return sources
	}

	override fun getCompileSourceDirectories(): Set<File> {
		val dirs = getSourceDirectories().toMutableSet()
		getCompileModuleProjects().forEach { dirs.addAll(it.getSourceDirectories()) }
		return dirs
	}

	// getDependencyClassPaths does not filter by scope, so test dependencies are already on the
	// compile classpath.
	override fun getCompileClasspaths(
		scope: ArtifactScope,
		excludeSourceGeneratedClassPath: Boolean,
	): Set<File> =
		when (scope) {
			ArtifactScope.Main, ArtifactScope.UNIT_TEST -> getCompileClasspaths(excludeSourceGeneratedClassPath)
			else -> emptySet()
		}

	// Unit tests see main's module dependencies plus the TEST-scoped ones (testImplementation).
	override fun getCompileModuleProjects(scope: ArtifactScope): List<ModuleProject> {
		if (scope == ArtifactScope.Main) {
			return getCompileModuleProjects()
		}
		if (scope != ArtifactScope.UNIT_TEST) {
			return emptyList()
		}
		val root = IProjectManager.getInstance().workspace ?: return emptyList()
		val testOnly =
			dependencyList
				.filter { it.hasModule() && it.scope == SCOPE_TEST }
				.mapNotNull { root.findByPath(it.module.projectPath) as? ModuleProject }
				.filter { it.path != path }
		return (getCompileModuleProjects() + testOnly).distinctBy { it.path }
	}

	override fun getModuleClasspaths(): Set<File> = mutableSetOf(getClassesJar())

	override fun getCompileClasspaths(
		excludeSourceGeneratedClassPath: Boolean,
		visited: MutableSet<String>,
	): Set<File> {
		// Guard against cyclic project-dependency graphs: contribute each module's classpaths once.
		if (!visited.add(path)) {
			return emptySet()
		}

		val classpaths =
			if (excludeSourceGeneratedClassPath) mutableSetOf() else getModuleClasspaths().toMutableSet()

		getCompileModuleProjects().forEach {
			classpaths.addAll(
				it.getCompileClasspaths(excludeSourceGeneratedClassPath, visited),
			)
		}

		classpaths.addAll(getDependencyClassPaths())
		return classpaths
	}

	override fun getIntermediateClasspaths(): Set<File> {
		val result = mutableSetOf<File>()
		val buildDirectory = delegate.buildDir

		val kotlinClasses = File(buildDirectory, "tmp/kotlin-classes/main")
		if (kotlinClasses.exists()) {
			result.add(kotlinClasses)
		}

		val javaClasses = File(buildDirectory, "classes/java/main")
		if (javaClasses.exists()) {
			result.add(javaClasses)
		}

		return result
	}

	override fun getRuntimeDexFiles(): Set<File> = emptySet()

	override fun getCompileModuleProjects(
		visited: MutableSet<String>,
		recursionPath: ArrayDeque<String>,
	): List<ModuleProject> {
		val root = IProjectManager.getInstance().workspace ?: return emptyList()

		// True cycle guard (defensive: this override is non-recursive — it returns only direct
		// compile-scope module dependencies — so it cannot itself extend the recursion path, but the
		// check keeps behavior consistent with AndroidModule if that ever changes).
		if (recursionPath.contains(path)) {
			reportDependencyCycle(recursionPath, path)
			return emptyList()
		}

		// Already fully expanded elsewhere (a diamond / shared dependency, not a cycle): dedup.
		if (!visited.add(path)) {
			return emptyList()
		}

		return this.dependencyList
			.filter { it.hasModule() && it.scope == SCOPE_COMPILE }
			.mapNotNull { root.findByPath(it.module.projectPath) }
			.filterIsInstance<ModuleProject>()
	}

	override fun hasExternalDependency(
		group: String,
		name: String,
	): Boolean =
		this.dependencyList.any { dependency ->
			dependency.hasExternalLibrary() &&
				dependency.externalLibrary.libraryInfo?.let { artifact ->
					artifact.group == group && artifact.name == name
				} ?: false
		}

	fun getDependencyClassPaths(): Set<File> =
		this.dependencyList
			.mapNotNull { dependency ->
				dependency.jarFile.takeIf { it.exists() }
			}.toHashSet()
}
