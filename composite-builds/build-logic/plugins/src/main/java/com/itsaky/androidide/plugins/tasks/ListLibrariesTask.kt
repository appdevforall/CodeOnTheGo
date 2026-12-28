package com.itsaky.androidide.plugins.tasks

import org.gradle.api.DefaultTask
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction

/**
 * Writes the libraries and projects of a resolved classpath to [libraries], one per line and without
 * versions. Each project lists its own classpath: Gradle does not let one project resolve another's.
 */
@CacheableTask
abstract class ListLibrariesTask : DefaultTask() {
	/** The root of the classpath, from `configuration.incoming.resolutionResult.rootComponent`. */
	@get:Input
	abstract val root: Property<ResolvedComponentResult>

	@get:OutputFile
	abstract val libraries: RegularFileProperty

	@TaskAction
	fun list() {
		val start = root.get()
		val seen = mutableSetOf(start)
		val open = ArrayDeque(listOf(start))
		while (open.isNotEmpty()) {
			open
				.removeFirst()
				.dependencies
				.filterIsInstance<ResolvedDependencyResult>()
				.map { it.selected }
				.filterTo(open) { seen.add(it) }
		}
		val names =
			(seen - start).map {
				when (val id = it.id) {
					is ModuleComponentIdentifier -> "${id.group}:${id.module}"
					is ProjectComponentIdentifier -> id.buildTreePath
					else -> id.displayName
				}
			}
		libraries.get().asFile.writeText(names.distinct().sorted().joinToString("\n", postfix = "\n"))
	}
}
