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

package org.appdevforall.codeonthego.security

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class SecureShredderTest {
	@get:Rule
	val tmp = TemporaryFolder()

	@Test
	fun `shredFile removes an existing file`() {
		val f = tmp.newFile("secret.kt").apply { writeText("api_key = 42") }
		assertThat(SecureShredder.shredFile(f)).isTrue()
		assertThat(f.exists()).isFalse()
	}

	@Test
	fun `shredFile treats a missing file as already gone`() {
		val f = File(tmp.root, "does-not-exist")
		assertThat(SecureShredder.shredFile(f)).isTrue()
	}

	@Test
	fun `shredFile handles a zero-length file`() {
		val f = tmp.newFile("empty")
		assertThat(f.length()).isEqualTo(0)
		assertThat(SecureShredder.shredFile(f)).isTrue()
		assertThat(f.exists()).isFalse()
	}

	@Test
	fun `shredFile deletes a large file`() {
		val f = tmp.newFile("big.bin").apply { writeBytes(ByteArray(10_000) { 0x5A }) }
		assertThat(SecureShredder.shredFile(f)).isTrue()
		assertThat(f.exists()).isFalse()
	}

	@Test
	fun `shredTree counts files and removes the whole tree`() {
		val root = tmp.newFolder("project")
		File(root, "a.kt").writeText("one")
		File(root, "b.kt").writeText("two")
		val sub = File(root, "src/main").apply { mkdirs() }
		File(sub, "c.kt").writeText("three")

		val count = SecureShredder.shredTree(root)

		assertThat(count).isEqualTo(3)
		assertThat(root.exists()).isFalse()
	}

	@Test
	fun `shredTree on a single file returns one`() {
		val f = tmp.newFile("lonely.kt").apply { writeText("x") }
		assertThat(SecureShredder.shredTree(f)).isEqualTo(1)
		assertThat(f.exists()).isFalse()
	}

	@Test
	fun `shredTree on a missing path is a no-op`() {
		assertThat(SecureShredder.shredTree(File(tmp.root, "nope"))).isEqualTo(0)
	}

	@Test
	fun `shredTree fast-deletes skipped cache dirs but still removes them, and shreds the rest`() {
		val project = tmp.newFolder("MyApp")
		File(project, "Main.kt").writeText("secret source")
		val build = File(project, "build").apply { mkdirs() }
		File(build, "classes.bin").writeBytes(ByteArray(2048))
		val gradle = File(project, ".gradle").apply { mkdirs() }
		File(gradle, "cache.lock").writeText("lock")

		val count = SecureShredder.shredTree(project, isCacheDir = { it.name in setOf("build", ".gradle") })

		// Only the source file is shredded (counted); the cache dirs are fast-deleted (not counted).
		assertThat(count).isEqualTo(1)
		// Everything is gone either way.
		assertThat(project.exists()).isFalse()
	}

	@Test
	fun `a source package named build is shredded, and only Gradle's build folder is fast-deleted`() {
		val project = tmp.newFolder("MyApp")
		File(project, "settings.gradle.kts").writeText("include(\":app\")")
		val app = File(project, "app").apply { mkdirs() }
		File(app, "build.gradle.kts").writeText("plugins {}")
		File(app, "build/intermediates").mkdirs()
		File(app, "build/intermediates/classes.bin").writeBytes(ByteArray(2048))
		val pkg = File(app, "src/main/java/com/example/build").apply { mkdirs() }
		File(pkg, "Secret.kt").writeText("secret source")

		val count = SecureShredder.shredTree(project, isCacheDir = GradleCacheDirs::isCache)

		// The two scripts and Secret.kt are shredded (counted); app/build is fast-deleted (not counted).
		assertThat(count).isEqualTo(3)
		assertThat(project.exists()).isFalse()
	}

	@Test
	fun `a build folder is fast-deleted even when its script is listed before it`() {
		// The cache test looks for the script beside build. Had the script been deleted before build was
		// tested, build would have gone file by file, among the source.
		val module = tmp.newFolder("MyApp", "app")
		File(module, "build.gradle.kts").writeText("")
		File(module, "build").mkdirs()
		File(module, "build/out.bin").writeBytes(ByteArray(64))
		val listed = SecureShredder.listEntries
		SecureShredder.listEntries = { dir -> dir.listFiles()?.sortedByDescending { it.isFile }?.toTypedArray() }
		val count =
			try {
				SecureShredder.shredTree(module, isCacheDir = GradleCacheDirs::isCache)
			} finally {
				SecureShredder.listEntries = listed
			}

		// Only the script is shredded; out.bin is fast-deleted with build.
		assertThat(count).isEqualTo(1)
		assertThat(module.exists()).isFalse()
	}

	@Test
	fun `an entry the shredder cannot take leaves the rest of the folder to be shredded`() {
		val project = tmp.newFolder("MyApp")
		File(project, "Secret.kt").writeText("secret")
		val listed = SecureShredder.listEntries
		// Listed first: a name java.nio cannot take.
		SecureShredder.listEntries = { dir -> arrayOf(File(dir, "bad\u0000name")) + dir.listFiles().orEmpty() }
		val count =
			try {
				SecureShredder.shredTree(project)
			} finally {
				SecureShredder.listEntries = listed
			}

		assertThat(count).isEqualTo(1)
		assertThat(project.exists()).isFalse()
	}

	/** A folder outside the wipe holding one file, as a link in a target might point to. */
	private fun outsideFolder(): File = tmp.newFolder("outside").also { File(it, "photo.jpg").writeText("keep") }

	private fun link(
		at: File,
		to: File,
	): File = Files.createSymbolicLink(at.toPath(), to.toPath()).toFile()

	@Test
	fun `shredTree removes a link to a file without touching the file`() {
		val outside = tmp.newFile("photo.jpg").apply { writeText("keep") }
		val project = tmp.newFolder("project")
		link(File(project, "linked.jpg"), outside)

		SecureShredder.shredTree(project)

		assertThat(project.exists()).isFalse()
		assertThat(outside.readText()).isEqualTo("keep")
	}

	@Test
	fun `shredTree removes a link to a folder without entering it`() {
		val outside = outsideFolder()
		val project = tmp.newFolder("project")
		link(File(project, "assets"), outside)

		SecureShredder.shredTree(project)

		assertThat(project.exists()).isFalse()
		assertThat(File(outside, "photo.jpg").readText()).isEqualTo("keep")
	}

	@Test
	fun `a skipped cache folder is deleted without following a link inside it`() {
		val outside = outsideFolder()
		val build = tmp.newFolder("project", "build")
		link(File(build, "intermediates"), outside)

		SecureShredder.shredTree(build.parentFile!!, isCacheDir = { it.name == "build" })

		assertThat(build.exists()).isFalse()
		assertThat(File(outside, "photo.jpg").readText()).isEqualTo("keep")
	}

	@Test
	fun `deleteTree removes a tree and its links but not what they point to`() {
		val outside = outsideFolder()
		val tree = tmp.newFolder("gradle-build", "App-1a2b")
		File(tree, "app.apk").writeText("apk")
		link(File(tree, "linked"), outside)

		assertThat(SecureShredder.deleteTree(tree.parentFile!!)).isTrue()

		assertThat(tree.parentFile!!.exists()).isFalse()
		assertThat(File(outside, "photo.jpg").readText()).isEqualTo("keep")
	}

	// Go's module cache, under the terminal's home: read-only folders of read-only files.
	private fun readOnlyTree(name: String = "home"): File {
		val home = tmp.newFolder(name)
		val module = File(home, "go/pkg/mod/example.com/secret@v1.0.0").apply { mkdirs() }
		File(module, "secret.go").apply { writeText("package secret") }.setWritable(false, false)
		generateSequence(module) { it.parentFile }.takeWhile { it != home }.forEach { it.setWritable(false, false) }
		return home
	}

	// A folder its owner cannot even list.
	private fun sealedTree(): File {
		val home = tmp.newFolder("sealed-home")
		val sealed = File(home, "sealed").apply { mkdirs() }
		File(sealed, "key.pem").writeText("key")
		Files.setPosixFilePermissions(sealed.toPath(), emptySet())
		return home
	}

	@Test
	fun `only a folder its owner cannot use has its mode changed`() {
		val home = readOnlyTree()
		File(home, "src/main/kotlin").mkdirs()
		File(home, "src/main/kotlin/App.kt").writeText("secret")
		val changed = mutableListOf<String>()
		val change = SecureShredder.changeMode
		SecureShredder.changeMode = { dir -> change(dir).also { changed += dir.relativeTo(home).path } }
		try {
			SecureShredder.shredTree(home)
			SecureShredder.deleteTree(readOnlyTree("home2"))
		} finally {
			SecureShredder.changeMode = change
		}

		val readOnly = listOf("go", "go/pkg", "go/pkg/mod", "go/pkg/mod/example.com", "go/pkg/mod/example.com/secret@v1.0.0")
		assertThat(changed).containsExactlyElementsIn(readOnly + readOnly.map { "../home2/$it" })
		assertThat(home.exists()).isFalse()
	}

	@Test
	fun `a folder that is itself a cache has the hook run before it goes`() {
		val build = File(tmp.root, "App/build").apply { mkdirs() }
		val out = File(build, "out.bin").apply { writeText("bin") }
		var thereAtHook = false

		SecureShredder.shredTree(build, isCacheDir = { it.name == "build" }) { thereAtHook = out.exists() }

		assertThat(thereAtHook).isTrue()
		assertThat(build.exists()).isFalse()
	}

	@Test
	fun `a hook that throws stops nothing`() {
		val project = tmp.newFolder("hooked")
		File(project, "src/Main.kt").apply { parentFile!!.mkdirs() }.writeText("secret")
		File(project, "build/out.bin").apply { parentFile!!.mkdirs() }.writeText("bin")

		SecureShredder.shredTree(project, isCacheDir = { it.name == "build" }) { error("index unreachable") }

		assertThat(project.exists()).isFalse()
	}

	@Test
	fun `a folder still unreadable once opened up is not walked again`() {
		// A storage layer that takes the change of mode and ignores it: the folder stays sealed.
		val home = sealedTree()
		val sealed = File(home, "sealed")
		var changes = 0
		val change = SecureShredder.changeMode
		SecureShredder.changeMode = {
			changes++
			true
		}
		try {
			SecureShredder.deleteTree(home)
		} finally {
			SecureShredder.changeMode = change
			Files.setPosixFilePermissions(sealed.toPath(), PosixFilePermissions.fromString("rwx------"))
		}

		assertThat(changes).isEqualTo(1)
	}

	@Test
	fun `deleteTree deletes what read-only folders hold`() {
		val home = readOnlyTree()

		assertThat(SecureShredder.deleteTree(home)).isTrue()

		assertThat(home.exists()).isFalse()
	}

	@Test
	fun `deleteTree deletes a folder its owner cannot list`() {
		val home = sealedTree()

		assertThat(SecureShredder.deleteTree(home)).isTrue()

		assertThat(home.exists()).isFalse()
	}

	@Test
	fun `shredTree shreds what read-only folders hold, and a folder its owner cannot list`() {
		val readOnly = readOnlyTree()
		val sealed = sealedTree()

		SecureShredder.shredTree(readOnly)
		SecureShredder.shredTree(sealed)

		assertThat(readOnly.exists()).isFalse()
		assertThat(sealed.exists()).isFalse()
	}

	@Test
	fun `a read-only file is deleted`() {
		val file = tmp.newFile("pack-1.pack").apply { writeText("objects") }
		file.setWritable(false, false)

		assertThat(SecureShredder.shredFile(file)).isTrue()

		assertThat(file.exists()).isFalse()
	}

	@Test
	fun `the user's files go before the caches, which go last`() {
		val project = tmp.newFolder("MyApp")
		File(project, "build").mkdirs()
		File(project, "build/out.bin").writeBytes(ByteArray(64))
		val source = File(project, "src/Main.kt").apply { parentFile!!.mkdirs() }
		source.writeText("secret")
		// Caches listed first, as a folder named build sorts before src.
		val listed = SecureShredder.listEntries
		SecureShredder.listEntries = { dir -> dir.listFiles()?.sortedBy { it.name }?.toTypedArray() }
		val sourceLeftAtCache = mutableListOf<Boolean>()
		try {
			SecureShredder.shredTreeWith(project, { it.name == "build" }) { cache ->
				sourceLeftAtCache += source.exists()
				SecureShredder.deleteTree(cache)
			}
		} finally {
			SecureShredder.listEntries = listed
		}

		assertThat(sourceLeftAtCache).containsExactly(false)
		assertThat(project.exists()).isFalse()
	}
}
