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

package org.appdevforall.codeonthego.lsp.java.parser.ts

import com.itsaky.androidide.treesitter.TSParser
import com.itsaky.androidide.treesitter.TSTree
import com.itsaky.androidide.treesitter.java.TSLanguageJava
import jdkx.tools.JavaFileObject
import org.appdevforall.codeonthego.eventbus.events.file.FileDeletionEvent
import org.appdevforall.codeonthego.eventbus.events.file.FileRenameEvent
import org.appdevforall.codeonthego.lsp.java.parser.IJavaParser
import org.appdevforall.codeonthego.utils.StopWatch
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.slf4j.LoggerFactory

/**
 * Whether [TSJavaParser] has finished initializing. It is outside the object so that closing the
 * session can ask without creating a parser just to close it.
 */
@Volatile
internal var isTSJavaParserInUse = false
	private set

/**
 * [IJavaParser] which uses tree sitter to parse source files.
 *
 * @author Akash Yadav
 */
object TSJavaParser : IJavaParser<TSParseResult> {
	// Also the lock for the native parser and the cached trees: each module's compiler can parse on
	// its own thread, and closing or evicting one of these while it is in use can crash the app.
	private val cache = TSParseCache(15) // cache 15 results at max
	private var isClosed = false
	private val parser = TSParser.create().also { it.language = TSLanguageJava.getInstance() }

	private val log = LoggerFactory.getLogger(TSJavaParser::class.java)

	init {
		EventBus.getDefault().register(this)
		isTSJavaParserInUse = true
	}

	@Subscribe(threadMode = ThreadMode.ASYNC)
	fun onFileDeleted(event: FileDeletionEvent) {
		synchronized(this.cache) {
			this.cache.remove(
				event.file
					.toPath()
					.toAbsolutePath()
					.toUri(),
			)
		}
	}

	@Subscribe(threadMode = ThreadMode.ASYNC)
	fun onFileRenamed(event: FileRenameEvent) {
		synchronized(this.cache) {
			val existing =
				this.cache.remove(
					event.file
						.toPath()
						.toAbsolutePath()
						.toUri(),
				)
			if (existing != null) {
				this.cache.put(
					event.newFile
						.toPath()
						.toAbsolutePath()
						.toUri(),
					existing,
				)
			}
		}
	}

	/** Parses [file] and runs [action] on its tree, which stays open until [action] returns. */
	fun <T> withTree(
		file: JavaFileObject,
		action: (TSTree) -> T,
	): T = synchronized(this.cache) { action(parse(file).tree) }

	override fun parse(file: JavaFileObject): TSParseResult {
		check(file.kind == JavaFileObject.Kind.SOURCE) { "File must a source file object" }

		synchronized(this.cache) {
			check(!isClosed) { "${javaClass.simpleName} instance has been closed" }

			val cached = this.cache[file.toUri()]
			if (cached != null) {
				if (cached.fileModified == file.lastModified) {
					// cache hit and cache modified == file modified
					log.info("Using cached parse tree")
					return cached
				}
				// cache hit, but cache modified != file modified
				// need to reparse
			}

			parser.reset()
			val watch = StopWatch("[TreeSitter] Parsing")
			val content = file.getCharContent(false).toString()
			val parseTree = parser.parseString(content)
			watch.log()

			val result = TSParseResult(file, parseTree)
			this.cache.put(result.uri, result)
			return result
		}
	}

	override fun close() {
		synchronized(this.cache) {
			if (isClosed) return
			isClosed = true
			EventBus.getDefault().unregister(this)
			// It also caches each subscriber's class, and with this one its session's class loader.
			EventBus.clearCaches()
			this.cache.evictAll()
			parser.close()
		}
	}
}
