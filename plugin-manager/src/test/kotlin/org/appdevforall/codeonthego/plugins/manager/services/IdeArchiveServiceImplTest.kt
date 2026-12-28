package org.appdevforall.codeonthego.plugins.manager.services

import org.appdevforall.codeonthego.plugins.PluginPermission
import org.appdevforall.codeonthego.plugins.services.ArchiveFormat
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class IdeArchiveServiceImplTest {
	@get:Rule
	val folder = TemporaryFolder()

	@Test
	fun `unpacking a tar xz deletes stale temporary archives, but no other archive beside the destination`() {
		val stale = File.createTempFile("cogo-extract-", ".tar.xz", folder.root)
		folder.newFile("archive-backup.tar.xz")
		folder.newFile("archive2024.tar.xz")
		val destination = File(folder.root, "destination")
		val service =
			IdeArchiveServiceImpl(
				pluginId = "test",
				permissions = setOf(PluginPermission.IDE_ENVIRONMENT_WRITE),
				pathValidator =
					object : IdeFileServiceImpl.PathValidator {
						override fun isPathAllowed(path: File) = path == destination

						override fun getAllowedPaths() = listOf(destination.path)
					},
			)

		// Fails here, since the phone's tar is missing. The cleanup runs before that.
		service.extract("".byteInputStream(), ArchiveFormat.TAR_XZ, destination)

		assertEquals(false, stale.exists())
		assertEquals(setOf("archive-backup.tar.xz", "archive2024.tar.xz", "destination"), folder.root.list()!!.toSet())
	}
}
