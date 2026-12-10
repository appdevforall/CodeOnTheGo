package org.appdevforall.codeonthego.editor.language.treesitter

import android.content.Context
import android.content.res.AssetManager
import org.appdevforall.codeonthego.editor.language.newline.TSBracketsHandler
import org.appdevforall.codeonthego.editor.language.newline.TSCStyleBracketsHandler
import org.appdevforall.codeonthego.editor.schemes.LanguageSpecProvider
import org.appdevforall.codeonthego.editor.schemes.LocalCaptureSpecProvider.newLocalCaptureSpec
import org.appdevforall.codeonthego.lsp.api.ILanguageServer
import org.appdevforall.codeonthego.lsp.api.ILanguageServerRegistry
import com.itsaky.androidide.treesitter.TSLanguage
import com.itsaky.androidide.treesitter.TSLanguageCache
import io.github.rosemoe.sora.util.MyCharacter
import java.io.File
import java.util.IdentityHashMap

class PluginTreeSitterLanguage(
	langType: String,
	languageSpec: TreeSitterLanguageSpec,
	private val grammar: TSLanguage,
	private val languageServerId: String?,
) : TreeSitterLanguage(langType, languageSpec) {
	private var destroyed = false

	override val languageServer: ILanguageServer?
		get() = languageServerId?.let { ILanguageServerRegistry.default.getServer(it) }

	override fun checkIsCompletionChar(c: Char): Boolean = MyCharacter.isJavaIdentifierPart(c) || c == '.'

	override fun createNewlineHandlers(): Array<TSBracketsHandler> = arrayOf(TSCStyleBracketsHandler(this))

	override fun destroy() {
		if (destroyed) return
		destroyed = true
		super.destroy()
		PluginGrammars.release(grammar)
	}

	class Factory(
		private val langType: String,
		private val grammarLibrary: File,
		private val grammarName: String,
		private val queriesAssets: AssetManager,
		private val queriesDir: String,
		private val languageServerId: String?,
	) : TreeSitterLanguage.Factory<PluginTreeSitterLanguage> {
		override fun create(context: Context): PluginTreeSitterLanguage {
			val grammar = PluginGrammars.acquire(grammarLibrary, grammarName)
			val spec =
				try {
					LanguageSpecProvider.getLanguageSpec(
						queriesAssets,
						queriesDir,
						grammar,
						newLocalCaptureSpec(langType),
					)
				} catch (e: IllegalArgumentException) {
					PluginGrammars.release(grammar)
					throw GrammarLoadException("Invalid tree-sitter queries for $grammarName in $queriesDir", e)
				}
			return PluginTreeSitterLanguage(langType, spec, grammar, languageServerId)
		}
	}

	class GrammarLoadException(
		message: String,
		cause: Throwable? = null,
	) : RuntimeException(message, cause)
}

object PluginGrammars {
	private val users = IdentityHashMap<TSLanguage, Int>()
	private val libraries = IdentityHashMap<TSLanguage, String>()
	private val retired = mutableSetOf<String>()

	// The IDE's own grammars share TSLanguageCache with plugin grammars, keyed by name. A plugin
	// grammar loaded first under one of these names would serve the IDE's editors, and retiring
	// the plugin would close it under them, so these names are refused whatever the load order.
	internal val HOST_GRAMMAR_NAMES = setOf("java", "javascript", "json", "kotlin", "log", "xml")

	@Synchronized
	fun acquire(
		library: File,
		name: String,
	): TSLanguage {
		if (name in HOST_GRAMMAR_NAMES) {
			throw PluginTreeSitterLanguage.GrammarLoadException(
				"tree_sitter_$name is the IDE's own grammar; a plugin grammar cannot reuse its name",
			)
		}
		val path = library.absolutePath
		TSLanguageCache.get(name)?.let { cached -> evictUnlessReusable(cached, name, path) }
		val grammar =
			try {
				TSLanguage.loadLanguage(path, name)
			} catch (e: IllegalArgumentException) {
				throw PluginTreeSitterLanguage.GrammarLoadException("Invalid tree-sitter grammar name '$name'", e)
			} ?: throw PluginTreeSitterLanguage.GrammarLoadException("Unable to load tree_sitter_$name from $path")
		libraries[grammar] = path
		users[grammar] = (users[grammar] ?: 0) + 1
		return grammar
	}

	private fun evictUnlessReusable(
		cached: TSLanguage,
		name: String,
		path: String,
	) {
		val owner =
			libraries[cached]
				?: throw PluginTreeSitterLanguage.GrammarLoadException(
					"tree_sitter_$name is already loaded by the IDE; a plugin grammar cannot reuse its name",
				)
		if (owner == path && name !in retired) return
		if (users.containsKey(cached)) {
			throw PluginTreeSitterLanguage.GrammarLoadException(
				"tree_sitter_$name from $owner is still open in an editor; $path cannot be loaded until it is closed",
			)
		}
		closeGrammar(cached)
	}

	@Synchronized
	fun release(grammar: TSLanguage) {
		val remaining = (users[grammar] ?: return) - 1
		if (remaining > 0) {
			users[grammar] = remaining
			return
		}
		users.remove(grammar)
		if (grammar.name in retired) closeGrammar(grammar)
	}

	@Synchronized
	fun retire(name: String) {
		if (users.keys.any { it.name == name }) {
			retired += name
			return
		}
		TSLanguageCache.get(name)?.takeIf { it in libraries }?.let(::closeGrammar)
	}

	private fun closeGrammar(grammar: TSLanguage) {
		retired.remove(grammar.name)
		libraries.remove(grammar)
		grammar.close()
	}
}
