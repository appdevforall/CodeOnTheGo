import android.hardware.input.InputManager;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import android.view.MotionEvent.PointerCoords;
import android.view.MotionEvent.PointerProperties;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Injects the Instant Hide and Instant Wipe gestures with real multi-touch and timing, which
 * `adb shell input` cannot make. Run as the shell user; see README.md beside this file.
 *
 * Usage: CLASSPATH=/data/local/tmp/inject.dex app_process / Inject hide|exit|circle [cx cy r]
 */
public class Inject {
	private static Object inputManager;
	private static Method injectInputEvent;

	// InputManager.INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH: each event is handled before the next goes.
	private static final int WAIT_FOR_FINISH = 2;

	public static void main(String[] args) throws Exception {
		Class<?> c;
		try {
			c = Class.forName("android.hardware.input.InputManagerGlobal"); // Android 14 and later
		} catch (ClassNotFoundException e) {
			c = InputManager.class;
		}
		Method getInstance = c.getDeclaredMethod("getInstance");
		getInstance.setAccessible(true);
		inputManager = getInstance.invoke(null);
		injectInputEvent = c.getMethod("injectInputEvent", InputEvent.class, int.class);

		boolean placed = args.length == 4;
		// A circle placed by hand needs no screen size: the way to go on when it can't be read.
		int[] screen = placed && "circle".equals(args[0]) ? null : screenSize();
		float cx = placed ? Float.parseFloat(args[1]) : screen[0] / 2f;
		float cy = placed ? Float.parseFloat(args[2]) : screen[1] / 2f;
		// The circle must be at least 70% of the screen wide (GestureDetectorHelper.MIN_CIRCLE_WIDTH_FRACTION).
		float r = placed ? Float.parseFloat(args[3]) : screen[0] * 0.4f;
		System.out.println((screen == null ? "" : "screen " + screen[0] + "x" + screen[1] + ", ")
				+ "centre " + cx + "," + cy + ", radius " + r);
		switch (args.length > 0 ? args[0] : "") {
			// The taps go in the upper third unless placed by hand: in the game the keyboard covers the lower
			// part, and a finger that lands on it is not the game's, so its exit would not be seen.
			case "hide":
				threeFingerTaps(1, cx, args.length == 4 ? cy : screen[1] * 0.3f, screen[0] * 0.19f);
				break;
			case "exit":
				threeFingerTaps(2, cx, args.length == 4 ? cy : screen[1] * 0.3f, screen[0] * 0.19f);
				break;
			case "circle":
				circle(cx, cy, r);
				break;
			default:
				throw new IllegalArgumentException("Usage: Inject hide|exit|circle [cx cy r]");
		}
	}

	private static void send(long downTime, int action, float[][] points) throws Exception {
		int n = points.length;
		PointerProperties[] props = new PointerProperties[n];
		PointerCoords[] coords = new PointerCoords[n];
		for (int i = 0; i < n; i++) {
			props[i] = new PointerProperties();
			props[i].id = i;
			props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
			coords[i] = new PointerCoords();
			coords[i].x = points[i][0];
			coords[i].y = points[i][1];
			coords[i].pressure = 1f;
			coords[i].size = 1f;
		}
		MotionEvent event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, n, props, coords, 0, 0, 1f, 1f,
				0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
		injectInputEvent.invoke(inputManager, event, WAIT_FOR_FINISH);
		event.recycle();
	}

	/**
	 * The screen's width and height in pixels, from `wm size` (an override size, when set, over the
	 * physical one). Resources.getSystem() cannot tell: under app_process its metrics are 0x0.
	 */
	private static int[] screenSize() throws Exception {
		Process wm = Runtime.getRuntime().exec(new String[] {"wm", "size"});
		Pattern size = Pattern.compile("(Physical|Override) size: (\\d+)x(\\d+)");
		int[] found = null;
		try (BufferedReader out = new BufferedReader(new InputStreamReader(wm.getInputStream()))) {
			for (String line; (line = out.readLine()) != null; ) {
				Matcher m = size.matcher(line);
				if (m.find() && (found == null || m.group(1).equals("Override"))) {
					found = new int[] {Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))};
				}
			}
		}
		wm.waitFor();
		if (found == null) throw new IllegalStateException("`wm size` gave no size: pass circle cx cy r");
		return found;
	}

	/** One finger round a full circle and a bit more (375 degrees) in 0.9 s, 36 moves. */
	private static void circle(float cx, float cy, float r) throws Exception {
		int steps = 36;
		long down = SystemClock.uptimeMillis();
		send(down, MotionEvent.ACTION_DOWN, new float[][] {{cx + r, cy}});
		float[] p = null;
		for (int i = 1; i <= steps; i++) {
			Thread.sleep(25);
			double a = Math.toRadians(i * 375.0 / steps);
			p = new float[] {(float) (cx + r * Math.cos(a)), (float) (cy + r * Math.sin(a))};
			send(down, MotionEvent.ACTION_MOVE, new float[][] {p});
		}
		Thread.sleep(25);
		send(down, MotionEvent.ACTION_UP, new float[][] {p});
	}

	/** [count] three-finger taps of 100 ms, 500 ms apart: one hides, two (the slow double tap) exit. */
	private static void threeFingerTaps(int count, float cx, float cy, float spread) throws Exception {
		float[][] f = {{cx - spread, cy}, {cx, cy + spread}, {cx + spread, cy}};
		for (int t = 0; t < count; t++) {
			long down = SystemClock.uptimeMillis();
			send(down, MotionEvent.ACTION_DOWN, new float[][] {f[0]});
			send(down, MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), new float[][] {f[0], f[1]});
			send(down, MotionEvent.ACTION_POINTER_DOWN | (2 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), f);
			Thread.sleep(100);
			send(down, MotionEvent.ACTION_POINTER_UP | (2 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), f);
			send(down, MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), new float[][] {f[0], f[1]});
			send(down, MotionEvent.ACTION_UP, new float[][] {f[0]});
			if (t + 1 < count) Thread.sleep(500);
		}
	}
}
