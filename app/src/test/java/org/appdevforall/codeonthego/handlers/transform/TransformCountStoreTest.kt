package org.appdevforall.codeonthego.handlers.transform

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class TransformCountStoreTest {
	@TempDir
	lateinit var dir: File

	private val file: File get() = File(dir, ".cg/${TransformCountStore.FILE_NAME}")

	private companion object {
		const val BUILD_KEY = "build :app:assembleDebug"
	}

	private fun store() = TransformCountStore(file)

	@Test
	fun `sync and build keep their own counts`() {
		assertThat(store().expectedTotal(BUILD_KEY)).isNull()
		assertThat(store().record("sync", 406)).isTrue()
		assertThat(store().record(BUILD_KEY, 871)).isTrue()
		assertThat(store().expectedTotal("sync")).isEqualTo(406)
		assertThat(store().expectedTotal(BUILD_KEY)).isEqualTo(871)
		assertThat(file.readText()).isEqualTo("""{"build :app:assembleDebug":871,"sync":406}""")
	}

	@Test
	fun `a run under 20 transforms is not stored`() {
		assertThat(store().record(BUILD_KEY, 19)).isFalse()
		assertThat(file.exists()).isFalse()
		assertThat(store().record(BUILD_KEY, 20)).isTrue()
	}

	@Test
	fun `a run under half the stored count does not replace it`() {
		store().record(BUILD_KEY, 871)
		assertThat(store().record(BUILD_KEY, 435)).isFalse()
		assertThat(store().expectedTotal(BUILD_KEY)).isEqualTo(871)
		// Half or more lowers the total only on the second such run in a row.
		assertThat(store().record(BUILD_KEY, 436)).isFalse()
		assertThat(store().record(BUILD_KEY, 436)).isTrue()
		assertThat(store().expectedTotal(BUILD_KEY)).isEqualTo(436)
	}

	@Test
	fun `a partial run after a cancelled one keeps the true total`() {
		// The first full build was cancelled at 60%; the next one transforms the other 40% and a little more.
		store().record(BUILD_KEY, 871)
		assertThat(store().record(BUILD_KEY, 500)).isFalse()
		assertThat(store().expectedTotal(BUILD_KEY)).isEqualTo(871)
	}

	@Test
	fun `a project that really shrank lowers its total on the second lower run`() {
		store().record(BUILD_KEY, 871)
		assertThat(store().record(BUILD_KEY, 500)).isFalse()
		assertThat(store().record(BUILD_KEY, 480)).isTrue()
		// The larger of the two lower runs, since either may have missed a few transforms.
		assertThat(store().expectedTotal(BUILD_KEY)).isEqualTo(500)
		assertThat(store().expectedTotal("sync")).isNull()
	}

	@Test
	fun `a full run between two lower runs keeps the true total`() {
		store().record(BUILD_KEY, 871)
		store().record(BUILD_KEY, 500)
		// The total is unchanged, but the lower run waiting for a second is forgotten.
		assertThat(store().record(BUILD_KEY, 871)).isFalse()
		assertThat(store().record(BUILD_KEY, 500)).isFalse()
		assertThat(store().expectedTotal(BUILD_KEY)).isEqualTo(871)
	}

	@Test
	fun `a lower run of one key does not count toward another`() {
		store().record(BUILD_KEY, 871)
		store().record("sync", 406)
		store().record("sync", 300)
		assertThat(store().record(BUILD_KEY, 500)).isFalse()
		assertThat(store().expectedTotal(BUILD_KEY)).isEqualTo(871)
	}

	@Test
	fun `a corrupt file or value is ignored, then replaced`() {
		file.parentFile!!.mkdirs()
		file.writeText("""{"build :app:assembleDebug":"many","sync":-3}""")
		assertThat(store().expectedTotal(BUILD_KEY)).isNull()
		assertThat(store().expectedTotal("sync")).isNull()
		file.writeText("{not json")
		assertThat(store().expectedTotal(BUILD_KEY)).isNull()
		assertThat(store().record(BUILD_KEY, 25)).isTrue()
		assertThat(store().expectedTotal(BUILD_KEY)).isEqualTo(25)
	}

	@Test
	fun `a failed write leaves the stored totals as they were`() {
		assertThat(store().record(BUILD_KEY, 871)).isTrue()
		// A directory where the temp file goes makes the write fail before the stored file is touched.
		File(file.path + ".tmp").mkdirs()
		assertThat(store().record(BUILD_KEY, 900)).isFalse()
		assertThat(store().expectedTotal(BUILD_KEY)).isEqualTo(871)
	}

	@Test
	fun `different task sets keep separate totals`() {
		val debug = TransformCountStore.keyFor(TransformRunKind.BUILD, listOf(":app:assembleDebug"))
		val release = TransformCountStore.keyFor(TransformRunKind.BUILD, listOf(":app:assembleRelease"))
		assertThat(debug).isNotEqualTo(release)
		assertThat(TransformCountStore.keyFor(TransformRunKind.BUILD, listOf("b", "a", "a")))
			.isEqualTo(TransformCountStore.keyFor(TransformRunKind.BUILD, listOf("a", "b")))
		assertThat(TransformCountStore.keyFor(TransformRunKind.SYNC, listOf("ignored"))).isEqualTo("sync")
		store().record(debug, 871)
		store().record(release, 300)
		assertThat(store().expectedTotal(debug)).isEqualTo(871)
		assertThat(store().expectedTotal(release)).isEqualTo(300)
	}
}
