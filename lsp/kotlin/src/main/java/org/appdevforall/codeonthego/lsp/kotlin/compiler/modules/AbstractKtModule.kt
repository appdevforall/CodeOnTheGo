package org.appdevforall.codeonthego.lsp.kotlin.compiler.modules

import io.sentry.Sentry
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KaContentScopeProvider
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KaModuleBase
import org.jetbrains.kotlin.com.intellij.openapi.project.Project
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope

@OptIn(KaPlatformInterface::class)
internal abstract class AbstractKtModule(
	override val project: Project,
	override val directRegularDependencies: List<KtModule>,
) : KaModuleBase(),
	KtModule {
	private val searchScopeLock = Any()

	@Suppress("ktlint:standard:backing-property-naming")
	private var _baseSearchScope: GlobalSearchScope? = null

	@Suppress("ktlint:standard:backing-property-naming")
	private var _contentScope: GlobalSearchScope? = null

	private fun baseSearchScopeLocked(): GlobalSearchScope =
		_baseSearchScope ?: computeBaseContentScope().also {
			_baseSearchScope = it
			Sentry.addBreadcrumb("createBaseSearchScope(mod=$this, base=${it.hashCode()})")
		}

	/**
	 * Cached apart from the base scope: the refinement can throw after the base scope is cached, and the
	 * next call must then retry it. The two can't be assigned together, because the provider reads
	 * [baseContentScope] of this module, which has to find the base scope already cached.
	 */
	private fun contentScopeLocked(): GlobalSearchScope =
		_contentScope ?: KaContentScopeProvider.getInstance(project).getRefinedContentScope(this).also {
			_contentScope = it
			Sentry.addBreadcrumb("createContentScope(mod=$this, content=${it.hashCode()})")
		}

	/**
	 * Computes the base content scope for this module.
	 *
	 * The default is a snapshot of the currently resolvable [VirtualFile]s
	 * ([computeFiles]). Subclasses whose membership is better expressed by path
	 * (e.g. source modules, where files are created/deleted/refreshed while
	 * editing) should override this with a path-predicate scope so that scope
	 * membership stays consistent with the way the module is resolved in
	 * `ProjectStructureProvider.getModule`.
	 */
	protected open fun computeBaseContentScope(): GlobalSearchScope =
		GlobalSearchScope.filesScope(project, computeFiles(extended = true).toList())

	fun invalidateSearchScope() {
		synchronized(searchScopeLock) {
			Sentry.addBreadcrumb("invalidateSearchScope(mod=$this)")
			_baseSearchScope = null
			_contentScope = null
		}
	}

	override val baseContentScope: GlobalSearchScope
		get() = synchronized(searchScopeLock) { baseSearchScopeLocked() }

	override val contentScope: GlobalSearchScope
		get() = synchronized(searchScopeLock) { contentScopeLocked() }

	override val directDependsOnDependencies: List<KtModule>
		get() = emptyList()

	override val directFriendDependencies: List<KtModule>
		get() = emptyList()

	@OptIn(KaExperimentalApi::class)
	override val moduleDescription: String
		get() {
			val deps = directRegularDependencies.joinToString { it.id }
			return "module '$id' (ref=${hashCode()}, baseScope=${_baseSearchScope?.hashCode()}, " +
				"contentScope=${_contentScope?.hashCode()}, deps=$deps)"
		}

	override fun toString(): String = id
}
