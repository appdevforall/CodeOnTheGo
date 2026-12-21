package org.appdevforall.codeonthego.lsp.kotlin.payload

import org.appdevforall.codeonthego.indexing.service.IndexingServiceManager
import org.appdevforall.codeonthego.lsp.kotlin.KotlinBackend
import org.appdevforall.codeonthego.lsp.kotlin.KotlinPayload
import org.appdevforall.codeonthego.lsp.kotlin.actions.ImportCandidates
import org.appdevforall.codeonthego.lsp.kotlin.compiler.KotlinModuleLayout
import org.appdevforall.codeonthego.lsp.kotlin.utils.NullSafetyVariant
import org.appdevforall.codeonthego.lsp.models.CodeFormatResult
import org.appdevforall.codeonthego.projects.api.Workspace
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.reflect.KClass

/** Why the Kotlin compiler is not available in this process. */
sealed interface KotlinPayloadProblem {
	/** Neither a pushed stable part nor an assets zip entry for it. */
	data object Missing : KotlinPayloadProblem

	/** The assets zip holds a stable part, but for another compiler. */
	data class Mismatch(
		val foundName: String,
	) : KotlinPayloadProblem

	/** I/O, zip, CRC or size failure while copying; usually a zip still being pushed. */
	data class CopyFailed(
		val cause: Throwable,
	) : KotlinPayloadProblem

	/** Anything after a class loader was built for the files. Final for the process. */
	data class LoadFailed(
		val cause: Throwable,
	) : KotlinPayloadProblem
}

/** Thrown by [KotlinPayloadFiles.install]. */
class KotlinPayloadProblemException(
	val problem: KotlinPayloadProblem,
) : Exception(problem.toString(), (problem as? KotlinPayloadProblem.CopyFailed)?.cause)

/** Thrown by [LoadedKotlinPayload.createBackend]; CompilerSession's worker catches it. */
class KotlinPayloadUnavailableException(
	val problem: KotlinPayloadProblem,
) : IllegalStateException("Kotlin compiler unavailable: $problem")

/**
 * The [KotlinPayload] of a debug build: it installs and loads the real one on first use
 * (ADFA-7712, ADR 0020). Constructing it does no I/O.
 *
 * A file-stage problem (Missing, Mismatch, CopyFailed) is not remembered, so copying the zip and
 * reopening the project works without a restart. The load stage runs at most once per process:
 * its success or failure is remembered, and a failure never builds a second class loader.
 */
class LoadedKotlinPayload(
	private val install: () -> KotlinPayloadFiles.Installed,
	private val load: (KotlinPayloadFiles.Installed) -> Loaded,
	private val notify: (KotlinPayloadProblem) -> Unit,
	private val onLoadFailed: (KotlinPayloadFiles.Installed?, Throwable) -> Unit,
) : KotlinPayload {
	class Loaded(
		val payload: KotlinPayload,
		val pluginRoot: Path,
	)

	private val lock = Any()
	private var installed: KotlinPayloadFiles.Installed? = null
	private var loaded: Loaded? = null
	private var failure: KotlinPayloadProblem.LoadFailed? = null
	private val notified = mutableSetOf<KClass<out KotlinPayloadProblem>>()

	override fun createBackend(
		workspace: Workspace,
		layout: KotlinModuleLayout,
		manager: IndexingServiceManager,
		intellijPluginRoot: Path,
	): KotlinBackend {
		val payload = loaded()
		val delegate =
			try {
				// The loaded part's own root replaces the server's argument, which is the APK.
				payload.payload.createBackend(workspace, layout, manager, payload.pluginRoot)
			} catch (e: LinkageError) {
				onLinkage(e)
				throw KotlinPayloadUnavailableException(checkNotNull(synchronized(lock) { failure }))
			}
		return GuardedKotlinBackend(delegate, { synchronized(lock) { failure != null } }, ::onLinkage)
	}

	override fun format(content: CharSequence): CodeFormatResult =
		try {
			loaded().payload.format(content)
		} catch (e: KotlinPayloadUnavailableException) {
			CodeFormatResult(false, mutableListOf())
		} catch (e: LinkageError) {
			onLinkage(e)
			CodeFormatResult(false, mutableListOf())
		}

	// An env exists only once a backend was built, so these never load.
	override fun importCandidates(
		env: Any,
		file: Path,
		referenceName: String,
	): ImportCandidates {
		val payload = synchronized(lock) { loaded } ?: return ImportCandidates.Found(emptyMap())
		return try {
			payload.payload.importCandidates(env, file, referenceName)
		} catch (e: LinkageError) {
			onLinkage(e)
			ImportCandidates.Found(emptyMap())
		}
	}

	override fun nullSafetyVariants(
		env: Any,
		file: Path,
		startOffset: Int,
		endOffset: Int,
	): List<NullSafetyVariant> {
		val payload = synchronized(lock) { loaded } ?: return emptyList()
		return try {
			payload.payload.nullSafetyVariants(env, file, startOffset, endOffset)
		} catch (e: LinkageError) {
			onLinkage(e)
			emptyList()
		}
	}

	private fun loaded(): Loaded =
		synchronized(lock) {
			loaded?.let { return it }
			failure?.let { throw KotlinPayloadUnavailableException(it) }

			val start = System.nanoTime()
			val files =
				try {
					install()
				} catch (e: KotlinPayloadProblemException) {
					notifyOnce(e.problem)
					throw KotlinPayloadUnavailableException(e.problem)
				} catch (e: Exception) {
					val problem = KotlinPayloadProblem.CopyFailed(e)
					notifyOnce(problem)
					throw KotlinPayloadUnavailableException(problem)
				}
			installed = files

			try {
				load(files).also {
					loaded = it
					val ms = (System.nanoTime() - start) / 1_000_000
					logger.info("loaded in {} ms (copied: {})", ms, files.copied)
				}
			} catch (e: Throwable) {
				val problem = failLoad(e)
				throw KotlinPayloadUnavailableException(problem)
			}
		}

	/** A class from the loaded part failed to link: the load failed after all. */
	private fun onLinkage(e: LinkageError) {
		synchronized(lock) {
			if (failure != null) return
			loaded = null
			failLoad(e)
		}
	}

	private fun failLoad(e: Throwable): KotlinPayloadProblem.LoadFailed {
		val problem = KotlinPayloadProblem.LoadFailed(e)
		failure = problem
		logger.error("Kotlin compiler failed to load", e)
		onLoadFailed(installed, e)
		notifyOnce(problem)
		return problem
	}

	private fun notifyOnce(problem: KotlinPayloadProblem) {
		if (notified.add(problem::class)) notify(problem)
	}

	private companion object {
		private val logger = LoggerFactory.getLogger("KotlinPayload")
	}
}
