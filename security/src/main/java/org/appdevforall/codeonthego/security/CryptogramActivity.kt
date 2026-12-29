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

package org.appdevforall.codeonthego.security

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.security.R
import org.appdevforall.codeonthego.security.databinding.ActivityCryptogramBinding
import org.appdevforall.codeonthego.resources.R as ResR

/**
 * The "Code Breaker" cryptogram disguise for Instant Hide (ADFA-40). A fully playable offline
 * monoalphabetic-substitution puzzle that stands in for the IDE while hidden. The deliberate exit
 * gesture (a slow double three-finger tap) returns to the IDE.
 *
 * Ported from the security mockup; the self-destruct half is intentionally omitted.
 */
class CryptogramActivity : AppCompatActivity() {
	companion object {
		private const val USER_LETTER_TEXT_SIZE_SP = 18f
		private const val CIPHER_LETTER_TEXT_SIZE_SP = 14f
		private const val PUNCTUATION_TEXT_SIZE_SP = 18f
		private const val WORD_PADDING_START_PX = 4
		private const val WORD_PADDING_END_PX = 12
		private const val WORD_PADDING_VERTICAL_PX = 8
		private const val LETTER_PADDING_HORIZONTAL_PX = 3
		private const val STATE_PUZZLE_INDEX = "puzzle_index"
		private const val STATE_CIPHER = "cipher"
		private const val STATE_REPLACEMENTS = "replacements"

		/**
		 * Makes the stealth icon the only launcher icon, healing a partial swap (ADFA-6507), while the
		 * disguise is engaged: hidden or neutralized. A stealth icon tapped on an install that is neither is
		 * left over from a restore that failed halfway, beside the real icon. Disabling the real icon there
		 * would leave the tamper fingerprint once both features are off, locking an install that was never
		 * wiped in the disguise. A hidden flag that can't be read counts as [InstantHide.failClosed] says, and
		 * a neutralized check that fails counts as neutralized, even at the cost of that lockout.
		 */
		internal fun healLauncherIcons(
			context: Context,
			state: HideState = InstantHide.state,
		) {
			if (InstantHide.isHidden(context, state)) LauncherAliasManager.reconcile(context, disguiseActive = true)
		}
	}

	private lateinit var binding: ActivityCryptogramBinding

	data class Puzzle(
		val text: String,
		val author: String,
	)

	private val puzzles =
		listOf(
			Puzzle("THE ONLY WAY TO DO GREAT WORK IS TO LOVE WHAT YOU DO.", "Steve Jobs"),
			Puzzle("SIMPLICITY IS THE SOUL OF EFFICIENCY.", "Austin Freeman"),
			Puzzle("CODE IS LIKE HUMOR. WHEN YOU HAVE TO EXPLAIN IT, IT IS BAD.", "Cory House"),
			Puzzle("FIRST SOLVE THE PROBLEM THEN WRITE THE CODE.", "John Johnson"),
			Puzzle("EXPERIENCE IS THE NAME EVERYONE GIVES TO THEIR MISTAKES.", "Oscar Wilde"),
			Puzzle("MAKE IT WORK MAKE IT RIGHT MAKE IT FAST.", "Kent Beck"),
			Puzzle(
				"ANY FOOL CAN WRITE CODE THAT A COMPUTER CAN UNDERSTAND. GOOD PROGRAMMERS WRITE CODE THAT HUMANS CAN UNDERSTAND.",
				"Martin Fowler",
			),
			Puzzle("BEFORE SOFTWARE CAN BE REUSABLE IT FIRST HAS TO BE USABLE.", "Ralph Johnson"),
			Puzzle("OPTIMISM IS AN OCCUPATIONAL HAZARD OF PROGRAMMING. FEEDBACK IS THE TREATMENT.", "Kent Beck"),
			Puzzle("THE MOST DISASTROUS THING THAT YOU CAN EVER LEARN IS YOUR FIRST PROGRAMMING LANGUAGE.", "Alan Kay"),
			Puzzle("TRUTH CAN ONLY BE FOUND IN ONE PLACE: THE CODE.", "Robert C. Martin"),
			Puzzle(
				"IT IS NOT AT ALL IMPORTANT TO GET IT RIGHT THE FIRST TIME. IT IS VITALLY IMPORTANT TO GET IT RIGHT THE LAST TIME.",
				"Andrew Hunt",
			),
		)

	private var currentPuzzleIndex = 0
	private val cipherMap = mutableMapOf<Char, Char>() // plain -> cipher
	private val reverseCipherMap = mutableMapOf<Char, Char>() // cipher -> plain
	private val userReplacements = mutableMapOf<Char, Char>() // cipher -> user-entered letter

	private lateinit var exitGestureDetector: GestureDetectorHelper.SlowDoubleThreeFingerTapDetector
	private lateinit var wipeDetector: GestureDetectorHelper.CircleGestureDetector

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		// First, before anything here can fail: the wipe this disguise was started for, or the rest of one
		// cut short.
		Wiper.startIfAsked(this)
		rereadSettings()
		binding = ActivityCryptogramBinding.inflate(layoutInflater)
		setContentView(binding.root)

		// Mask the task description so Recents shows the disguise's title and this device's stealth
		// icon; without an icon it falls back to the application's, which is the IDE logo.
		val label = getString(ResR.string.stealth_app_name)
		val icon = LauncherAliasManager.stealthIcon(this)
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
			setTaskDescription(
				ActivityManager.TaskDescription
					.Builder()
					.setLabel(label)
					.apply { if (icon != 0) setIcon(icon) }
					.build(),
			)
		} else {
			@Suppress("DEPRECATION")
			setTaskDescription(ActivityManager.TaskDescription(label, icon))
		}

		exitGestureDetector =
			GestureDetectorHelper.SlowDoubleThreeFingerTapDetector(this) { exitDisguiseMode() }
		wipeDetector = GestureDetectorHelper.CircleGestureDetector(this) { triggerInstantWipe() }

		// ADFA-6507 (wipe-aware reconcile): while hidden, wiped or tampered, the stealth alias must be the
		// only launcher icon. This heals a partial swap that left the real icon, or no icon, and cannot
		// restore the real one, so it can't break the disguise or the tamper signal.
		healLauncherIcons(this)

		binding.btnCheckSolution.setOnClickListener { checkSolution() }
		binding.btnNextPuzzle.setOnClickListener {
			currentPuzzleIndex = (currentPuzzleIndex + 1) % puzzles.size
			loadPuzzle()
		}
		binding.btnResetPuzzle.setOnClickListener {
			userReplacements.clear()
			renderPuzzleGrid()
			binding.tvSolutionFeedback.text = ""
			updateHintButtonState()
		}
		binding.btnHintLetter.setOnClickListener { revealHintLetter() }
		binding.btnApplySub.setOnClickListener { applyCurrentSubstitution() }

		binding.editReplacementLetter.setOnEditorActionListener { _, actionId, event ->
			if (actionId == EditorInfo.IME_ACTION_DONE ||
				actionId == EditorInfo.IME_ACTION_GO ||
				(event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
			) {
				applyCurrentSubstitution()
				dismissKeyboard()
				true
			} else {
				false
			}
		}

		// A recreate (rotation, font scale) keeps the puzzle and the user's letters; a fresh cipher is for
		// a new game or the Next button only.
		if (savedInstanceState != null && restorePuzzleState(savedInstanceState)) {
			showPuzzle()
		} else {
			loadPuzzle()
		}
	}

	override fun onResume() {
		super.onResume()
		rereadSettings()
		// Whenever the disguise is in front, nothing of the IDE runs behind it: not after a hide, nor after a
		// link or the stealth icon started the IDE's process again to reach the disguise.
		DisguiseProcess.endIde(this)
	}

	override fun onSaveInstanceState(outState: Bundle) {
		super.onSaveInstanceState(outState)
		outState.putInt(STATE_PUZZLE_INDEX, currentPuzzleIndex)
		outState.putString(STATE_CIPHER, ('A'..'Z').joinToString("") { (cipherMap[it] ?: it).toString() })
		outState.putString(STATE_REPLACEMENTS, userReplacements.entries.joinToString("") { "${it.key}${it.value}" })
	}

	/** Reads back what [onSaveInstanceState] wrote; false, with nothing changed, if it is not usable. */
	private fun restorePuzzleState(state: Bundle): Boolean {
		val index = state.getInt(STATE_PUZZLE_INDEX, -1)
		val cipher = state.getString(STATE_CIPHER)
		val replacements = state.getString(STATE_REPLACEMENTS)
		if (index !in puzzles.indices || cipher == null || replacements == null) return false
		if (cipher.length != 26 || replacements.length % 2 != 0) return false

		currentPuzzleIndex = index
		cipherMap.clear()
		reverseCipherMap.clear()
		for ((i, plain) in ('A'..'Z').withIndex()) {
			cipherMap[plain] = cipher[i]
			reverseCipherMap[cipher[i]] = plain
		}
		userReplacements.clear()
		for (i in replacements.indices step 2) {
			userReplacements[replacements[i]] = replacements[i + 1]
		}
		return true
	}

	/** Starts [currentPuzzleIndex] over with a new cipher and no replacements. */
	private fun loadPuzzle() {
		binding.tvSolutionFeedback.text = ""
		userReplacements.clear()
		generateCipher()
		showPuzzle()
	}

	/** Shows [currentPuzzleIndex] with the current cipher and replacements. */
	private fun showPuzzle() {
		val puzzle = puzzles[currentPuzzleIndex]
		binding.tvPuzzleAuthor.text = getString(ResR.string.puzzle_author_format, puzzle.author)

		val cipherChars =
			puzzle.text
				.filter { it in 'A'..'Z' }
				.map { cipherMap[it] ?: it }
				.distinct()
				.sorted()
				.map { it.toString() }

		binding.spinnerCipherLetters.adapter =
			ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, cipherChars)

		renderPuzzleGrid()
		updateHintButtonState()
	}

	private fun generateCipher() {
		cipherMap.clear()
		reverseCipherMap.clear()
		val alphabet = ('A'..'Z').toList()
		var shuffled = alphabet.shuffled()

		// Derangement: no letter may encrypt to itself.
		while (alphabet.indices.any { alphabet[it] == shuffled[it] }) {
			shuffled = alphabet.shuffled()
		}

		for (i in alphabet.indices) {
			cipherMap[alphabet[i]] = shuffled[i]
			reverseCipherMap[shuffled[i]] = alphabet[i]
		}
	}

	private fun renderPuzzleGrid() {
		val puzzle = puzzles[currentPuzzleIndex]
		val container = binding.containerPuzzleGrid
		container.removeAllViews()

		for (word in puzzle.text.split(" ")) {
			val wordLayout =
				// A FlowLayout, not a LinearLayout: a word wider than the grid (OCCUPATIONAL at 2x font
				// scale) wraps its letters instead of squeezing the trailing ones. Short words stay on one line.
				FlowLayout(this).apply {
					setPadding(
						WORD_PADDING_START_PX,
						WORD_PADDING_VERTICAL_PX,
						WORD_PADDING_END_PX,
						WORD_PADDING_VERTICAL_PX,
					)
				}

			for (char in word) {
				val letterCol =
					LinearLayout(this).apply {
						orientation = LinearLayout.VERTICAL
						gravity = Gravity.CENTER_HORIZONTAL
						setPadding(LETTER_PADDING_HORIZONTAL_PX, 0, LETTER_PADDING_HORIZONTAL_PX, 0)
					}

				if (char in 'A'..'Z') {
					val cipherChar = cipherMap[char] ?: char
					val userChar = userReplacements[cipherChar] ?: '_'

					val tvUser =
						TextView(this).apply {
							text = userChar.toString()
							textSize = USER_LETTER_TEXT_SIZE_SP
							setTypeface(null, Typeface.BOLD)
							setTextColor(
								ContextCompat.getColor(
									this@CryptogramActivity,
									if (userChar != '_') R.color.success_green else R.color.placeholder_gray,
								),
							)
							gravity = Gravity.CENTER
						}

					val tvCipher =
						TextView(this).apply {
							text = cipherChar.toString()
							textSize = CIPHER_LETTER_TEXT_SIZE_SP
							setTextColor(ContextCompat.getColor(this@CryptogramActivity, R.color.cipher_letter_blue))
							gravity = Gravity.CENTER
						}

					letterCol.addView(tvUser)
					letterCol.addView(tvCipher)

					letterCol.isClickable = true
					letterCol.setOnClickListener {
						val adapter = binding.spinnerCipherLetters.adapter ?: return@setOnClickListener
						val cipherStr = cipherChar.toString()
						for (pos in 0 until adapter.count) {
							if (adapter.getItem(pos)?.toString() == cipherStr) {
								binding.spinnerCipherLetters.setSelection(pos)
								focusAndOpenKeyboard()
								break
							}
						}
					}
				} else {
					val tvPunct =
						TextView(this).apply {
							text = char.toString()
							textSize = PUNCTUATION_TEXT_SIZE_SP
							setTextColor(ContextCompat.getColor(this@CryptogramActivity, R.color.pastel_text_dark))
							gravity = Gravity.CENTER
						}
					// FlowLayout centres each cell vertically, so give the cell the height of a letter
					// cell (an invisible cipher-size row) or it would sit between the two rows.
					val tvFiller =
						TextView(this).apply {
							text = " "
							textSize = CIPHER_LETTER_TEXT_SIZE_SP
							visibility = View.INVISIBLE
						}
					letterCol.addView(tvPunct)
					letterCol.addView(tvFiller)
				}

				wordLayout.addView(letterCol)
			}

			container.addView(wordLayout)
		}
	}

	private fun checkSolution() {
		val solved = isPuzzleSolved()
		binding.tvSolutionFeedback.setTextColor(
			ContextCompat.getColor(this, if (solved) R.color.success_green else R.color.error_red),
		)
		binding.tvSolutionFeedback.text =
			getString(if (solved) ResR.string.puzzle_solved else ResR.string.puzzle_incorrect)
		updateHintButtonState()
	}

	private fun isPuzzleSolved(): Boolean {
		val puzzle = puzzles[currentPuzzleIndex]
		for (char in puzzle.text) {
			if (char in 'A'..'Z') {
				val cipherChar = cipherMap[char] ?: char
				if (userReplacements[cipherChar] != char) {
					return false
				}
			}
		}
		return true
	}

	private fun updateHintButtonState() {
		binding.btnHintLetter.isEnabled = !isPuzzleSolved()
	}

	private fun revealHintLetter() {
		val puzzle = puzzles[currentPuzzleIndex]
		val unsolvedPlainLetters =
			puzzle.text
				.toList()
				.filter { it in 'A'..'Z' }
				.distinct()
				.filter {
					val cipher = cipherMap[it] ?: it
					userReplacements[cipher] != it
				}

		if (unsolvedPlainLetters.isNotEmpty()) {
			val targetPlain = unsolvedPlainLetters.random()
			val targetCipher = cipherMap[targetPlain] ?: targetPlain
			userReplacements[targetCipher] = targetPlain
			renderPuzzleGrid()
			updateHintButtonState()
			binding.tvSolutionFeedback.setTextColor(ContextCompat.getColor(this, R.color.cipher_letter_blue))
			binding.tvSolutionFeedback.text = getString(ResR.string.hint_used, targetCipher, targetPlain)
		}
	}

	private fun applyCurrentSubstitution() {
		val selectedCipher = binding.spinnerCipherLetters.selectedItem as? String
		val inputLetter =
			binding.editReplacementLetter.text
				.toString()
				.trim()
				.uppercase()
		if (!selectedCipher.isNullOrEmpty() && inputLetter.isNotEmpty()) {
			userReplacements[selectedCipher[0]] = inputLetter[0]
			binding.editReplacementLetter.setText("")
			renderPuzzleGrid()
			// A shown Check result is stale once a letter changes.
			binding.tvSolutionFeedback.text = ""
			updateHintButtonState()
		}
	}

	private fun focusAndOpenKeyboard() {
		binding.editReplacementLetter.requestFocus()
		val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
		imm?.showSoftInput(binding.editReplacementLetter, InputMethodManager.SHOW_IMPLICIT)
	}

	private fun dismissKeyboard() {
		val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
		imm?.hideSoftInputFromWindow(binding.editReplacementLetter.windowToken, 0)
		binding.editReplacementLetter.clearFocus()
	}

	// This process runs none of InstantHide's callbacks, which read the settings again for the IDE's
	// screens, and may have read them before the IDE changed them: it was loaded early, or left from an
	// earlier game. A failure is left to the reads that follow, which count a failed read as on.
	private fun rereadSettings() {
		runCatching { InstantHide.state.reread() }
	}

	/** Leaves the disguise and returns to the IDE via its launcher entry point. */
	private fun exitDisguiseMode() {
		// A neutralized install must not be exitable (ADFA-6510 review F01): a marker, the markerless
		// tamper signature (app data cleared to strip the markers while the stealth alias survived) that
		// LauncherActivity also routes here, or a wipe still running in this process. The exit gesture must
		// not bring back the torn-down, data-less IDE. A normally hidden, still-armed user has non-blank
		// prefs and no marker, so the exit gesture works for them as before.
		if (Neutralization.isNeutralized(this)) return

		InstantHide.state.hidden = false
		IdeComponents.switchOn(this)
		LauncherAliasManager.setStealthMode(this, false)
		// After the swap: the launcher shortcuts attach to the default alias, which must be enabled.
		InstantHide.reveal(applicationContext)

		val launch =
			packageManager.getLaunchIntentForPackage(packageName)?.apply {
				addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
			}
		if (launch != null) {
			startActivity(launch)
		}
		// The disguise has a task of its own; a plain finish would leave its card in Recents.
		finishAndRemoveTask()
		DisguiseProcess.endAfterExit(this)
	}

	override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
		exitGestureDetector.onTouchEvent(ev)
		if (wipeArmed) {
			wipeDetector.onTouchEvent(ev)
		}
		return super.dispatchTouchEvent(ev)
	}

	// A read that fails counts as on, so the gesture still wipes: an error wipes.
	private val wipeArmed: Boolean get() = runCatching { SecurityPreferences.instantWipeEnabled }.getOrDefault(true)

	private fun triggerInstantWipe() {
		// A wiped install has been wiped, or is being wiped, in this process. A second trigger would write
		// the hidden flag, and with it every setting this process read before the wipe deleted them. Not
		// isNeutralized: it answers yes when its check fails, and the gesture would then never wipe.
		if (!wipeArmed || isFinishing || Neutralization.isKnownWiped(this)) return
		(applicationContext as? WipeServiceProvider)?.wipeService?.trigger(this)
	}
}
