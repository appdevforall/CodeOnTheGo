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
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList

class WipeManagerTest {
	@get:Rule
	val tmp = TemporaryFolder()

	/** An app data folder: settings, the terminal's home, a database, and the two markers. */
	private class DataDir(
		root: File,
	) {
		val dir = File(root, "data").apply { mkdirs() }
		val prefs = File(dir, "shared_prefs/app_preferences.xml").write("git.user.name=someone")
		val home = File(dir, "files/home/.ssh/id_ed25519").write("key")
		val db = File(dir, "databases/index.db").write("rows")
		val pip = File(dir, "files/.pip").write("")
		val pip2 = File(dir, "no_backup/.pip2").write("")
	}

	@Test
	fun `a real wipe shreds the user's work and empties the app's folders but the markers`() {
		val projects = tmp.newFolder("CodeOnTheGoProjects").also { File(it, "App.kt").writeText("secret") }
		val data = DataDir(tmp.root)

		val result =
			WipeManager.wipe(
				WipePlan(secureTargets = listOf(projects), emptied = listOf(data.dir), keep = setOf(data.pip, data.pip2)),
				dryRun = false,
			)

		assertThat(projects.exists()).isFalse()
		assertThat(result.secureShredded).isEqualTo(1)
		assertThat(data.prefs.exists()).isFalse()
		assertThat(data.home.exists()).isFalse()
		assertThat(File(data.dir, "files/home").exists()).isFalse()
		assertThat(data.db.parentFile!!.exists()).isFalse()
		assertThat(data.pip.exists()).isTrue()
		assertThat(data.pip2.exists()).isTrue()
		// The folders that hold the markers keep nothing else.
		assertThat(
			data.pip.parentFile!!
				.list()!!
				.toList(),
		).containsExactly(".pip")
		assertThat(data.dir.list()!!.toList()).containsExactly("files", "no_backup")
	}

	@Test
	fun `the keys go first, before anything is deleted`() {
		val projects = tmp.newFolder("projects").also { File(it, "App.kt").writeText("secret") }
		var projectsPresentAtForget: Boolean? = null

		WipeManager.wipe(
			WipePlan(
				secureTargets = listOf(projects),
				emptied = emptyList(),
				keep = emptySet(),
				forgetKeys = { projectsPresentAtForget = projects.exists() },
			),
			dryRun = false,
		)

		assertThat(projectsPresentAtForget).isTrue()
		assertThat(projects.exists()).isFalse()
	}

	@Test
	fun `the settings go right after the keys, before the user's work is shredded`() {
		val projects = tmp.newFolder("projects6").also { File(it, "App.kt").writeText("secret") }
		val data = DataDir(tmp.root)
		var prefsAtForget: Boolean? = null
		var prefsAtShred: Boolean? = null

		WipeManager.wipe(
			WipePlan(
				first = listOf(data.prefs.parentFile!!),
				secureTargets = listOf(projects),
				emptied = listOf(data.dir),
				keep = emptySet(),
				forgetKeys = { prefsAtForget = data.prefs.exists() },
				// Asked about the projects folder as its shred starts.
				isSecureTargetCache = {
					if (it == projects) prefsAtShred = data.prefs.exists()
					false
				},
			),
			dryRun = false,
		)

		assertThat(prefsAtForget).isTrue()
		assertThat(prefsAtShred).isFalse()
		assertThat(projects.exists()).isFalse()
	}

	@Test
	fun `a step that fails, an Error too, leaves the rest of the wipe to run`() {
		val projects = tmp.newFolder("projects").also { File(it, "App.kt").writeText("secret") }
		val data = DataDir(tmp.root)

		val result =
			WipeManager.wipe(
				WipePlan(
					secureTargets = listOf(projects),
					emptied = listOf(data.dir),
					keep = emptySet(),
					forgetKeys = { throw OutOfMemoryError("keystore") },
					isSecureTargetCache = { throw IllegalStateException("cache check") },
				),
				dryRun = false,
			)

		assertThat(projects.exists()).isFalse()
		// A cache check that fails counts the folder among the user's files.
		assertThat(result.secureShredded).isEqualTo(1)
		assertThat(data.dir.list()!!.toList()).isEmpty()
	}

	@Test
	fun `a shred that fails still deletes`() {
		val projects = tmp.newFolder("projects5").also { File(it, "App.kt").writeText("secret") }
		val saved = SecureShredder.listEntries
		SecureShredder.listEntries = { throw IllegalStateException("listing") }
		try {
			WipeManager.wipe(WipePlan(secureTargets = listOf(projects), emptied = emptyList(), keep = emptySet()), dryRun = false)
		} finally {
			SecureShredder.listEntries = saved
		}

		assertThat(projects.exists()).isFalse()
	}

	@Test
	fun `a file written into a folder after it was listed is still deleted`() {
		val projects = tmp.newFolder("projects6")
		val app = File(projects, "app").apply { mkdirs() }
		File(app, "App.kt").writeText("secret")
		val saved = SecureShredder.listEntries
		// A writer still running, such as a build, between the listing and the folder's delete.
		SecureShredder.listEntries = { dir ->
			saved(dir).also { if (dir == app) File(app, "Late.kt").writeText("secret") }
		}
		try {
			WipeManager.wipe(WipePlan(secureTargets = listOf(projects), emptied = emptyList(), keep = emptySet()), dryRun = false)
		} finally {
			SecureShredder.listEntries = saved
		}

		assertThat(projects.exists()).isFalse()
	}

	@Test
	fun `a link in an emptied folder is removed, not what it points to`() {
		val outside = tmp.newFolder("outside").also { File(it, "keep.txt").writeText("not ours") }
		val data = tmp.newFolder("data2")
		Files.createSymbolicLink(File(data, "link").toPath(), outside.toPath())

		WipeManager.wipe(WipePlan(secureTargets = emptyList(), emptied = listOf(data), keep = emptySet()), dryRun = false)

		assertThat(File(data, "link").exists()).isFalse()
		assertThat(File(outside, "keep.txt").readText()).isEqualTo("not ours")
	}

	@Test
	fun `a folder its owner cannot read is still emptied, but the markers`() {
		val data = tmp.newFolder("data5")
		val marker = File(data, "files/.pip").write("")
		val key = File(data, "files/home/.ssh/id_ed25519").write("secret")
		val files = File(data, "files")
		Files.setPosixFilePermissions(files.toPath(), emptySet())
		try {
			// A user who reads any folder, such as root, can't make one unreadable.
			assumeTrue("this user reads any folder", files.listFiles() == null)
			WipeManager.wipe(WipePlan(secureTargets = emptyList(), emptied = listOf(data), keep = setOf(marker)), dryRun = false)
		} finally {
			Files.setPosixFilePermissions(files.toPath(), PosixFilePermissions.fromString("rwx------"))
		}

		assertThat(marker.exists()).isTrue()
		assertThat(key.exists()).isFalse()
	}

	@Test
	fun `a link beside a marker is removed, not followed`() {
		val elsewhere = tmp.newFolder("elsewhere").also { File(it, "other.txt").writeText("not ours") }
		val data = tmp.newFolder("data3")
		val marker = File(data, "files/.pip").write("")
		Files.createSymbolicLink(File(data, "files/linked").toPath(), elsewhere.toPath())

		WipeManager.wipe(WipePlan(secureTargets = emptyList(), emptied = listOf(data), keep = setOf(marker)), dryRun = false)

		assertThat(marker.exists()).isTrue()
		assertThat(File(data, "files/linked").exists()).isFalse()
		assertThat(File(elsewhere, "other.txt").exists()).isTrue()
	}

	@Test
	fun `the Gradle caches in the projects are not counted among the user's files`() {
		val projects = tmp.newFolder("projects2")
		File(projects, "app/src/App.kt").write("secret")
		val cache = File(projects, "app/build").apply { mkdirs() }
		File(cache, "out.bin").writeBytes(ByteArray(64))

		val result =
			WipeManager.wipe(
				WipePlan(
					secureTargets = listOf(projects),
					emptied = emptyList(),
					keep = emptySet(),
					isSecureTargetCache = { it == cache },
				),
				dryRun = false,
			)

		assertThat(projects.exists()).isFalse()
		// Only App.kt is the user's; the cache's file went with its folder.
		assertThat(result.secureShredded).isEqualTo(1)
	}

	@Test
	fun `the index deletes each secure target but its caches before the file-by-file delete, and with them after`() {
		val projects = tmp.newFolder("projects6").also { File(it, "App.kt").writeText("secret") }
		val log = tmp.newFile("idelog.txt")
		// Each call, with whether the target was still there, and whether the caches were asked for.
		val calls = CopyOnWriteArrayList<Triple<File, Boolean, Boolean>>()

		WipeManager.wipe(
			WipePlan(
				secureTargets = listOf(projects, log),
				emptied = emptyList(),
				keep = emptySet(),
				bulkDelete = { target, caches -> calls += Triple(target, target.exists(), caches) },
			),
			dryRun = false,
		)

		assertThat(calls.filter { it.first == projects })
			.containsExactly(Triple(projects, true, false), Triple(projects, false, true))
			.inOrder()
		assertThat(calls.filter { it.first == log }).containsExactly(Triple(log, true, false), Triple(log, false, true)).inOrder()
	}

	@Test
	fun `an index delete that fails leaves the file-by-file delete to run`() {
		val projects = tmp.newFolder("projects7").also { File(it, "App.kt").writeText("secret") }

		WipeManager.wipe(
			WipePlan(
				secureTargets = listOf(projects),
				emptied = emptyList(),
				keep = emptySet(),
				bulkDelete = { _, _ -> throw StackOverflowError("MediaProvider") },
			),
			dryRun = false,
		)

		assertThat(projects.exists()).isFalse()
	}

	@Test
	fun `the app's own storage is emptied while the projects are still being deleted`() {
		val projects = tmp.newFolder("projects8").also { File(it, "App.kt").writeText("secret") }
		val data = DataDir(tmp.newFolder("slow"))
		var emptiedMeanwhile = false

		WipeManager.wipe(
			WipePlan(
				secureTargets = listOf(projects),
				emptied = listOf(data.dir),
				keep = emptySet(),
				// Shared storage at its slowest: the projects wait until the private storage is empty, up to 5 s.
				bulkDelete = { _, _ ->
					val until = System.nanoTime() + 5_000_000_000L
					while (!emptiedMeanwhile && System.nanoTime() < until) {
						emptiedMeanwhile = data.dir.list().isNullOrEmpty()
						Thread.sleep(10)
					}
				},
			),
			dryRun = false,
		)

		assertThat(emptiedMeanwhile).isTrue()
		assertThat(projects.exists()).isFalse()
	}

	@Test
	fun `the list of folders outside the projects stays while they are deleted, and is finished after every step`() {
		val outside = tmp.newFolder("outside").also { File(it, "App.kt").writeText("secret") }
		val data = DataDir(tmp.newFolder("lastly"))
		val list = File(data.dir, "no_backup/outside-deletes").write(outside.path)
		var listedWhileDeleting = false
		var finishedAfterAll = false

		WipeManager.wipe(
			WipePlan(
				secureTargets = listOf(outside),
				emptied = listOf(data.dir),
				keep = setOf(data.pip, data.pip2),
				last = listOf(list),
				finish = { finishedAfterAll = !outside.exists() && listOf(data.prefs, data.home, data.db).none { it.exists() } },
				// The outside folder, on slow shared storage, waits until the app's own storage is empty, up to 5 s.
				bulkDelete = { _, caches ->
					if (!caches) {
						val until = System.nanoTime() + 5_000_000_000L
						while (listOf(data.prefs, data.home, data.db).any { it.exists() } && System.nanoTime() < until) {
							Thread.sleep(10)
						}
						listedWhileDeleting = list.exists()
					}
				},
			),
			dryRun = false,
		)

		assertThat(listedWhileDeleting).isTrue()
		assertThat(finishedAfterAll).isTrue()
		assertThat(outside.exists()).isFalse()
		assertThat(data.pip.exists()).isTrue()
	}

	@Test
	fun `the index takes the caches once the user's files are gone, before the caches go file by file`() {
		val projects = tmp.newFolder("projects9")
		val source = File(projects, "App/src/Main.kt").write("secret")
		val build = File(projects, "App/build/out.bin").write("bin").parentFile!!
		// Each pass with the caches: whether the user's file, and the build folder, were still there.
		val withCaches = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()

		WipeManager.wipe(
			WipePlan(
				secureTargets = listOf(projects),
				emptied = emptyList(),
				keep = emptySet(),
				isSecureTargetCache = { it.name == "build" },
				bulkDelete = { _, caches -> if (caches) withCaches += source.exists() to build.exists() },
			),
			dryRun = false,
		)

		assertThat(withCaches).containsExactly(false to true, false to false).inOrder()
		assertThat(projects.exists()).isFalse()
	}

	@Test
	fun `a dry run destroys nothing, forgets no key, and logs each target`() {
		val projects = tmp.newFolder("projects3").also { File(it, "App.kt").writeText("secret") }
		val data = DataDir(tmp.root)
		var forgot = false
		val log = mutableListOf<String>()

		val result =
			WipeManager.wipe(
				WipePlan(secureTargets = listOf(projects), emptied = listOf(data.dir), keep = emptySet(), forgetKeys = { forgot = true }),
				dryRun = true,
				log = { log += it },
			)

		assertThat(File(projects, "App.kt").readText()).isEqualTo("secret")
		assertThat(data.prefs.exists()).isTrue()
		assertThat(forgot).isFalse()
		assertThat(result.enumeratedTargets).containsExactly(projects.absolutePath, data.dir.absolutePath)
		assertThat(log.joinToString("\n")).contains(projects.absolutePath)
		assertThat(log.joinToString("\n")).contains(data.dir.absolutePath)
	}

	@Test
	fun `a real wipe logs nothing`() {
		val projects = tmp.newFolder("projects4").also { File(it, "App.kt").writeText("secret") }
		val log = mutableListOf<String>()

		WipeManager.wipe(WipePlan(secureTargets = listOf(projects), emptied = emptyList(), keep = emptySet()), dryRun = false) { log += it }

		assertThat(log).isEmpty()
	}
}

private fun File.write(text: String): File =
	apply {
		parentFile!!.mkdirs()
		writeText(text)
	}
