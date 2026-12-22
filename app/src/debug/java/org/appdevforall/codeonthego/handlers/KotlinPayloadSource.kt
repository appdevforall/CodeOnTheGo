package org.appdevforall.codeonthego.handlers

import dalvik.system.DexClassLoader
import io.sentry.Sentry
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.lsp.kotlin.KotlinPayload
import org.appdevforall.codeonthego.lsp.kotlin.payload.KotlinPayloadFiles
import org.appdevforall.codeonthego.lsp.kotlin.payload.KotlinPayloadProblem
import org.appdevforall.codeonthego.lsp.kotlin.payload.LoadedKotlinPayload
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.utils.VMUtils
import org.appdevforall.codeonthego.utils.flashError
import org.slf4j.LoggerFactory
import java.io.File

/**
 * Debug builds carry no Kotlin compiler (ADR 0020). It loads, on first use, through one class loader from
 * two files: the stable part from `assets-<arch>.zip` (or a copy in Download) and the volatile part, which
 * this APK carries under [ASSET_DIR]. Nothing here touches a file until the language server first asks.
 */
internal object KotlinPayloadSource {
	private const val ASSET_DIR = "data/common/kotlin-payload"
	private const val IMPL = "org.appdevforall.codeonthego.lsp.kotlin.KotlinPayloadImpl"
	private val logger = LoggerFactory.getLogger("KotlinPayload")

	private val files by lazy {
		val context = BaseApplication.baseInstance

		fun key(name: String) = context.assets.open("$ASSET_DIR/$name").use { it.readBytes().decodeToString().trim() }
		KotlinPayloadFiles(
			dir = File(context.filesDir, "kotlin-payload"),
			volatileAsset = { context.assets.open("$ASSET_DIR/volatile.jar") },
			stableKey = key("stable.key"),
			volatileKey = key("volatile.key"),
			downloadDir = Environment.DOWNLOAD_DIR,
			assetsZip = Environment.SPLIT_ASSETS_ZIP,
		)
	}

	// One per process: the registry builds a new KotlinLanguageServer at each project open, and a second
	// instance would build a second class loader over the same files and forget an earlier failure.
	private val instance by lazy {
		LoadedKotlinPayload(
			install = { files.install() },
			load = ::load,
			notify = ::notify,
			onLoadFailed = { _, e ->
				files.discard()
				Sentry.captureException(e)
			},
		)
	}

	fun payload(): KotlinPayload = instance

	private fun load(installed: KotlinPayloadFiles.Installed): LoadedKotlinPayload.Loaded {
		// Parent-first: the shim, the models, the stdlib and the rest resolve to the app's own classes,
		// so the KotlinPayload interface is the one the server holds.
		val loader =
			DexClassLoader(
				listOf(installed.stable, installed.volatile).joinToString(File.pathSeparator) { it.absolutePath },
				null,
				null,
				KotlinPayload::class.java.classLoader,
			)
		val payload = Class.forName(IMPL, true, loader).getField("INSTANCE").get(null) as KotlinPayload
		// The compiler reads its plugin XML from this root, which was the APK before.
		return LoadedKotlinPayload.Loaded(payload, installed.stable.toPath())
	}

	private fun notify(problem: KotlinPayloadProblem) {
		val context = BaseApplication.baseInstance
		val zip = Environment.SPLIT_ASSETS_ZIP.name
		val download = Environment.DOWNLOAD_DIR.absolutePath
		val message =
			when (problem) {
				KotlinPayloadProblem.Missing -> context.getString(R.string.kotlin_payload_missing, zip, download)
				is KotlinPayloadProblem.Mismatch -> context.getString(R.string.kotlin_payload_mismatch, zip, download)
				is KotlinPayloadProblem.CopyFailed -> context.getString(R.string.kotlin_payload_copy_failed)
				is KotlinPayloadProblem.LoadFailed -> context.getString(R.string.kotlin_payload_load_failed)
			}
		logger.warn("{}: {}", problem, message)
		// An indefinite banner would cover what an instrumented test asserts on.
		if (!VMUtils.isInstrumentedTest) {
			flashError(message)
		}
	}
}
