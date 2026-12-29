package org.appdevforall.codeonthego.assets

import android.content.Context
import com.aayushatharva.brotli4j.Brotli4jLoader
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.adfa.constants.GRADLE_DISTRIBUTION_ARCHIVE_NAME
import org.adfa.constants.GRADLE_DISTRIBUTION_NAME
import org.adfa.constants.GRADLE_LINKED_JARS_FILE
import org.adfa.constants.LOCAL_MAVEN_REPO_ARCHIVE_ZIP_NAME
import org.appdevforall.codeonthego.app.configuration.CpuArch
import org.appdevforall.codeonthego.app.configuration.IDEBuildConfigProvider
import org.appdevforall.codeonthego.assets.AssetsInstallationHelper.Result.Failure
import org.appdevforall.codeonthego.indexing.jvm.PrebuiltLibraries
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.Environment
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AssetsInstallationHelperTest {
	@get:Rule
	val temp = TemporaryFolder()

	private val ctx: Context = mockk(relaxed = true)
	private val helper = AssetsInstallationHelper

	@Before
	fun setup() {
		// Load the brotli native for real before anything here mocks Brotli4jLoader. brotli4j caches
		// its availability in a static field, so a JVM whose first sight of that class is a mocked
		// one keeps a "never loaded" state -- and a later *real* ensureAvailability(), which
		// BrotliDictionaryDecodeTest does in @BeforeClass, then throws UnsatisfiedLinkError even
		// after unmockkAll(). Only UnsatisfiedLinkError is absorbed -- that is what the loader raises
		// when there is no native for this host, which is a legitimate configuration (see
		// brotli4jNativeForHost) -- so any other setup failure here still surfaces.
		try {
			Brotli4jLoader.ensureAvailability()
		} catch (e: UnsatisfiedLinkError) {
			println("brotli native unavailable on this host, continuing: ${e.message}")
		}

		mockkObject(helper)
		every {
			helper["checkStorageAccessibility"](any<Context>(), any<AssetsInstallerProgressConsumer>())
		} returns null
	}

	@After
	fun tearDown() {
		unmockkAll()
	}

	private fun assertMissingAssetFailure(result: AssetsInstallationHelper.Result): Failure {
		assertTrue("Expected Result.Failure", result is Failure)
		val failure = result as Failure
		assertTrue(
			"Expected MissingAssetsEntryException as cause",
			failure.cause is MissingAssetsEntryException,
		)
		assertTrue(
			"Expected FileNotFoundException as root cause",
			(failure.cause?.cause) is FileNotFoundException,
		)
		return failure
	}

	@Test
	fun `install with missing asset skips glitchtip`() =
		runBlocking {
			coEvery {
				helper["doInstall"](any<Context>(), any<AssetsInstallerProgressConsumer>())
			} throws FileNotFoundException("data/common/gradle.zip.br")

			val failure = assertMissingAssetFailure(helper.install(ctx))

			assertFalse("Should skip GlitchTip report", failure.shouldReportToGlitchTip)
		}

	@Test
	fun `install with missing split assets zip names the file and folder`() =
		runBlocking {
			every {
				ctx.getString(R.string.err_missing_split_assets_zip, *anyVararg())
			} returns "split zip missing"
			coEvery {
				helper["doInstall"](any<Context>(), any<AssetsInstallerProgressConsumer>())
			} throws MissingSplitAssetsZipException(File("/sdcard/Download/assets-arm64-v8a.zip"))

			val failure = assertMissingAssetFailure(helper.install(ctx))

			assertEquals("split zip missing", failure.errorMessage)
			assertFalse("Should skip GlitchTip report", failure.shouldReportToGlitchTip)
			verify {
				ctx.getString(R.string.err_missing_split_assets_zip, "assets-arm64-v8a.zip", "/sdcard/Download", any())
			}
		}

	@Test
	fun `install reports Failure when doInstall's own preInstall catch block swallows an exception`() =
		runBlocking {
			// Unlike the test above (which mocks doInstall itself to throw, bypassing its
			// internal try/catch entirely), this lets the real doInstall() run and only
			// stubs the underlying installer's preInstall, so it actually exercises the
			// catch-then-rethrow path inside doInstall -- the path ADFA-5037 found silently
			// swallowing failures by returning a Result.Failure value instead of throwing,
			// which runCatching in install() can't observe.
			//
			// This relies on AssetsInstaller.CURRENT_INSTALLER resolving to SplitAssetsInstaller,
			// which only holds for debug builds (see AssetsInstaller.kt's USE_BUNDLED_ASSETS).
			// Run via :app:testV8DebugUnitTest, which satisfies that -- a bare aggregate `test`
			// task fanning out to other build variants would silently bypass this stub instead
			// of exercising the intended code path.
			mockkObject(IDEBuildConfigProvider.Companion)
			mockkStatic(Brotli4jLoader::class)
			mockkObject(SplitAssetsInstaller)

			// doInstall() looks up the build's CpuArch before reaching preInstall; the
			// real IDEBuildConfigProviderImpl needs a live BaseApplication instance to
			// do that, which isn't available in this unit test, so stub it directly.
			val buildConfigProvider = mockk<IDEBuildConfigProvider>(relaxed = true)
			every { buildConfigProvider.cpuArch } returns CpuArch.AARCH64
			every { IDEBuildConfigProvider.getInstance() } returns buildConfigProvider

			// doInstall() also loads the Brotli native library before reaching
			// preInstall; it isn't available in this unit test either.
			every { Brotli4jLoader.ensureAvailability() } just Runs

			val stagingDirSlot = slot<Path>()
			coEvery {
				SplitAssetsInstaller.preInstall(any(), capture(stagingDirSlot))
			} throws FileNotFoundException("assets-arm64-v8a.zip")

			// Stubbed (rather than left to call the real implementation) because the
			// real postInstall() chmods paths under Environment.BUILD_TOOLS_DIR, which
			// requires Environment.init() -- unrelated to what this test verifies.
			coEvery {
				SplitAssetsInstaller.postInstall(any(), any())
			} just Runs

			assertMissingAssetFailure(helper.install(ctx))

			// A preInstall failure must not skip the symmetric cleanup that a
			// successful install would get: postInstall() (closes installer
			// resources) and deleting the staging directory.
			coVerify(exactly = 1) { SplitAssetsInstaller.postInstall(any(), any()) }
			assertFalse(
				"Expected staging directory to be deleted even though preInstall failed",
				Files.exists(stagingDirSlot.captured),
			)
		}

	/**
	 * Runs the real doInstall() on a Gradle that leaves out one jar. The library arrives last, so a link
	 * step that does not wait for it fails.
	 */
	private fun installLinkedGradle(
		root: File,
		libraryHasJar: Boolean,
	): AssetsInstallationHelper.Result {
		mockkObject(IDEBuildConfigProvider.Companion)
		mockkStatic(Brotli4jLoader::class)
		mockkObject(SplitAssetsInstaller)
		mockkObject(PrebuiltLibraries.Companion)
		val buildConfigProvider = mockk<IDEBuildConfigProvider>(relaxed = true)
		every { buildConfigProvider.cpuArch } returns CpuArch.AARCH64
		every { IDEBuildConfigProvider.getInstance() } returns buildConfigProvider
		every { Brotli4jLoader.ensureAvailability() } just Runs
		every { PrebuiltLibraries.fromAssets(any()) } returns null
		coEvery { SplitAssetsInstaller.preInstall(any(), any()) } just Runs
		coEvery { SplitAssetsInstaller.postInstall(any(), any()) } just Runs
		every { SplitAssetsInstaller.listBundledAddons(any()) } returns emptyList()
		every { SplitAssetsInstaller.installedAddons() } returns emptyList()
		every { ctx.filesDir } returns root
		coEvery { SplitAssetsInstaller.doInstall(any(), any(), any(), any()) } just Runs
		coEvery { SplitAssetsInstaller.doInstall(any(), any(), any(), GRADLE_DISTRIBUTION_ARCHIVE_NAME) } answers {
			File(root, "gradle-dists/$GRADLE_DISTRIBUTION_NAME").mkdirs()
			File(root, "gradle-dists/$GRADLE_DISTRIBUTION_NAME/$GRADLE_LINKED_JARS_FILE")
				.writeText("lib/asm.jar asm.jar ${"0".repeat(64)}")
		}
		coEvery { SplitAssetsInstaller.doInstall(any(), any(), any(), LOCAL_MAVEN_REPO_ARCHIVE_ZIP_NAME) } coAnswers {
			delay(100)
			File(root, "localMvnRepository").mkdirs()
			if (libraryHasJar) File(root, "localMvnRepository/asm.jar").writeText("asm")
		}

		val originalGradleDists: File? = Environment.GRADLE_DISTS
		val originalLocalMavenDir: File? = Environment.LOCAL_MAVEN_DIR
		Environment.GRADLE_DISTS = File(root, "gradle-dists")
		Environment.LOCAL_MAVEN_DIR = File(root, "localMvnRepository")
		try {
			return runBlocking { helper.install(ctx) }
		} finally {
			Environment.GRADLE_DISTS = originalGradleDists
			Environment.LOCAL_MAVEN_DIR = originalLocalMavenDir
		}
	}

	@Test
	fun `install links the Gradle jars once the library is there`() {
		val result = installLinkedGradle(temp.root, libraryHasJar = true)

		assertEquals(AssetsInstallationHelper.Result.Success, result)
		assertEquals("asm", File(temp.root, "gradle-dists/$GRADLE_DISTRIBUTION_NAME/lib/asm.jar").readText())
	}

	@Test
	fun `install fails when the library lacks a Gradle jar`() {
		assertMissingAssetFailure(installLinkedGradle(temp.root, libraryHasJar = false))
	}

	@Test
	fun `running out of memory building the symbol index does not fail the installation`() =
		runBlocking {
			mockkObject(PrebuiltLibraries.Companion)
			every { PrebuiltLibraries.fromAssets(any()) } throws OutOfMemoryError("test")
			val status = mutableMapOf<String, String>()

			helper.buildPrebuiltSymbolIndex(ctx, status)

			assertEquals("FINISHED", status[PrebuiltLibraries.ASSET_DIR])
		}

	@Test
	fun `extractZipToDir creates parent directories for nested entries with no directory entries`() {
		val destDir = Files.createTempDirectory("extract-zip-to-dir-test")
		try {
			val content = "test notice content"
			val zipBytes =
				ByteArrayOutputStream().use { baos ->
					ZipOutputStream(baos).use { zos ->
						// No directory entries, matching how android-sdk.zip is packaged.
						zos.putNextEntry(ZipEntry("build-tools/35.0.0/NOTICE.txt"))
						zos.write(content.toByteArray())
						zos.closeEntry()
					}
					baos.toByteArray()
				}

			AssetsInstallationHelper.extractZipToDir(ByteArrayInputStream(zipBytes), destDir)

			val extracted = destDir.resolve("build-tools/35.0.0/NOTICE.txt")
			assertTrue("Expected extracted file to exist", Files.exists(extracted))
			assertEquals(content, String(Files.readAllBytes(extracted)))
		} finally {
			destDir.toFile().deleteRecursively()
		}
	}

	@Test
	fun `extractZipToDir rejects a file entry whose pre-existing symlinked grandparent escapes destDir`() {
		val destDir = Files.createTempDirectory("extract-zip-to-dir-test")
		val outsideDir = Files.createTempDirectory("extract-zip-to-dir-outside")
		try {
			Files.createSymbolicLink(destDir.resolve("linked"), outsideDir)

			val content = "escaping content"
			val zipBytes =
				ByteArrayOutputStream().use { baos ->
					ZipOutputStream(baos).use { zos ->
						// Two levels below the symlink ("linked/sub/nested.txt", no directory
						// entries), not one. The depth used to decide which guard caught it, back
						// when containment was re-checked with toRealPath() after
						// createDirectories() had already run: one level down, createDirectories()
						// threw FileAlreadyExistsException on the symlink before that check was
						// reached. ADFA-5257 moved containment ahead of every mkdir, so both
						// depths are now refused by ContainedPathResolver with nothing created.
						// Kept at two levels because that is the case a lexical check alone lets
						// through -- "linked/sub/nested.txt" has no ".." and does start with
						// destDir, so only resolving "linked" to its real path catches it.
						zos.putNextEntry(ZipEntry("linked/sub/nested.txt"))
						zos.write(content.toByteArray())
						zos.closeEntry()
					}
					baos.toByteArray()
				}

			val thrown =
				assertThrows(IllegalStateException::class.java) {
					AssetsInstallationHelper.extractZipToDir(ByteArrayInputStream(zipBytes), destDir)
				}
			// The symlink sits at an *ancestor*, not at the entry's own target: this is an escape,
			// and the message must say so -- distinct from the refusal over a symlink at the target.
			assertTrue(
				"expected an escape message, got: ${thrown.message}",
				thrown.message!!.contains("escapes the target dir"),
			)
		} finally {
			outsideDir.deleteRecursivelyWithoutFollowingLinks()
			destDir.deleteRecursivelyWithoutFollowingLinks()
		}
	}

	// Deletes a directory tree without following symlinks it contains, unlike
	// File.deleteRecursively(). Files.walkFileTree() doesn't follow symlinks unless
	// FileVisitOption.FOLLOW_LINKS is passed (it isn't here), so a symlink is visited
	// as a leaf via visitFile() -- deleting it unlinks the link itself, never the
	// target it points to. Needed because the symlink test above symlinks out of destDir.
	private fun Path.deleteRecursivelyWithoutFollowingLinks() {
		Files.walkFileTree(
			this,
			object : SimpleFileVisitor<Path>() {
				override fun visitFile(
					file: Path,
					attrs: BasicFileAttributes,
				): FileVisitResult {
					Files.delete(file)
					return FileVisitResult.CONTINUE
				}

				override fun postVisitDirectory(
					dir: Path,
					exc: IOException?,
				): FileVisitResult {
					Files.delete(dir)
					return FileVisitResult.CONTINUE
				}
			},
		)
	}
}
