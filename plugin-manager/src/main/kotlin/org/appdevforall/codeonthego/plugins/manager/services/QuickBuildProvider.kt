package org.appdevforall.codeonthego.plugins.manager.services

import org.appdevforall.codeonthego.plugins.services.QuickBuildAvailability
import org.appdevforall.codeonthego.plugins.services.QuickBuildResult
import org.appdevforall.codeonthego.plugins.services.QuickBuildState
import java.util.concurrent.CompletableFuture

/**
 * The app module's Quick Build, behind [IdeBuildServiceImpl]'s Quick Build methods. Quick Build
 * lives in the app (its session manager, the toolbar tap, the replace-app dialog), which this
 * module cannot depend on.
 */
interface QuickBuildProvider {
	/** Backs [org.appdevforall.codeonthego.plugins.services.IdeBuildService.getQuickBuildAvailability]. */
	fun availability(): QuickBuildAvailability

	/** Backs [org.appdevforall.codeonthego.plugins.services.IdeBuildService.startQuickBuild]. */
	fun start(): CompletableFuture<QuickBuildResult>

	/** Asks a running Quick Build to stop; false when none is running. */
	fun cancel(): Boolean

	/** Backs [org.appdevforall.codeonthego.plugins.services.IdeBuildService.getQuickBuildStatus]. */
	fun status(): QuickBuildState
}
