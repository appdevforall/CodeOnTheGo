package org.appdevforall.codeonthego.security

import android.content.Context
import android.view.MotionEvent
import com.google.common.truth.Truth.assertWithMessage
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

/**
 * How often Instant Wipe's circle fires on simulated strokes, both ways: circles as a hand draws them
 * without looking must fire, and pans and wandering strokes must not. Every stroke comes from a fixed
 * seed, so the rates are the same on each run. A missed circle is as bad as a false one: a change to the
 * detector must keep both lists.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class CircleGestureRatesTest {
	private val context: Context = RuntimeEnvironment.getApplication()
	private val width = 1080.0
	private val height = 2300.0
	private val random = Random(6510)
	private var originalWidth = 0

	private class P(
		val x: Double,
		val y: Double,
	) {
		operator fun plus(o: P) = P(x + o.x, y + o.y)

		operator fun minus(o: P) = P(x - o.x, y - o.y)

		operator fun times(k: Double) = P(x * k, y * k)
	}

	/** A stroke's samples after the touch-down, evenly spaced over [durationMs]. */
	private class Stroke(
		val points: List<P>,
		val durationMs: Long,
	)

	@Before
	fun fixScreenWidth() {
		originalWidth = context.resources.displayMetrics.widthPixels
		context.resources.displayMetrics.widthPixels = width.toInt()
	}

	@After
	fun restoreScreenWidth() {
		context.resources.displayMetrics.widthPixels = originalWidth
	}

	private fun between(
		low: Double,
		high: Double,
	) = low + (high - low) * random.nextDouble()

	private fun fires(stroke: Stroke): Boolean {
		var fired = false
		val detector = GestureDetectorHelper.CircleGestureDetector(context) { fired = true }

		fun send(
			action: Int,
			time: Long,
			p: P,
		) = event(action, 0, time, listOf(p.x.toFloat() to p.y.toFloat())).let {
			detector.onTouchEvent(it)
			it.recycle()
		}
		val points = stroke.points.map { P(it.x.coerceIn(0.0, width - 1), it.y.coerceIn(0.0, height - 1)) }
		send(MotionEvent.ACTION_DOWN, 0, points.first())
		points.drop(1).forEachIndexed { i, p -> send(MotionEvent.ACTION_MOVE, stroke.durationMs * (i + 1) / (points.size - 1), p) }
		send(MotionEvent.ACTION_UP, stroke.durationMs, points.last())
		return fired
	}

	private fun rate(
		count: Int,
		stroke: () -> Stroke,
	): Double = (1..count).count { fires(stroke()) } * 100.0 / count

	/** A finger's shake: up to [amplitude] pixels each way, 5 to 11 times a second. */
	private fun shake(amplitude: Double): (seconds: Double) -> P {
		val turns = 2 * PI * between(5.0, 11.0)
		val phaseX = between(0.0, 2 * PI)
		val phaseY = between(0.0, 2 * PI)
		return { t -> P(sin(turns * t + phaseX), sin(turns * t + phaseY)) * amplitude + P(random.nextGaussian(), random.nextGaussian()) }
	}

	/**
	 * A circle drawn by hand, [past] degrees over a full turn (under it, if negative): a tilted oval, more
	 * or less boxy, that wobbles, spirals, drifts, shakes and may end in a flick, from any point, either
	 * way round, at 20 to 120 samples a second. [sloppiness] scales the faults. One [fromInside] starts
	 * inside the circle and moves out to it.
	 */
	private fun circle(
		past: Double = (15 + 35 * random.nextGaussian()).coerceIn(-28.0, 120.0),
		sloppiness: Double = 1.0,
		fromInside: Boolean = false,
	): Stroke {
		val sweep = 360 + past
		val seconds = between(0.45, 2.5) * maxOf(1.0, sweep / 480)
		val moves = maxOf(12, (seconds * listOf(20, 30, 60, 120)[random.nextInt(4)]).toInt())
		val start = between(0.0, 360.0)
		val way = if (random.nextBoolean()) 1 else -1
		val radiusX = between(0.38, 0.50) * width
		val radiusY = radiusX * between(0.6, 1.6)
		val boxiness = between(2.0, 3.2)
		val wobble = (2..4).map { Triple(it, between(0.0, 0.10 / it), between(0.0, 2 * PI)) }
		val spiral = between(-0.2, 0.2)
		val tilt = between(-0.6, 0.6)
		val drift = P(between(-0.12, 0.12), between(-0.15, 0.15)) * (width * sloppiness)
		val center = P(width / 2 + between(-0.06, 0.06) * width, between(0.35, 0.65) * height)
		val shake = shake(between(0.0, 20.0) * sloppiness)
		val points =
			(0..moves)
				.map { i ->
					val t = i.toDouble() / moves
					val a = Math.toRadians(start + way * sweep * t)
					val box = (abs(cos(a)).pow(boxiness) + abs(sin(a)).pow(boxiness)).pow(-1 / boxiness)
					val wobbled = wobble.sumOf { (k, size, phase) -> size * cos(k * a + phase) }
					val r = box * (1 + sloppiness * (wobbled + spiral * (t - 0.5) * sweep / 360))
					val x = radiusX * r * cos(a)
					val y = radiusY * r * sin(a)
					center + P(x * cos(tilt) - y * sin(tilt), x * sin(tilt) + y * cos(tilt)) + drift * t + shake(t * seconds)
				}.toMutableList()
		if (random.nextDouble() < 0.4) {
			val last = points.last() - points[points.size - 3]
			val turn = between(-0.8, 0.8)
			val length = between(0.0, 0.2) * width / maxOf(hypot(last.x, last.y), 1.0)
			val flick = P(last.x * cos(turn) - last.y * sin(turn), last.x * sin(turn) + last.y * cos(turn)) * length
			val end = points.last()
			points += end + flick * 0.5
			points += end + flick
		}
		if (fromInside) {
			val first = points.first()
			val inside = center + (first - center) * between(0.0, 0.5)
			points.addAll(0, listOf(0.0, 0.25, 0.5, 0.75).map { inside + (first - inside) * it })
		}
		return Stroke(points, (seconds * 1000).toLong())
	}

	/** A stroke through [corners], slowing at each, [samples] to a leg; [rounded] cuts the corners. */
	private fun legs(
		corners: List<P>,
		samples: Int = 14,
		shakiness: Double = 0.0,
		rounded: Boolean = false,
	): Stroke {
		val shake = shake(shakiness)
		val path =
			listOf(corners.first()) +
				corners.zipWithNext().flatMap { (a, b) ->
					(1..samples).map { i -> (i.toDouble() / samples).let { t -> a + (b - a) * (t * t * (3 - 2 * t)) } }
				}
		val smooth =
			if (!rounded) {
				path
			} else {
				path.indices.map { i ->
					(-4..4).map { path[(i + it).coerceIn(path.indices)] }.reduce(P::plus) * (1 / 9.0)
				}
			}
		return Stroke(smooth.mapIndexed { i, p -> p + shake(i / 60.0) }, 1000L * path.size / 60)
	}

	private fun wander(
		legs: Int,
		rounded: Boolean = false,
		samples: Int = 14,
	) = legs(List(legs + 1) { P(between(0.0, width), between(0.0, height)) }, samples, rounded = rounded)

	/** [legs] sides of a rectangle most of the screen wide, one after the other, without lifting. */
	private fun rectanglePan(
		legs: Int,
		shakiness: Double,
	): Stroke {
		val left = between(0.02, 0.14) * width
		val right = between(0.86, 0.98) * width
		val top = between(0.1, 0.3) * height
		val bottom = top + between(0.5, 1.4) * (right - left)
		val corners = listOf(P(left, top), P(right, top), P(right, bottom), P(left, bottom))
		val from = random.nextInt(4)
		val way = if (random.nextBoolean()) 1 else 3
		val path = List(legs + 1) { corners[(from + way * it) % 4] + P(random.nextGaussian(), random.nextGaussian()) * 25.0 }
		return legs(path, samples = 25, shakiness = shakiness)
	}

	/** [legs] pans, each across or along the screen by any distance, mostly turning from one to the other. */
	private fun pan(legs: Int): Stroke {
		var across = random.nextBoolean()
		val path = mutableListOf(P(between(0.05, 0.95) * width, between(0.1, 0.9) * height))
		repeat(legs) {
			val slip = between(-0.05, 0.05) * width
			val last = path.last()
			path += if (across) P(between(0.03, 0.97) * width, last.y + slip) else P(last.x + slip, between(0.03, 0.97) * height)
			if (random.nextDouble() < 0.8) across = !across
		}
		return legs(path)
	}

	private fun backAndForth(legs: Int): Stroke {
		val top = between(0.05, 0.4) * height
		val step = between(0.2, 0.55) * height / legs
		return legs(
			List(legs + 1) {
				P(if (it % 2 == 0) between(0.02, 0.2) * width else between(0.8, 0.98) * width, top + step * it + 40 * random.nextGaussian())
			},
		)
	}

	@Test
	fun `circles drawn by hand without looking fire`() {
		// The least each must fire, in percent. Those that miss are mostly under 330 degrees or 70% wide.
		val rates =
			listOf(
				Triple("any overlap or gap", 93.0, rate(3000) { circle() }),
				Triple("a full turn", 97.0, rate(1000) { circle(past = 0.0) }),
				Triple("a quarter turn past", 97.0, rate(1000) { circle(past = 90.0) }),
				Triple("half a turn past", 97.0, rate(1000) { circle(past = 180.0) }),
				Triple("round twice", 97.0, rate(1000) { circle(past = 360.0) }),
				Triple("round three times", 97.0, rate(1000) { circle(past = 720.0) }),
				Triple("started inside the circle", 83.0, rate(1000) { circle(fromInside = true) }),
				Triple("very sloppy", 87.0, rate(3000) { circle(sloppiness = 1.7) }),
			)
		assertWithMessage(describe(rates)).that(rates.filter { (_, least, rate) -> rate < least }).isEmpty()
	}

	@Test
	fun `pans and wandering strokes do not fire`() {
		// The most each may fire, in percent. A wandering stroke that does closes a rough triangle.
		val wanders =
			listOf(3, 4, 5, 6, 8, 12).flatMap { n ->
				listOf(
					Triple("wander, $n legs", 1.0, rate(2000) { wander(n) }),
					Triple("wander, $n rounded legs", 1.0, rate(2000) { wander(n, rounded = true) }),
				)
			}
		val pans =
			listOf(4, 5, 6, 8).flatMap { n ->
				listOf(
					Triple("pan, $n legs", 0.1, rate(2000) { pan(n) }),
					Triple("round a rectangle, $n sides", 0.1, rate(500) { rectanglePan(n, shakiness = 0.0) }),
					Triple("the same, shaking", 1.0, rate(500) { rectanglePan(n, shakiness = 8.0) }),
				)
			}
		val rates =
			wanders + pans +
				Triple("wander, 6 legs, few samples", 1.0, rate(2000) { wander(6, samples = 5) }) +
				Triple("back and forth down the page", 0.1, rate(2000) { backAndForth(6 + random.nextInt(8)) })
		assertWithMessage(describe(rates)).that(rates.filter { (_, most, rate) -> rate > most }).isEmpty()
	}

	@Test
	fun `a pan right, down, left, up, right and down does not fire`() {
		assertWithMessage("six legs").that(fires(legs(corners(6)))).isFalse()
	}

	@Test
	fun `a pan right, down, left, up and right, ending far from its start, does not fire`() {
		assertWithMessage("five legs").that(fires(legs(corners(5)))).isFalse()
	}

	private fun corners(legs: Int) = List(legs + 1) { listOf(P(100.0, 500.0), P(980.0, 500.0), P(980.0, 1400.0), P(100.0, 1400.0))[it % 4] }

	private fun describe(rates: List<Triple<String, Double, Double>>) =
		rates
			.joinToString(
				"\n",
				prefix = "percent fired (limit)\n",
			) { (name, limit, rate) -> "%-32s %6.2f (%.1f)".format(name, rate, limit) }
			.also(::println)
}
