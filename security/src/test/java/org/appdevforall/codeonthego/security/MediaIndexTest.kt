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

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.MediaStore
import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class MediaIndexTest {
	@get:Rule
	val tmp = TemporaryFolder()

	/** MediaStore's files table, with each delete run on a real SQLite table. */
	class FakeMediaStore : ContentProvider() {
		private val db = SQLiteDatabase.create(null).apply { execSQL("CREATE TABLE files (_data TEXT)") }
		val uris = mutableListOf<Uri>()

		/** Thrown by each delete when set, as MediaProvider refuses one. */
		var refusal: RuntimeException? = null

		/** What the table held after each delete. */
		val after = mutableListOf<List<String>>()

		fun add(vararg paths: String) = paths.forEach { db.execSQL("INSERT INTO files VALUES (?)", arrayOf(it)) }

		override fun delete(
			uri: Uri,
			selection: String?,
			selectionArgs: Array<out String>?,
		): Int {
			uris += uri
			refusal?.let { throw it }
			val deleted = db.delete("files", selection, selectionArgs)
			after += rows()
			return deleted
		}

		private fun rows(): List<String> =
			db.rawQuery("SELECT _data FROM files ORDER BY _data", null).use { c ->
				buildList { while (c.moveToNext()) add(c.getString(0)) }
			}

		override fun onCreate() = true

		override fun query(
			uri: Uri,
			projection: Array<out String>?,
			selection: String?,
			selectionArgs: Array<out String>?,
			sortOrder: String?,
		): Cursor? = null

		override fun getType(uri: Uri): String? = null

		override fun insert(
			uri: Uri,
			values: ContentValues?,
		): Uri? = null

		override fun update(
			uri: Uri,
			values: ContentValues?,
			selection: String?,
			selectionArgs: Array<out String>?,
		): Int = 0
	}

	@Test
	fun `the user's files go first, Gradle's output second, and nothing beside the folder`() {
		val store = Robolectric.setupContentProvider(FakeMediaStore::class.java, MediaStore.AUTHORITY)
		// An underscore in the name, which LIKE would take for any character.
		val root = "/storage/emulated/0/Code_Projects"
		val lookalike = "/storage/emulated/0/CodeXProjects"
		store.add(
			root,
			"$root/App/src/Main.kt",
			"$root/App/build/out.bin",
			"$root/App/.gradle/8.7/lock",
			lookalike,
			"$lookalike/Other.kt",
			"${root}2/Main.kt",
		)

		MediaIndex.delete(RuntimeEnvironment.getApplication().contentResolver, File(root))

		val untouched = listOf(lookalike, "$lookalike/Other.kt", "${root}2/Main.kt").sorted()
		assertThat(store.after)
			.containsExactly(
				(listOf("$root/App/.gradle/8.7/lock", "$root/App/build/out.bin") + untouched).sorted(),
				untouched,
			).inOrder()
		assertThat(store.uris.distinct()).containsExactly(MediaStore.Files.getContentUri("external"))
	}

	@Test
	fun `without the caches the user's files go, and Gradle's output stays for later`() {
		val store = Robolectric.setupContentProvider(FakeMediaStore::class.java, MediaStore.AUTHORITY)
		val root = "/storage/emulated/0/Projects"
		store.add(root, "$root/App/src/Main.kt", "$root/App/build/out.bin", "$root/App/.gradle/8.7/lock")

		MediaIndex.delete(RuntimeEnvironment.getApplication().contentResolver, File(root), caches = false)

		assertThat(store.after).containsExactly(listOf("$root/App/.gradle/8.7/lock", "$root/App/build/out.bin"))
	}

	@Test
	fun `keeping the folder, its own entry stays and what is under it goes`() {
		val store = Robolectric.setupContentProvider(FakeMediaStore::class.java, MediaStore.AUTHORITY)
		val root = "/storage/emulated/0/Documents/Repo"
		store.add(root, "$root/README.md", "$root/build/out.bin")

		MediaIndex.delete(RuntimeEnvironment.getApplication().contentResolver, File(root), keepRoot = true)

		assertThat(store.after.last()).containsExactly(root)
	}

	@Test
	fun `a folder that is a link is left alone, and what it points to stays`() {
		val store = Robolectric.setupContentProvider(FakeMediaStore::class.java, MediaStore.AUTHORITY)
		val photos = tmp.newFolder("DCIM")
		val project = Files.createSymbolicLink(File(tmp.root, "proj").toPath(), photos.toPath()).toFile()
		store.add(photos.canonicalPath, "${photos.canonicalPath}/Camera/IMG_1.jpg")

		MediaIndex.delete(RuntimeEnvironment.getApplication().contentResolver, project)

		assertThat(store.uris).isEmpty()
	}

	@Test
	fun `an index that refuses the deletes throws nothing, and each is still asked`() {
		val store = Robolectric.setupContentProvider(FakeMediaStore::class.java, MediaStore.AUTHORITY)
		store.refusal = SecurityException("not the owner")
		val resolver = RuntimeEnvironment.getApplication().contentResolver

		MediaIndex.delete(resolver, File("/storage/emulated/0/Projects"))

		assertThat(store.uris).hasSize(2)
	}
}
