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

package org.appdevforall.codeonthego.launchershortcuts

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.os.PersistableBundle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.appdevforall.codeonthego.logging.provider.IdeLogRouter
import org.appdevforall.codeonthego.models.ShortcutRequest
import org.appdevforall.codeonthego.repositories.RecentProjectRepository
import org.appdevforall.codeonthego.repositories.RecentProjectRepositoryImpl
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.roomData.recentproject.RecentProject
import org.appdevforall.codeonthego.roomData.recentproject.RecentProjectDao
import org.appdevforall.codeonthego.roomData.recentproject.RecentProjectRoomDatabase
import org.appdevforall.codeonthego.security.LauncherAliasManager
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
class AppShortcutPublisherTest {
	private lateinit var context: Context
	private lateinit var db: RecentProjectRoomDatabase
	private lateinit var dao: RecentProjectDao
	private lateinit var repository: RecentProjectRepository
	private lateinit var scope: CoroutineScope
	private lateinit var publisher: AppShortcutPublisher
	private var concealedState = false
	private lateinit var ids: ShortcutIds

	@get:Rule
	val tmp = TemporaryFolder()

	@Before
	fun setUp() {
		context = ApplicationProvider.getApplicationContext()
		db = Room.inMemoryDatabaseBuilder(context, RecentProjectRoomDatabase::class.java).allowMainThreadQueries().build()
		dao = db.recentProjectDao()
		repository = RecentProjectRepositoryImpl(dao)
		scope = CoroutineScope(Dispatchers.IO)
		ids = ShortcutIds(tmp.newFile("quote.key").also { it.delete() })
		publisher = AppShortcutPublisher(context, repository, ids, scope) { concealedState }
	}

	@After
	fun tearDown() {
		// The publisher's collector would otherwise outlive the test and touch a closed database.
		runBlocking { (scope.coroutineContext[Job] as Job).cancelAndJoin() }
		db.close()
	}

	private fun project(
		name: String,
		modified: Long,
	) = RecentProject(name = name, createdAt = "1", location = "/p/$name", lastModified = modified.toString())

	private fun id(location: String) = ids.idOf(location)

	private fun allDynamicIds() =
		context
			.getSystemService(ShortcutManager::class.java)
			.dynamicShortcuts
			.sortedBy { it.rank }
			.map { it.id }

	// The recent projects only; the fixed pair is published with every update and checked on its own.
	private fun dynamicIds() = allDynamicIds().filter { it.startsWith(AppShortcutPublisher.ID_PREFIX) }

	private fun reconcile(vararg projects: RecentProject) = runBlocking { publisher.reconcile(projects.toList()) }

	@Test
	fun `the three newest are published in order`() {
		reconcile(project("c", 3), project("b", 2), project("a", 1))
		assertThat(dynamicIds()).containsExactly(id("/p/c"), id("/p/b"), id("/p/a")).inOrder()
	}

	@Test
	fun `fewer than three are published as they are`() {
		reconcile(project("only", 1))
		assertThat(dynamicIds()).containsExactly(id("/p/only"))
	}

	@Test
	fun `a rename replaces the old shortcut`() {
		runBlocking { dao.insert(project("old", 1)) }
		reconcile(project("old", 1))
		runBlocking { dao.updateNameAndLocation("/p/old", "new", "/p/new") }
		reconcile(project("new", 1))
		assertThat(dynamicIds()).containsExactly(id("/p/new"))
	}

	@Test
	fun `a project that left the newest three but is still listed only loses its menu entry`() {
		for (i in 1..4) runBlocking { dao.insert(project("p$i", i.toLong())) }
		reconcile(project("p3", 3), project("p2", 2), project("p1", 1))
		reconcile(project("p4", 4), project("p3", 3), project("p2", 2))
		assertThat(dynamicIds()).containsExactly(id("/p/p4"), id("/p/p3"), id("/p/p2")).inOrder()
	}

	@Test
	fun `the shortcut for a deleted project is removed`() {
		runBlocking { dao.insert(project("keep", 2)) }
		reconcile(project("keep", 2), project("gone", 1))
		assertThat(dynamicIds()).contains(id("/p/gone"))
		reconcile(project("keep", 2))
		assertThat(dynamicIds()).containsExactly(id("/p/keep"))
	}

	@Test
	fun `a shortcut starts the entry point with the project's location`() {
		reconcile(project("x", 1))
		val info =
			context
				.getSystemService(ShortcutManager::class.java)
				.dynamicShortcuts
				.single { it.id.startsWith(AppShortcutPublisher.ID_PREFIX) }
		val intent = info.intent!!
		assertThat(intent.action).isEqualTo(ShortcutRequest.ACTION_OPEN_RECENT)
		assertThat(intent.getStringExtra(ShortcutRequest.EXTRA_LOCATION)).isEqualTo("/p/x")
	}

	private fun launcherWith(
		limit: Int,
		manifest: Int,
		otherDynamic: Int,
	) {
		val manager = context.getSystemService(ShortcutManager::class.java)
		shadowOf(manager).setMaxShortcutCountPerActivity(limit)
		shadowOf(manager).setManifestShortcuts(
			(1..manifest).map {
				ShortcutInfo
					.Builder(context, "static$it")
					.setShortLabel("static$it")
					.setIntent(Intent("x"))
					.build()
			},
		)
		manager.addDynamicShortcuts(
			(1..otherDynamic).map {
				ShortcutInfo
					.Builder(context, "other$it")
					.setShortLabel("other$it")
					.setIntent(Intent("x"))
					.build()
			},
		)
	}

	@Test
	fun `with the fixed shortcuts and one from another source, two slots are left for recents`() {
		launcherWith(limit = 5, manifest = 0, otherDynamic = 1)
		reconcile(project("c", 3), project("b", 2), project("a", 1))
		assertThat(allDynamicIds()).containsExactly("puzzle:new", "puzzle:list", id("/p/c"), id("/p/b"), "other1")
	}

	@Test
	fun `a manifest shortcut still counts against the limit`() {
		launcherWith(limit = 5, manifest = 1, otherDynamic = 0)
		reconcile(project("c", 3), project("b", 2), project("a", 1))
		assertThat(dynamicIds()).containsExactly(id("/p/c"), id("/p/b")).inOrder()
	}

	@Test
	fun `with only the fixed shortcuts, three recents fit`() {
		launcherWith(limit = 5, manifest = 0, otherDynamic = 0)
		reconcile(project("c", 3), project("b", 2), project("a", 1))
		assertThat(dynamicIds()).containsExactly(id("/p/c"), id("/p/b"), id("/p/a")).inOrder()
	}

	@Test
	fun `another source's dynamic shortcut is left alone`() {
		launcherWith(limit = 5, manifest = 0, otherDynamic = 1)
		reconcile(project("c", 3))
		reconcile()
		assertThat(allDynamicIds()).containsExactly("puzzle:new", "puzzle:list", "other1")
	}

	private fun manager() = context.getSystemService(ShortcutManager::class.java)

	private fun pin(project: RecentProject) {
		shadowOf(manager()).setIsRequestPinShortcutSupported(true)
		manager().requestPinShortcut(
			ShortcutInfo
				.Builder(context, ids.idOf(project.location))
				.setShortLabel(project.name)
				.setIntent(Intent("x"))
				.build(),
			null,
		)
	}

	private fun pinnedIds() = manager().pinnedShortcuts.map { it.id }

	// Robolectric's pinned list holds enabled and disabled shortcuts alike and has no public way to tell
	// them apart, so the shadow's own record of the disabled ones is read.
	private fun disabledPinnedIds() =
		ReflectionHelpers
			.getField<Map<String, ShortcutInfo>>(shadowOf(manager()), "disabledPinnedShortcuts")
			.keys

	// The publisher runs on another thread and Robolectric's shortcut shadow is not known to be thread-safe,
	// so a failed read just means "not yet".
	private fun waitUntil(condition: () -> Boolean) {
		val deadline = System.currentTimeMillis() + 5_000
		while (!runCatching(condition).getOrDefault(false) && System.currentTimeMillis() < deadline) Thread.sleep(25)
	}

	@Test
	fun `a pinned copy of a project that left the newest three but is still listed keeps working`() {
		for (i in 1..4) runBlocking { dao.insert(project("p$i", i.toLong())) }
		reconcile(project("p3", 3), project("p2", 2), project("p1", 1))
		pin(project("p1", 1))
		reconcile(project("p4", 4), project("p3", 3), project("p2", 2))
		assertThat(dynamicIds()).doesNotContain(id("/p/p1"))
		assertThat(pinnedIds()).contains(id("/p/p1"))
		assertThat(disabledPinnedIds()).doesNotContain(id("/p/p1"))
	}

	@Test
	fun `a pinned copy of a project that left the list is disabled`() {
		runBlocking { dao.insert(project("keep", 2)) }
		reconcile(project("keep", 2), project("gone", 1))
		pin(project("gone", 1))
		assertThat(pinnedIds()).contains(id("/p/gone"))
		reconcile(project("keep", 2))
		assertThat(disabledPinnedIds()).contains(id("/p/gone"))
	}

	@Test
	fun `a disabled pinned copy works again when its project returns`() {
		runBlocking { dao.insert(project("keep", 2)) }
		reconcile(project("keep", 2), project("back", 1))
		pin(project("back", 1))
		reconcile(project("keep", 2))
		assertThat(disabledPinnedIds()).contains(id("/p/back"))
		runBlocking { dao.insert(project("back", 1)) }
		reconcile(project("keep", 2), project("back", 1))
		assertThat(disabledPinnedIds()).doesNotContain(id("/p/back"))
	}

	@Test
	fun `a disabled pinned copy works again when its project returns but is not among the newest three`() {
		runBlocking { dao.insert(project("keep", 5)) }
		reconcile(project("keep", 5), project("old", 1))
		pin(project("old", 1))
		reconcile(project("keep", 5))
		assertThat(disabledPinnedIds()).contains(id("/p/old"))
		runBlocking {
			for (i in 6..8) dao.insert(project("n$i", i.toLong()))
			dao.insert(project("old", 1))
		}
		reconcile(project("n8", 8), project("n7", 7), project("n6", 6))
		assertThat(dynamicIds()).doesNotContain(id("/p/old"))
		assertThat(disabledPinnedIds()).doesNotContain(id("/p/old"))
	}

	@Test
	fun `deleting a project outside the newest three disables its pinned copy, through the flow`() {
		runBlocking {
			for (i in 3..5) dao.insert(project("n$i", 10L + i))
			dao.insert(project("old", 1))
		}
		pin(project("old", 1))
		publisher.start()
		waitUntil { dynamicIds().size == 3 }
		assertThat(disabledPinnedIds()).doesNotContain(id("/p/old"))
		runBlocking { dao.deleteByLocation("/p/old") }
		waitUntil { id("/p/old") in disabledPinnedIds() }
		assertThat(disabledPinnedIds()).contains(id("/p/old"))
	}

	@Test
	fun `a launcher that refuses the new list leaves the earlier menu as it was`() {
		for (i in 1..4) runBlocking { dao.insert(project("p$i", i.toLong())) }
		reconcile(project("p3", 3), project("p2", 2), project("p1", 1))
		val refusing = spyk(manager())
		every { refusing.setDynamicShortcuts(any()) } returns false
		val refusingContext =
			object : ContextWrapper(context) {
				override fun getSystemService(name: String): Any? {
					if (name == Context.SHORTCUT_SERVICE) return refusing
					return super.getSystemService(name)
				}
			}
		val refusingPublisher = AppShortcutPublisher(refusingContext, repository, ids, scope)
		runBlocking { refusingPublisher.reconcile(listOf(project("p4", 4), project("p2", 2), project("p1", 1))) }
		verify { refusing.setDynamicShortcuts(match { list -> list.size == 5 }) }
		assertThat(dynamicIds()).containsExactly(id("/p/p3"), id("/p/p2"), id("/p/p1"))
	}

	@Test
	fun `a changed name at the same location updates the label and keeps the shortcut`() {
		val before = RecentProject(name = "Old name", createdAt = "1", location = "/p/same", lastModified = "1")
		reconcile(before)
		reconcile(before.copy(name = "New name"))
		val labels = manager().dynamicShortcuts.filter { it.id == id("/p/same") }.map { it.shortLabel.toString() }
		assertThat(labels).containsExactly("New name")
	}

	private fun spiedPublisher(
		refuse: Boolean = false,
		refuseUpdate: Boolean = false,
		repo: RecentProjectRepository = repository,
		stub: ShortcutManager.() -> Unit = {},
	): Pair<ShortcutManager, AppShortcutPublisher> {
		val spied = spyk(manager())
		if (refuse) every { spied.setDynamicShortcuts(any()) } returns false
		if (refuseUpdate) every { spied.updateShortcuts(any()) } returns false
		spied.stub()
		val spiedContext =
			object : ContextWrapper(context) {
				override fun getSystemService(name: String): Any? {
					if (name == Context.SHORTCUT_SERVICE) return spied
					return super.getSystemService(name)
				}
			}
		return spied to AppShortcutPublisher(spiedContext, repo, ids, scope) { concealedState }
	}

	@Test
	fun `an update that changes nothing does not touch the launcher`() {
		val (spied, spiedPublisher) = spiedPublisher()
		runBlocking {
			spiedPublisher.reconcile(listOf(project("c", 3), project("b", 2), project("a", 1)))
			spiedPublisher.reconcile(listOf(project("c", 3), project("b", 2), project("a", 1)))
		}
		verify(exactly = 1) { spied.setDynamicShortcuts(any()) }
	}

	@Test
	fun `another source's shortcut is never published again from the copy the launcher returns`() {
		// That copy can lack the icon, so publishing it again would lose it.
		launcherWith(limit = 5, manifest = 0, otherDynamic = 1)
		val (spied, spiedPublisher) = spiedPublisher()
		runBlocking {
			spiedPublisher.reconcile(listOf(project("c", 3), project("b", 2)))
			spiedPublisher.reconcile(listOf(project("a", 4), project("c", 3)))
		}
		verify(exactly = 0) { spied.setDynamicShortcuts(any()) }
		verify(exactly = 0) { spied.addDynamicShortcuts(match { list -> list.any { it.id == "other1" } }) }
		assertThat(allDynamicIds()).containsExactly("puzzle:new", "puzzle:list", id("/p/a"), id("/p/c"), "other1")
	}

	@Test
	fun `a new order of the same projects is published`() {
		reconcile(project("c", 3), project("b", 2), project("a", 1))
		reconcile(project("b", 4), project("c", 3), project("a", 1))
		assertThat(dynamicIds()).containsExactly(id("/p/b"), id("/p/c"), id("/p/a")).inOrder()
	}

	@Test
	fun `a failure of the recent projects flow is swallowed`() {
		val errors = mutableListOf<Throwable>()
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + CoroutineExceptionHandler { _, e -> errors += e })
		val brokenFlow: Flow<List<RecentProject>> = flow { throw IllegalStateException("database is closed") }
		val failing =
			object : RecentProjectRepository by repository {
				override fun observeNewest(limit: Int) = brokenFlow
			}
		AppShortcutPublisher(context, failing, ids, scope) { false }.start()
		assertThat(errors).isEmpty()
	}

	@Test
	fun `an exception from the shortcut API is swallowed`() {
		val failing =
			object : ContextWrapper(context) {
				override fun getSystemService(name: String): Any = throw IllegalStateException("launcher is gone")
			}
		val broken = AppShortcutPublisher(failing, repository, ids, CoroutineScope(Dispatchers.IO))
		runBlocking { broken.reconcile(listOf(project("a", 1))) }
	}

	private val stealthName get() = context.getString(R.string.stealth_app_name)

	private fun pinWithLabel(
		id: String,
		label: String,
		concealed: Boolean = false,
	) {
		shadowOf(manager()).setIsRequestPinShortcutSupported(true)
		val extras = PersistableBundle().apply { putBoolean(AppShortcutPublisher.EXTRA_CONCEALED, concealed) }
		manager().requestPinShortcut(
			ShortcutInfo
				.Builder(context, id)
				.setShortLabel(label)
				.setIntent(Intent("x"))
				.setExtras(extras)
				.build(),
			null,
		)
	}

	@Test
	fun `create project and open project are published first, under the disguise's ids`() {
		reconcile(project("c", 3))
		assertThat(allDynamicIds()).containsExactly("puzzle:new", "puzzle:list", id("/p/c")).inOrder()
		val actions =
			manager()
				.dynamicShortcuts
				.sortedBy { it.rank }
				.take(2)
				.map { it.intent!!.action }
		assertThat(actions).containsExactly(ShortcutRequest.ACTION_CREATE_PROJECT, ShortcutRequest.ACTION_OPEN_PROJECT).inOrder()
	}

	@Test
	fun `every published shortcut belongs to the default launcher alias`() {
		reconcile(project("c", 3), project("b", 2))
		val activities = manager().dynamicShortcuts.map { it.activity?.className }.toSet()
		assertThat(activities).containsExactly(LauncherAliasManager.DEFAULT_ALIAS)
	}

	@Test
	fun `a conceal relabels every pinned copy, disables them, and removes every dynamic shortcut`() {
		launcherWith(limit = 5, manifest = 0, otherDynamic = 1)
		for (i in 1..4) runBlocking { dao.insert(project("p$i", i.toLong())) }
		val (spied, spiedPublisher) = spiedPublisher()
		runBlocking { spiedPublisher.reconcile(listOf(project("p4", 4), project("p3", 3), project("p2", 2))) }
		pin(project("p4", 4))
		pin(project("p1", 1))
		spiedPublisher.conceal()
		verify {
			spied.updateShortcuts(
				match { list ->
					list.map { it.id }.toSet() == setOf(id("/p/p4"), id("/p/p1")) &&
						list.all { it.shortLabel.toString() == stealthName && it.intent?.hasExtra(ShortcutRequest.EXTRA_LOCATION) == false }
				},
			)
		}
		assertThat(disabledPinnedIds()).containsAtLeast(id("/p/p4"), id("/p/p1"))
		assertThat(allDynamicIds()).isEmpty()
	}

	@Test
	fun `a refused relabel still disables and removes`() {
		reconcile(project("a", 1))
		pin(project("a", 1))
		val (_, spiedPublisher) = spiedPublisher(refuseUpdate = true)
		spiedPublisher.conceal()
		assertThat(disabledPinnedIds()).contains(id("/p/a"))
		assertThat(allDynamicIds()).isEmpty()
	}

	@Test
	fun `a quiet conceal logs nothing when the launcher fails`() {
		reconcile(project("a", 1))
		pin(project("a", 1))
		val (_, refusing) =
			spiedPublisher(refuseUpdate = true) {
				every { disableShortcuts(any()) } throws IllegalStateException("no launcher")
				every { removeAllDynamicShortcuts() } throws IllegalStateException("no launcher")
			}
		val (_, throwing) = spiedPublisher { every { updateShortcuts(any()) } throws IllegalStateException("no launcher") }
		val lines = CopyOnWriteArrayList<String>()
		val sink =
			IdeLogRouter.ExternalSink { _, loggerName, message, _ ->
				if (loggerName == AppShortcutPublisher::class.java.name) lines += message
			}
		IdeLogRouter.addSink(sink)
		try {
			refusing.conceal(quiet = true)
			throwing.conceal(quiet = true)
			assertThat(lines).isEmpty()
			// The same failures, not quiet, are logged: every step above did fail.
			refusing.conceal()
			throwing.conceal()
			assertThat(lines)
				.containsExactly(
					"The launcher did not accept the neutral labels for the pinned shortcuts",
					"Could not disable the pinned shortcuts",
					"Could not remove the dynamic shortcuts",
					"Could not relabel the pinned shortcuts",
				).inOrder()
		} finally {
			IdeLogRouter.removeSink(sink)
		}
	}

	@Test
	fun `a reconcile after a conceal publishes nothing`() {
		publisher.conceal()
		reconcile(project("c", 3))
		assertThat(allDynamicIds()).isEmpty()
	}

	@Test
	fun `a start while concealed never reads the recent projects and conceals`() {
		reconcile(project("c", 3))
		concealedState = true
		var reads = 0
		val counting =
			object : RecentProjectRepository by repository {
				override fun observeNewest(limit: Int): Flow<List<RecentProject>> {
					reads++
					return repository.observeNewest(limit)
				}

				override suspend fun allLocations(): Set<String> {
					reads++
					return repository.allLocations()
				}
			}
		AppShortcutPublisher(context, counting, ids, scope) { concealedState }.start()
		waitUntil { allDynamicIds().isEmpty() }
		assertThat(allDynamicIds()).isEmpty()
		assertThat(reads).isEqualTo(0)
	}

	@Test
	fun `a reveal gives concealed pins their names back, or a generic label once their project is gone`() {
		for (i in 1..4) runBlocking { dao.insert(project("p$i", i.toLong())) }
		runBlocking { dao.insert(RecentProject(name = "Named", createdAt = "1", location = "/p/folder", lastModified = "0")) }
		pinWithLabel(id("/p/p1"), stealthName, concealed = true)
		pinWithLabel(id("/p/folder"), stealthName, concealed = true)
		pinWithLabel(id("/p/gone"), stealthName, concealed = true)
		pinWithLabel(id("/p/never"), "Never concealed")
		val (spied, spiedPublisher) = spiedPublisher()
		spiedPublisher.reveal()
		verify(timeout = 5_000) {
			spied.updateShortcuts(
				match { list ->
					list.associate { it.id to it.shortLabel.toString() } ==
						mapOf(
							id("/p/p1") to "p1",
							// The label the menu showed, the project's name, not its folder's.
							id("/p/folder") to "Named",
							id("/p/gone") to context.getString(R.string.shortcut_project_unavailable),
						) &&
						list.single { it.id == id("/p/p1") }.intent?.getStringExtra(ShortcutRequest.EXTRA_LOCATION) == "/p/p1" &&
						list.single { it.id == id("/p/gone") }.intent?.hasExtra(ShortcutRequest.EXTRA_LOCATION) == false &&
						list.none { it.extras?.getBoolean(AppShortcutPublisher.EXTRA_CONCEALED) == true }
				},
			)
		}
		waitUntil { id("/p/gone") in disabledPinnedIds() }
		assertThat(disabledPinnedIds()).contains(id("/p/gone"))
		assertThat(disabledPinnedIds()).doesNotContain(id("/p/p1"))
	}

	@Test
	fun `a project named like the disguise is not taken for a concealed pin`() {
		for (i in 1..4) runBlocking { dao.insert(project("p$i", i.toLong())) }
		pinWithLabel(id("/p/p1"), stealthName)
		val (spied, spiedPublisher) = spiedPublisher()
		runBlocking { spiedPublisher.reconcile(listOf(project("p4", 4), project("p3", 3), project("p2", 2))) }
		verify(exactly = 0) { spied.updateShortcuts(any()) }
	}

	@Test
	fun `a start after a conceal does not undo it, only a reveal does`() {
		runBlocking { dao.insert(project("c", 3)) }
		publisher.conceal()
		publisher.start()
		Thread.sleep(300)
		assertThat(allDynamicIds()).isEmpty()
		publisher.reveal()
		waitUntil { allDynamicIds().size == 3 }
		assertThat(allDynamicIds()).hasSize(3)
	}

	@Test
	fun `a cold start while hidden does nothing when no shortcut shows`() {
		concealedState = true
		val (spied, spiedPublisher) = spiedPublisher()
		spiedPublisher.start()
		Thread.sleep(300)
		verify(exactly = 0) { spied.removeAllDynamicShortcuts() }
	}

	@Test
	fun `a cold start while hidden retries a pin whose relabel was refused`() {
		// A disabled pin that never got the concealed mark: Robolectric's shadow cannot show a disabled pin
		// (its pinned copies always read as enabled), so the launcher's answer is stubbed.
		val refused =
			mockk<ShortcutInfo> {
				every { id } returns id("/p/a")
				every { isEnabled } returns false
				every { extras } returns null
			}
		concealedState = true
		val (spied, spiedPublisher) = spiedPublisher()
		every { spied.pinnedShortcuts } returns listOf(refused)
		every { spied.dynamicShortcuts } returns emptyList()
		spiedPublisher.start()
		verify(timeout = 5_000) { spied.updateShortcuts(match { list -> list.any { it.id == id("/p/a") } }) }
	}

	@Test
	fun `a reveal publishes the menu again`() {
		runBlocking { dao.insert(project("c", 3)) }
		publisher.conceal()
		assertThat(allDynamicIds()).isEmpty()
		publisher.reveal()
		waitUntil { allDynamicIds().size == 3 }
		assertThat(allDynamicIds()).containsExactly("puzzle:new", "puzzle:list", id("/p/c")).inOrder()
	}

	@Test
	fun `a lost key disables the old pins and publishes the projects under new ids`() {
		runBlocking { dao.insert(project("a", 1)) }
		reconcile(project("a", 1))
		pin(project("a", 1))
		val oldId = id("/p/a")

		// What a wipe of the key file leaves: a new key, so new ids for the same projects.
		ids = ShortcutIds(tmp.newFolder("newkey").resolve(ShortcutIds.KEY_FILE_NAME))
		publisher = AppShortcutPublisher(context, repository, ids, scope) { concealedState }
		reconcile(project("a", 1))

		assertThat(disabledPinnedIds()).contains(oldId)
		assertThat(dynamicIds()).containsExactly(id("/p/a"))
		assertThat(id("/p/a")).isNotEqualTo(oldId)
	}

	@Test
	fun `no shortcut id carries the project's path`() {
		runBlocking { dao.insert(project("secret", 1)) }
		pin(project("secret", 1))
		reconcile(project("secret", 1))

		val all = (manager().dynamicShortcuts + manager().pinnedShortcuts).map { it.id }
		assertThat(all).isNotEmpty()
		assertThat(all.filter { "secret" in it || "/p/" in it }).isEmpty()
		assertThat(all.filter { it !in AppShortcutPublisher.FIXED_IDS }.all { it.matches(Regex("quote:[0-9a-f]{16}")) }).isTrue()
	}

	@Test
	fun `the newest query orders by last modified, limits, and emits again on a write`() {
		runBlocking {
			for (i in 1..4) dao.insert(project("p$i", i.toLong()))
			assertThat(dao.observeNewest(3).first().map { it.name }).containsExactly("p4", "p3", "p2").inOrder()
			val next =
				withTimeout(5_000) {
					val flow = dao.observeNewest(3)
					dao.insert(project("p5", 5))
					flow.first { list -> list.firstOrNull()?.name == "p5" }
				}
			assertThat(next.map { it.name }).containsExactly("p5", "p4", "p3").inOrder()
		}
	}
}
