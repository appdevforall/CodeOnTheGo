package org.appdevforall.prototype.runtimetheme

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import org.lsposed.hiddenapibypass.HiddenApiBypass

class MainActivity : AppCompatActivity() {
	private val prefs by lazy { getSharedPreferences("proto", MODE_PRIVATE) }
	private var method = Method.REPLACE
	private var palette = Palette.BUILT_IN
	private var failure: String? = null

	override fun onCreate(savedInstanceState: Bundle?) {
		method = Method.valueOf(prefs.getString("method", null) ?: Method.REPLACE.name)
		palette = Palette.valueOf(prefs.getString("palette", null) ?: Palette.BUILT_IN.name)
		// Before super.onCreate, so the theme and every inflated view see the new table.
		failure =
			try {
				ColorOverride.apply(this, method, palette)
				ColorOverride.apply(applicationContext, method, palette)
				null
			} catch (e: Throwable) {
				Log.e(TAG, "apply failed", e)
				(e.cause ?: e).toString()
			}
		setTheme(R.style.Theme_Proto)
		super.onCreate(savedInstanceState)
		setContentView(R.layout.main)
		addControls()
		val root = findViewById<LinearLayout>(R.id.root)
		root.addView(composeSample())
		root.addView(editorSample(), ViewGroup.LayoutParams.MATCH_PARENT, dp(220))
		findViewById<MaterialButton>(R.id.dialogButton).setOnClickListener {
			MaterialAlertDialogBuilder(this)
				.setTitle("Dialog")
				.setMessage("Its colors come from the same theme.")
				.setPositiveButton("OK", null)
				.show()
		}
		val report = report()
		findViewById<TextView>(R.id.report).text = report
		Log.i(TAG, report)
	}

	private fun addControls() {
		val methods = findViewById<RadioGroup>(R.id.methods)
		Method.entries.forEach { m ->
			val radio = RadioButton(this)
			radio.id = 100 + m.ordinal
			radio.text = m.label
			radio.isEnabled = m != Method.LOADER || Build.VERSION.SDK_INT >= 30
			methods.addView(radio)
		}
		methods.check(100 + method.ordinal)
		// Appended packages cannot be removed, so a new method starts in a clean process.
		methods.setOnCheckedChangeListener { _, id ->
			prefs.edit().putString("method", Method.entries[id - 100].name).putString("palette", Palette.BUILT_IN.name).commit()
			restart()
		}
		val buttons = findViewById<LinearLayout>(R.id.themes)
		Palette.entries.forEach { p ->
			buttons.addView(
				MaterialButton(this).apply {
					text = "Apply ${p.label}"
					setOnClickListener {
						prefs.edit().putString("palette", p.name).commit()
						recreate()
					}
				},
			)
		}
		buttons.addView(
			MaterialButton(this).apply {
				text = "Restart app"
				setOnClickListener { restart() }
			},
		)
	}

	private fun restart() {
		startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
		Runtime.getRuntime().exit(0)
	}

	private fun report(): String {
		val want = palette.primary
		val attr = TypedValue().also { theme.resolveAttribute(com.google.android.material.R.attr.colorPrimary, it, true) }.data
		val box = getDrawable(R.drawable.p_box)!!
		val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
		box.setBounds(0, 0, 4, 4)
		box.draw(Canvas(bitmap))
		val checks =
			listOf(
				"getColor" to getColor(R.color.p_primary),
				"app context" to applicationContext.getColor(R.color.p_primary),
				"theme attr" to attr,
				"XML view" to findViewById<TextView>(R.id.xmlText).currentTextColor,
				"style" to findViewById<TextView>(R.id.styledText).currentTextColor,
				"state list" to getColorStateList(R.color.p_state_list).defaultColor,
				"drawable" to bitmap.getPixel(1, 1),
			)
		return buildString {
			appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
			appendLine("${method.name}, ${palette.label}")
			failure?.let { appendLine("ERROR $it") }
			checks.forEach { (name, got) ->
				val verdict = if (got == want) "PASS" else "FAIL got #%08x".format(got)
				appendLine("%-12s %s".format(name, verdict))
			}
		}
	}

	/** Compose takes the palette as data; it needs no resource override. */
	private fun composeSample() =
		ComposeView(this).apply {
			val scheme =
				lightColorScheme(
					primary = Color(palette.primary),
					onPrimary = Color(palette.onPrimary),
					surface = Color(palette.surface),
					onSurface = Color(palette.onSurface),
				)
			setContent {
				MaterialTheme(colorScheme = scheme) {
					Surface {
						Column(Modifier.padding(vertical = 12.dp)) {
							Text("Compose screen", color = MaterialTheme.colorScheme.primary)
							Button(onClick = {}) { Text("Compose button") }
						}
					}
				}
			}
		}

	private fun editorSample() =
		CodeEditor(this).apply {
			colorScheme =
				EditorColorScheme().apply {
					setColor(EditorColorScheme.WHOLE_BACKGROUND, palette.surface)
					setColor(EditorColorScheme.LINE_NUMBER_BACKGROUND, palette.surface)
					setColor(EditorColorScheme.TEXT_NORMAL, palette.onSurface)
					setColor(EditorColorScheme.LINE_NUMBER, palette.primary)
					setColor(EditorColorScheme.SELECTION_INSERT, palette.primary)
				}
			setText("fun main() {\n\tprintln(\"editor\")\n}\n")
		}

	private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

	private companion object {
		const val TAG = "ThemeProto"

		init {
			// As IDEApplication does; without it Android 9 hides what method 3 calls.
			HiddenApiBypass.setHiddenApiExemptions("")
		}
	}
}
