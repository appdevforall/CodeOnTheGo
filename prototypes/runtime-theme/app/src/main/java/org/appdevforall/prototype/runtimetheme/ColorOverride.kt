package org.appdevforall.prototype.runtimetheme

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import android.content.res.loader.ResourcesLoader
import android.content.res.loader.ResourcesProvider
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.annotation.RequiresApi
import androidx.core.content.res.ResourcesCompat
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

enum class Method(
	val label: String,
) {
	APPEND("1. Append (addAssetPath)"),
	APPEND_SPECIFIC("2. Append, more specific config"),
	REPLACE("3. Specific config, replaceable"),
	LOADER("4. ResourcesLoader (Android 11+)"),
}

@SuppressLint("DiscouragedPrivateApi", "PrivateApi")
object ColorOverride {
	private const val PREFIX = "theme-"
	private var generation = 0
	private var loader: ResourcesLoader? = null

	fun apply(
		context: Context,
		method: Method,
		palette: Palette,
	) {
		if (method == Method.LOADER) {
			check(Build.VERSION.SDK_INT >= 30) { "needs Android 11" }
			applyLoader(context, palette)
			return
		}
		val assets = context.resources.assets
		// BUILT_IN is "no override": only REPLACE can take an earlier package out again.
		if (palette == Palette.BUILT_IN) {
			if (method == Method.REPLACE) replace(assets, null)
		} else {
			// Android 9/10 keep the first of two equal configs, so ours must be more specific.
			val sdk = if (method == Method.APPEND) 0 else 28
			val table = ColorTable.create(context.resources, palette.overrides(), sdk)
			val apk = writeApk(context, table)
			if (method == Method.REPLACE) replace(assets, apk) else append(assets, apk)
		}
		flushCaches(context.resources)
	}

	/**
	 * A color or drawable cached before the swap keeps its old value. Android 9 does not notice
	 * that the assets changed, so report a font-scale change, which empties every cache.
	 */
	@Suppress("DEPRECATION")
	private fun flushCaches(resources: Resources) {
		val real = Configuration(resources.configuration)
		val other = Configuration(real).apply { fontScale = real.fontScale + 0.01f }
		resources.updateConfiguration(other, resources.displayMetrics)
		resources.updateConfiguration(real, resources.displayMetrics)
		flushLibraryCache()
	}

	/**
	 * AndroidX caches color state lists by theme. From Android 13 a recreated screen's theme
	 * equals the old one, so it gets the old colors. Its clearCachesForTheme takes one theme,
	 * and Material wraps views in themes of their own, so empty the whole cache.
	 */
	private fun flushLibraryCache() {
		val field = ResourcesCompat::class.java.getDeclaredField("sColorStateCaches")
		field.isAccessible = true
		val cache = field.get(null) as MutableMap<*, *>
		val lock = ResourcesCompat::class.java.getDeclaredField("sColorStateCacheLock")
		lock.isAccessible = true
		synchronized(lock.get(null)!!) { cache.clear() }
	}

	private fun writeApk(
		context: Context,
		table: ByteArray,
	): File {
		val dir = File(context.cacheDir, "themes").apply { mkdirs() }
		// A mounted file must not be rewritten, so every apply gets a new name.
		val file = File(dir, "$PREFIX${android.os.Process.myPid()}-${generation++}.apk")
		ZipOutputStream(file.outputStream()).use { zip ->
			val entry = ZipEntry("resources.arsc")
			entry.method = ZipEntry.STORED
			entry.size = table.size.toLong()
			entry.crc = CRC32().apply { update(table) }.value
			zip.putNextEntry(entry)
			zip.write(table)
			zip.closeEntry()
		}
		return file
	}

	private fun append(
		assets: AssetManager,
		apk: File,
	) {
		val add = AssetManager::class.java.getDeclaredMethod("addAssetPath", String::class.java)
		add.isAccessible = true
		check(add.invoke(assets, apk.path) as Int != 0) { "addAssetPath rejected the package" }
	}

	/**
	 * Drops our earlier package and adds the new one last. Last, because a package's position
	 * is its cookie: moving the app's own package would break string lookups.
	 */
	private fun replace(
		assets: AssetManager,
		apk: File?,
	) {
		val apkAssetsClass = Class.forName("android.content.res.ApkAssets")
		val getAll = AssetManager::class.java.getDeclaredMethod("getApkAssets")
		val getPath = apkAssetsClass.getDeclaredMethod("getAssetPath")
		val current = getAll.invoke(assets) as Array<*>
		val kept = current.filterNot { File(getPath.invoke(it) as String).name.startsWith(PREFIX) }
		val added =
			apk?.let { apkAssetsClass.getDeclaredMethod("loadFromPath", String::class.java).invoke(null, it.path) }
		val next = kept + listOfNotNull(added)
		val array = java.lang.reflect.Array.newInstance(apkAssetsClass, next.size)
		next.forEachIndexed { i, item -> java.lang.reflect.Array.set(array, i, item) }
		val set = AssetManager::class.java.getDeclaredMethod("setApkAssets", array.javaClass, Boolean::class.javaPrimitiveType)
		set.invoke(assets, array, true)
	}

	@RequiresApi(30)
	private fun applyLoader(
		context: Context,
		palette: Palette,
	) {
		val current = loader ?: ResourcesLoader().also { loader = it }
		context.resources.addLoaders(current)
		if (palette == Palette.BUILT_IN) {
			current.clearProviders()
			flushCaches(context.resources)
			return
		}
		val file = File(context.cacheDir, "theme.arsc")
		file.delete()
		file.writeBytes(ColorTable.create(context.resources, palette.overrides()))
		ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
			current.providers = listOf(ResourcesProvider.loadFromTable(fd, null))
		}
		flushCaches(context.resources)
	}
}
