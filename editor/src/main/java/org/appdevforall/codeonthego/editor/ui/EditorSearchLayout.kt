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

package org.appdevforall.codeonthego.editor.ui

import android.annotation.SuppressLint
import android.content.Context
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.PopupWindow
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import io.github.rosemoe.sora.widget.EditorSearcher.SearchOptions
import org.appdevforall.codeonthego.editor.databinding.LayoutFindInFileBinding
import org.appdevforall.codeonthego.editor.ui.ReplaceAction.doReplace
import org.appdevforall.codeonthego.idetooltips.TooltipManager
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.resources.databinding.SearchOptionsPopupMenuBinding
import org.appdevforall.codeonthego.utils.KeyboardUtils
import org.appdevforall.codeonthego.utils.SingleTextWatcher
import org.appdevforall.codeonthego.utils.applyLongPressRecursively
import org.appdevforall.codeonthego.utils.flashInfo
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * The search layout in [IDEEditor].
 *
 * @author Akash Yadav
 */
@SuppressLint("ViewConstructor") // Always created dynamically
class EditorSearchLayout(
	context: Context,
	val editor: IDEEditor,
	showReplaceAction: Boolean = true,
	applyCollapsedSheetMargin: Boolean = true,
) : FrameLayout(context) {
	// Hosts above the collapsed bottom sheet need a margin so the action row stays visible;
	// hosts inside the sheet itself don't.
	private val collapsedSheetMargin =
		if (applyCollapsedSheetMargin) {
			context.resources.getDimensionPixelSize(R.dimen.editor_sheet_peek_height)
		} else {
			0
		}

	var onSearchModeChanged: ((isActive: Boolean) -> Unit)? = null

	private var searchInputTextWatcher: TextWatcher? = null
	private var searchOptions = SearchOptions(true, false)
	private val findInFileBinding: LayoutFindInFileBinding = LayoutFindInFileBinding.inflate(LayoutInflater.from(context))
	private val optionsMenu: PopupMenu
	private var optionsPopup: PopupWindow? = null

	/** Whether the search options popup is showing. It takes no focus, so keys still reach the activity. */
	val isOptionsPopupShowing: Boolean
		get() = optionsPopup?.isShowing == true

	/** Closes the search options popup, leaving the find-in-file bar open. */
	fun dismissOptionsPopup() {
		optionsPopup?.dismiss()
		optionsPopup = null
	}

	init {
		findInFileBinding.prev.setOnClickListener(::onSearchActionClick)
		findInFileBinding.next.setOnClickListener(::onSearchActionClick)
		findInFileBinding.replace.setOnClickListener(::onSearchActionClick)
		findInFileBinding.close.setOnClickListener(::onSearchActionClick)
		if (!showReplaceAction) {
			// Read-only hosts (log/output views) cannot replace text
			findInFileBinding.replace.visibility = GONE
		}
		findInFileBinding.root.applyLongPressRecursively {
			TooltipManager.showIdeCategoryTooltip(
				context = this.context,
				anchorView = this,
				tag = TooltipTag.DIALOG_FIND_IN_FILE,
			)
			true
		}

		optionsMenu = PopupMenu(context, findInFileBinding.moreOptions, Gravity.TOP)
		optionsMenu.menu.add(0, 0, 0, R.string.msg_ignore_case).apply {
			isCheckable = true
			isChecked = true
		}

		optionsMenu.menu.add(0, 1, 0, R.string.msg_use_regex).apply {
			isCheckable = true
			isChecked = false
		}

		optionsMenu.setOnMenuItemClickListener {
			return@setOnMenuItemClickListener if (it.isCheckable) {
				it.isChecked = !it.isChecked

				val caseInsensitive = searchOptions.caseInsensitive
				val regex = searchOptions.type == SearchOptions.TYPE_REGULAR_EXPRESSION
				searchOptions =
					when (it.itemId) {
						0 -> SearchOptions(it.isChecked, regex)
						1 -> SearchOptions(caseInsensitive, it.isChecked)
						else -> searchOptions
					}
				editor.searcher.updateSearchOptions(searchOptions)

				true
			} else {
				false
			}
		}

		findInFileBinding.root.visibility = GONE
		findInFileBinding.moreOptions.apply {
			setOnClickListener {
				showPopupMenu(findInFileBinding.moreOptions)
			}
			setOnLongClickListener {
				TooltipManager.showIdeCategoryTooltip(
					context = this@EditorSearchLayout.context,
					anchorView = this,
					tag = TooltipTag.DIALOG_FIND_IN_FILE_OPTIONS,
				)
				true
			}
		}
		ViewCompat.setOnApplyWindowInsetsListener(findInFileBinding.root) { _, insets ->
			updateActionsBottomMargin(insets.isVisible(WindowInsetsCompat.Type.ime()))
			insets
		}

		addView(
			findInFileBinding.root,
			LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
		)
	}

	private fun showPopupMenu(anchorView: View) {
		val binding =
			SearchOptionsPopupMenuBinding.inflate(LayoutInflater.from(context), null, false)

		val popupWindow =
			PopupWindow(
				binding.root,
				LayoutParams.WRAP_CONTENT,
				LayoutParams.WRAP_CONTENT,
			).apply {
				elevation = 2f
				isOutsideTouchable = true
				softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
			}

		val tooltipListener =
			OnLongClickListener { view ->
				TooltipManager.showIdeCategoryTooltip(
					context = view.context,
					anchorView = view,
					tag = TooltipTag.DIALOG_FIND_IN_FILE_OPTIONS,
				)
				popupWindow.dismiss()
				true
			}

		binding.layoutSearchOptions.setOnLongClickListener(tooltipListener)

		val caseInsensitive = searchOptions.caseInsensitive
		val regex = searchOptions.type == SearchOptions.TYPE_REGULAR_EXPRESSION

		fun onIgnoreCaseToggled() {
			binding.checkboxIgnoreCase.isChecked = !binding.checkboxIgnoreCase.isChecked
			searchOptions = SearchOptions(binding.checkboxIgnoreCase.isChecked, regex)
			editor.searcher.updateSearchOptions(searchOptions)
			popupWindow.dismiss()
		}

		fun handleIgnoreCaseCheckedChange(isChecked: Boolean) {
			searchOptions = SearchOptions(isChecked, regex)
			editor.searcher.updateSearchOptions(searchOptions)
			popupWindow.dismiss()
		}

		binding.layoutIgnoreCase.apply {
			setOnClickListener { onIgnoreCaseToggled() }
			setOnLongClickListener(tooltipListener)
		}

		binding.checkboxIgnoreCase.apply {
			isChecked = caseInsensitive
			setOnCheckedChangeListener { _, isChecked -> handleIgnoreCaseCheckedChange(isChecked) }
			setOnLongClickListener(tooltipListener)
		}

		fun onUseRegexToggled() {
			binding.checkboxUseRegex.isChecked = !binding.checkboxUseRegex.isChecked
			searchOptions = SearchOptions(caseInsensitive, binding.checkboxUseRegex.isChecked)
			editor.searcher.updateSearchOptions(searchOptions)
			popupWindow.dismiss()
		}

		fun handleRegexCheckedChange(isChecked: Boolean) {
			searchOptions = SearchOptions(caseInsensitive, isChecked)
			editor.searcher.updateSearchOptions(searchOptions)
			popupWindow.dismiss()
		}

		binding.layoutUseRegex.apply {
			setOnClickListener { onUseRegexToggled() }
			setOnLongClickListener(tooltipListener)
		}

		binding.checkboxUseRegex.apply {
			isChecked = regex
			setOnCheckedChangeListener { _, isChecked -> handleRegexCheckedChange(isChecked) }
			setOnLongClickListener(tooltipListener)
		}

		optionsPopup = popupWindow
		popupWindow.showAsDropDown(anchorView, 0, -anchorView.height)
	}

	fun beginSearchMode() {
		searchInputTextWatcher = SearchInputTextChangeListener(editor)
		findInFileBinding.searchInput.addTextChangedListener(searchInputTextWatcher)
		findInFileBinding.searchInput.setOnEditorActionListener { _, actionId, _ ->
			if (actionId == EditorInfo.IME_ACTION_NEXT) {
				onSearchActionClick(findInFileBinding.next)
			}
			false
		}
		findInFileBinding.root.visibility = VISIBLE
		onSearchModeChanged?.invoke(true)

		refreshSearch()

		findInFileBinding.searchInput.requestFocus()
		findInFileBinding.searchInput.post {
			// The replacement, WindowCompat.getInsetsController, needs a Window, and this layout can sit in a
			// floating overlay, which has none. This call works from the view.
			@Suppress("DEPRECATION")
			ViewCompat.getWindowInsetsController(findInFileBinding.searchInput)?.show(WindowInsetsCompat.Type.ime())
		}
	}

	fun isSearchModeActive(): Boolean = searchInputTextWatcher != null

	/**
	 * Re-run the current query against the editor's (possibly changed) content,
	 * or stop the search if there is no query.
	 */
	fun refreshSearch() {
		if (!isSearchModeActive()) {
			return
		}

		val query = findInFileBinding.searchInput.text?.toString() ?: ""
		val isValidQuery =
			query.isNotBlank() &&
				(
					searchOptions.type != SearchOptions.TYPE_REGULAR_EXPRESSION ||
						try {
							Pattern.compile(query)
							true
						} catch (_: PatternSyntaxException) {
							false
						}
				)

		if (isValidQuery) {
			editor.searcher.search(query, searchOptions)
		} else {
			editor.searcher.stopSearch()
		}
	}

	/** Ends search mode and hides the find-in-file bar, as its close button does. */
	fun endSearchMode() {
		// The popup is its own window, so hiding the bar would leave it floating over the editor.
		dismissOptionsPopup()
		KeyboardUtils.hideSoftInput(findInFileBinding.searchInput)
		if (this.searchInputTextWatcher == null) {
			return
		}
		findInFileBinding.searchInput.removeTextChangedListener(this.searchInputTextWatcher)
		findInFileBinding.root.visibility = GONE
		this.searchInputTextWatcher = null
		editor.searcher.onClose()
		onSearchModeChanged?.invoke(false)
	}

	private fun onSearchActionClick(v: View) {
		val searcher = editor.searcher
		if (v.id == findInFileBinding.close.id) {
			endSearchMode()
			return
		}
		if (!searcher.hasQuery()) {
			refreshSearch()
		}
		if (!searcher.hasQuery()) {
			return
		}
		if (v.id == findInFileBinding.prev.id) {
			if (!searcher.gotoPrevious() && searcher.isSearchCompleteWithNoMatches()) {
				flashInfo(R.string.msg_no_search_matches)
			}
			return
		}
		if (v.id == findInFileBinding.next.id) {
			if (!searcher.gotoNext() && searcher.isSearchCompleteWithNoMatches()) {
				flashInfo(R.string.msg_no_search_matches)
			}
			return
		}
		if (v.id == findInFileBinding.replace.id) {
			doReplace(editor)
		}
	}

	inner class SearchInputTextChangeListener(
		val editor: IDEEditor?,
	) : SingleTextWatcher() {
		override fun onTextChanged(
			s: CharSequence,
			start: Int,
			before: Int,
			count: Int,
		) {
			if (editor == null) {
				return
			}
			if (TextUtils.isEmpty(s)) {
				editor.searcher.stopSearch()
				return
			}

			// Handle bad regexp
			val query =
				s.toString().let {
					if (searchOptions.type == SearchOptions.TYPE_REGULAR_EXPRESSION) {
						try {
							Pattern.compile(it)
							it
						} catch (_: PatternSyntaxException) {
							""
						}
					} else {
						it
					}
				}

			if (query.isNotBlank()) {
				editor.searcher.search(query, searchOptions)
			}
		}
	}

	private fun updateActionsBottomMargin(isImeVisible: Boolean) {
		findInFileBinding.actionsContainer.updateLayoutParams<MarginLayoutParams> {
			bottomMargin = if (isImeVisible) 0 else collapsedSheetMargin
		}
	}
}
