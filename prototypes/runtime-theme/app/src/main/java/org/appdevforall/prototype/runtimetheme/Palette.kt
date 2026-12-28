package org.appdevforall.prototype.runtimetheme

/** A theme as data. BUILT_IN mirrors res/values/colors.xml, so a reset can be checked too. */
enum class Palette(
	val label: String,
	val primary: Int,
	val onPrimary: Int,
	val surface: Int,
	val onSurface: Int,
) {
	BUILT_IN("Built-in", 0xff555555.toInt(), 0xffffffff.toInt(), 0xffffffff.toInt(), 0xff1b1b1f.toInt()),
	OCEAN("Ocean", 0xff00695c.toInt(), 0xffffffff.toInt(), 0xffe0f2f1.toInt(), 0xff002b25.toInt()),
	NIGHT("Night", 0xffffb300.toInt(), 0xff201400.toInt(), 0xff121212.toInt(), 0xfff5f5f5.toInt()),
	;

	fun overrides(): Map<Int, Int> =
		mapOf(
			R.color.p_primary to primary,
			R.color.p_on_primary to onPrimary,
			R.color.p_surface to surface,
			R.color.p_on_surface to onSurface,
		)
}
