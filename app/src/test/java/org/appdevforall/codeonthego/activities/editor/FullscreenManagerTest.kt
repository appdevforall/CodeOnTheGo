package org.appdevforall.codeonthego.activities.editor

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ViewFlipper
import androidx.coordinatorlayout.widget.CoordinatorLayout
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import org.appdevforall.codeonthego.databinding.ContentEditorBinding
import org.appdevforall.codeonthego.ui.EditorBottomSheet
import org.appdevforall.codeonthego.ui.visibleCollapsedHeightPx
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class FullscreenManagerTest {
	private lateinit var activity: Activity
	private lateinit var root: CoordinatorLayout
	private lateinit var appBarLayout: AppBarLayout
	private lateinit var appBarContent: LinearLayout
	private lateinit var viewContainer: ViewFlipper
	private lateinit var editorContainer: ViewFlipper
	private lateinit var fullscreenToggle: ImageButton
	private lateinit var bottomSheet: EditorBottomSheet
	private lateinit var bottomSheetBehavior: BottomSheetBehavior<View>
	private lateinit var manager: FullscreenManager

	private val offsetListeners = mutableListOf<AppBarLayout.OnOffsetChangedListener>()
	private val sheetCallbacks = mutableListOf<BottomSheetBehavior.BottomSheetCallback>()
	private var peekHeightListener: ((Int) -> Unit)? = null
	private var visibleCollapsedHeight = INITIAL_VISIBLE_SHEET_HEIGHT
	private var sheetState = BottomSheetBehavior.STATE_COLLAPSED
	private var sheetHideable = false
	private var sheetSkipCollapsed = false
	private var viewContainerLayoutRequests = 0

	@Before
	fun setUp() {
		activity =
			Robolectric
				.buildActivity(Activity::class.java)
				.setup()
				.get()

		root = CoordinatorLayout(activity)
		appBarContent =
			LinearLayout(activity).apply {
				layoutParams =
					AppBarLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
						scrollFlags = 0
					}
			}
		appBarLayout =
			mockk(relaxed = true) {
				every { totalScrollRange } returns APP_BAR_HEIGHT
				every { height } returns APP_BAR_HEIGHT
				every { isInLayout } returns false
				every { addOnOffsetChangedListener(any<AppBarLayout.OnOffsetChangedListener>()) } answers {
					offsetListeners += firstArg<AppBarLayout.OnOffsetChangedListener>()
				}
				every { removeOnOffsetChangedListener(any<AppBarLayout.OnOffsetChangedListener>()) } answers {
					offsetListeners -= firstArg<AppBarLayout.OnOffsetChangedListener>()
				}
				every { post(any()) } answers {
					root.post(firstArg())
				}
				every { removeCallbacks(any()) } answers {
					root.removeCallbacks(firstArg())
				}
			}

		editorContainer =
			ViewFlipper(activity).apply {
				layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
			}
		viewContainer =
			object : ViewFlipper(activity) {
				override fun requestLayout() {
					super.requestLayout()
					viewContainerLayoutRequests++
				}
			}.apply {
				layoutParams =
					CoordinatorLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply {
						bottomMargin = VIEW_CONTAINER_BOTTOM_MARGIN
					}
				addView(editorContainer)
			}
		fullscreenToggle = ImageButton(activity)

		bottomSheet =
			mockk(relaxed = true) {
				every { visibleCollapsedHeight } answers { this@FullscreenManagerTest.visibleCollapsedHeight }
				every { onVisiblePeekHeightChanged = any() } answers {
					peekHeightListener = firstArg()
				}
			}

		bottomSheetBehavior =
			mockk(relaxed = true) {
				every { state } answers { sheetState }
				every { state = any() } answers { sheetState = firstArg() }
				every { isHideable } answers { sheetHideable }
				every { isHideable = any() } answers { sheetHideable = firstArg() }
				every { skipCollapsed } answers { sheetSkipCollapsed }
				every { skipCollapsed = any() } answers { sheetSkipCollapsed = firstArg() }
				every { addBottomSheetCallback(any()) } answers {
					sheetCallbacks += firstArg<BottomSheetBehavior.BottomSheetCallback>()
				}
				every { removeBottomSheetCallback(any()) } answers {
					sheetCallbacks -= firstArg<BottomSheetBehavior.BottomSheetCallback>()
				}
			}

		root.addView(viewContainer)
		root.addView(fullscreenToggle)
		activity.setContentView(root)
		shadowOf(Looper.getMainLooper()).idle()

		val binding =
			mockk<ContentEditorBinding>(relaxed = true).apply {
				every { root } returns this@FullscreenManagerTest.root
				setField("editorAppBarLayout", appBarLayout)
				setField("editorAppbarContent", appBarContent)
				setField("viewContainer", this@FullscreenManagerTest.viewContainer)
				setField("editorContainer", this@FullscreenManagerTest.editorContainer)
				setField("bottomSheet", this@FullscreenManagerTest.bottomSheet)
				setField("btnFullscreenToggle", fullscreenToggle)
			}

		manager =
			FullscreenManager(
				contentBinding = binding,
				bottomSheetBehavior = bottomSheetBehavior,
				closeDrawerAction = {},
				onFullscreenToggleRequested = {},
			)
	}

	@After
	fun tearDown() {
		manager.destroy()
	}

	@Test
	fun `visibleCollapsedHeightPx subtracts top padding and clamps to zero`() {
		assertThat(visibleCollapsedHeightPx(peekHeight = 300, topPadding = 96)).isEqualTo(204)
		assertThat(visibleCollapsedHeightPx(peekHeight = 0, topPadding = 96)).isEqualTo(0)
		assertThat(visibleCollapsedHeightPx(peekHeight = 80, topPadding = 96)).isEqualTo(0)
		assertThat(visibleCollapsedHeightPx(peekHeight = 420, topPadding = 0)).isEqualTo(420)
	}

	@Test
	fun `editorContainerBottomMarginPx clears visible sheet and zeroes when hidden`() {
		assertThat(
			editorContainerBottomMarginPx(
				visibleCollapsedHeight = 200,
				viewContainerBottomMargin = 48,
				isSheetHidden = false,
			),
		).isEqualTo(152)
		assertThat(
			editorContainerBottomMarginPx(
				visibleCollapsedHeight = 200,
				viewContainerBottomMargin = 48,
				isSheetHidden = true,
			),
		).isEqualTo(0)
		assertThat(
			editorContainerBottomMarginPx(
				visibleCollapsedHeight = 30,
				viewContainerBottomMargin = 48,
				isSheetHidden = false,
			),
		).isEqualTo(0)
	}

	@Test
	fun `initial windowed bind keeps app bar scroll flags cleared and reserves sheet clearance`() {
		manager.bind()
		manager.render(isFullscreen = false, animate = false)

		assertThat(appBarScrollFlags()).isEqualTo(0)
		assertThat(editorBottomMargin()).isEqualTo(INITIAL_VISIBLE_SHEET_HEIGHT - VIEW_CONTAINER_BOTTOM_MARGIN)
	}

	@Test
	fun `non-animated fullscreen round-trip clears scroll flags and restores editor bottom margin`() {
		manager.bind()
		manager.render(isFullscreen = false, animate = false)

		manager.render(isFullscreen = true, animate = false)
		assertThat(appBarScrollFlags()).isNotEqualTo(0)
		assertThat(editorBottomMargin()).isEqualTo(0)

		manager.render(isFullscreen = false, animate = false)
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(appBarScrollFlags()).isEqualTo(0)
		assertThat(editorBottomMargin()).isEqualTo(INITIAL_VISIBLE_SHEET_HEIGHT - VIEW_CONTAINER_BOTTOM_MARGIN)
	}

	@Test
	fun `animated fullscreen round-trip clears scroll flags after expand and restores bottom margin`() {
		manager.bind()
		manager.render(isFullscreen = false, animate = false)

		manager.render(isFullscreen = true, animate = true)
		dispatchAppBarOffset(-APP_BAR_HEIGHT)
		assertThat(appBarScrollFlags()).isNotEqualTo(0)
		assertThat(editorBottomMargin()).isEqualTo(0)

		manager.render(isFullscreen = false, animate = true)
		val layoutRequestsBeforeExpandComplete = viewContainerLayoutRequests
		dispatchAppBarOffset(0)
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(appBarScrollFlags()).isEqualTo(0)
		assertThat(viewContainerLayoutRequests).isGreaterThan(layoutRequestsBeforeExpandComplete)
		assertThat(editorBottomMargin()).isEqualTo(INITIAL_VISIBLE_SHEET_HEIGHT - VIEW_CONTAINER_BOTTOM_MARGIN)
	}

	@Test
	fun `dynamic peek height updates adjust bottom margin for font scale and search mode`() {
		manager.bind()
		manager.render(isFullscreen = false, animate = false)

		// 2.0x font scale grows the collapsed status header.
		peekHeightListener?.invoke(LARGE_FONT_VISIBLE_SHEET_HEIGHT)
		assertThat(editorBottomMargin()).isEqualTo(LARGE_FONT_VISIBLE_SHEET_HEIGHT - VIEW_CONTAINER_BOTTOM_MARGIN)

		// Find-in-File hides the collapsed sheet (peekHeight == 0).
		peekHeightListener?.invoke(0)
		assertThat(editorBottomMargin()).isEqualTo(0)

		// While hidden in fullscreen, sheet height updates do not add margin until exiting fullscreen.
		manager.render(isFullscreen = true, animate = false)
		peekHeightListener?.invoke(INITIAL_VISIBLE_SHEET_HEIGHT)
		assertThat(editorBottomMargin()).isEqualTo(0)

		manager.render(isFullscreen = false, animate = false)
		assertThat(editorBottomMargin()).isEqualTo(INITIAL_VISIBLE_SHEET_HEIGHT - VIEW_CONTAINER_BOTTOM_MARGIN)
	}

	@Test
	fun `bottom sheet state changes in fullscreen update editor bottom margin`() {
		manager.bind()
		manager.render(isFullscreen = true, animate = false)
		assertThat(editorBottomMargin()).isEqualTo(0)

		// Keyboard opens in fullscreen -> bottom sheet collapses to show SymbolInputView.
		sheetState = BottomSheetBehavior.STATE_COLLAPSED
		dispatchSheetState(BottomSheetBehavior.STATE_COLLAPSED)
		assertThat(editorBottomMargin()).isEqualTo(INITIAL_VISIBLE_SHEET_HEIGHT - VIEW_CONTAINER_BOTTOM_MARGIN)

		// Keyboard closes in fullscreen -> bottom sheet hides again.
		sheetState = BottomSheetBehavior.STATE_HIDDEN
		dispatchSheetState(BottomSheetBehavior.STATE_HIDDEN)
		assertThat(editorBottomMargin()).isEqualTo(0)
	}

	@Test
	fun `destroy detaches visible peek height listener`() {
		manager.bind()
		assertThat(peekHeightListener).isNotNull()

		manager.destroy()
		assertThat(peekHeightListener).isNull()
	}

	private fun appBarScrollFlags(): Int = (appBarContent.layoutParams as AppBarLayout.LayoutParams).scrollFlags

	private fun editorBottomMargin(): Int = (editorContainer.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin

	private fun dispatchAppBarOffset(verticalOffset: Int) {
		offsetListeners.toList().forEach { it.onOffsetChanged(appBarLayout, verticalOffset) }
	}

	private fun dispatchSheetState(newState: Int) {
		sheetCallbacks.toList().forEach { it.onStateChanged(bottomSheet, newState) }
	}

	private fun ContentEditorBinding.setField(
		name: String,
		value: Any,
	) {
		ContentEditorBinding::class.java.getDeclaredField(name).apply {
			isAccessible = true
			set(this@setField, value)
		}
	}

	private companion object {
		const val APP_BAR_HEIGHT = 160
		const val VIEW_CONTAINER_BOTTOM_MARGIN = 48
		const val INITIAL_VISIBLE_SHEET_HEIGHT = 200
		const val LARGE_FONT_VISIBLE_SHEET_HEIGHT = 360
	}
}
