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

package org.appdevforall.codeonthego.lsp.java

import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.lsp.api.ILanguageServerRegistry
import org.appdevforall.codeonthego.lsp.api.LSPTest
import org.appdevforall.codeonthego.lsp.java.compiler.JavaCompilerService
import org.appdevforall.codeonthego.lsp.java.compiler.JavaCompilerSessionFactoryImpl
import org.appdevforall.codeonthego.lsp.java.loader.JavaCompilerLoader
import org.appdevforall.codeonthego.projects.util.findAppModule
import org.junit.Before
import org.junit.Ignore

/** @author Akash Yadav */
@Ignore("Base singleton class")
object JavaLSPTest : LSPTest() {
	val server by lazy {
		ILanguageServerRegistry.default.getServer(JavaLanguageServer.SERVER_ID)
			as JavaLanguageServer
	}

	@Before
	fun setup() {
		log.debug("Initializing project...")
		initProjectIfNeeded()
	}

	override fun registerServer() {
		// The real compiler session, without the carrier APK it is loaded from on a device.
		val loader = JavaCompilerLoader(BaseApplication.baseInstance, JavaCompilerSessionFactoryImpl())
		ILanguageServerRegistry.default.register(JavaLanguageServer(loader))
	}

	override fun getServerId() = JavaLanguageServer.SERVER_ID

	fun getCompiler(): JavaCompilerService = JavaCompilerProvider.get(findAppModule()!!)

	override fun test() {}
}
