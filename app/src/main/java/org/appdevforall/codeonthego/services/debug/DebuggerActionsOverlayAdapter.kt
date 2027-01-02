package org.appdevforall.codeonthego.services.debug

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.ActionItem
import org.appdevforall.codeonthego.actions.ActionsRegistry
import org.appdevforall.codeonthego.actions.debug.SuspendResumeVmAction
import org.appdevforall.codeonthego.actions.internal.DefaultActionsRegistry
import org.appdevforall.codeonthego.editor.databinding.LayoutPopupMenuItemBinding
import org.appdevforall.codeonthego.idetooltips.TooltipManager

/**
 * @author Akash Yadav
 */
class DebuggerActionsOverlayAdapter(
	actions: List<ActionItem>,
) : RecyclerView.Adapter<DebuggerActionsOverlayAdapter.VH>() {
	private val actions = actions.sortedBy { action -> action.order }
	private val actionsRegister = ActionsRegistry.getInstance() as DefaultActionsRegistry

	init {
		// A refresh then redraws each button in place. Without stable IDs it removes the button, which
		// cancels a tap in progress (ADFA-7849).
		setHasStableIds(true)
	}

	class VH(
		val binding: LayoutPopupMenuItemBinding,
	) : RecyclerView.ViewHolder(binding.root) {
		var shownEnabled = true

		/** What the Pause button shows that it does; null for the other buttons. */
		var shownEffect: SuspendResumeVmAction.Effect? = null

		/** The press that is going on, if a finger made it. */
		var press: Press? = null
	}

	/** What a button showed that it does when a finger came down on it. */
	class Press(
		val effect: SuspendResumeVmAction.Effect?,
	)

	override fun onCreateViewHolder(
		parent: ViewGroup,
		viewType: Int,
	): VH {
		val inflater = LayoutInflater.from(parent.context)
		val binding = LayoutPopupMenuItemBinding.inflate(inflater, parent, false)
		val holder = VH(binding)
		ViewCompat.setAccessibilityDelegate(
			binding.root,
			object : AccessibilityDelegateCompat() {
				override fun onInitializeAccessibilityNodeInfo(
					host: View,
					info: AccessibilityNodeInfoCompat,
				) {
					super.onInitializeAccessibilityNodeInfo(host, info)
					// Not View.isEnabled: a disabled view drops a tap that comes just before the redraw.
					info.isEnabled = holder.shownEnabled
				}
			},
		)
		return holder
	}

	override fun getItemCount() = actions.size

	override fun getItemId(position: Int) = actions[position].itemId.toLong()

	@SuppressLint("ClickableViewAccessibility") // The touch listener only looks; the click does the work.
	override fun onBindViewHolder(
		holder: VH,
		position: Int,
	) {
		val binding = holder.binding
		val action = actions[position]
		val data = ActionData.create(binding.root.context)

		action.prepare(data)

		binding.root.icon = action.icon
		binding.root.alpha = if (action.enabled) 1f else MaterialColors.ALPHA_DISABLED
		binding.root.contentDescription = action.label
		TooltipCompat.setTooltipText(binding.root, action.label)
		holder.shownEffect = data.get(SuspendResumeVmAction.Effect::class.java)
		holder.shownEnabled = action.enabled

		binding.root.apply {
			setOnTouchListener { view, event ->
				when (event.actionMasked) {
					MotionEvent.ACTION_DOWN -> {
						holder.press = Press(holder.shownEffect)
					}

					// The view posts the click after this, if there is one. The press ends after the click.
					MotionEvent.ACTION_UP -> {
						val press = holder.press
						view.post { view.post { if (holder.press === press) holder.press = null } }
					}

					MotionEvent.ACTION_CANCEL -> {
						holder.press = null
					}
				}
				false
			}
			setOnClickListener {
				// The debugger's state now, not when the button was last drawn: a stop or a step can come first.
				val tap = ActionData.create(context)
				action.prepare(tap)
				// A stop during the press must not turn Pause into Resume. A press on a gray Step that ends after
				// the stop does step on, so that a quick tap counts. A keyboard or a screen reader clicks without
				// a press.
				val press = holder.press ?: Press(holder.shownEffect)
				val effect = tap.get(SuspendResumeVmAction.Effect::class.java)
				if (action.enabled && press.effect == effect) {
					actionsRegister.executeAction(action, tap)
				}
				// The toolbar can miss a change of state. Without this, Pause would then ignore every tap.
				if (effect != holder.shownEffect || action.enabled != holder.shownEnabled) {
					notifyItemChanged(holder.bindingAdapterPosition, Unit)
				}
			}
			setOnLongClickListener {
				TooltipManager.showIdeCategoryTooltip(
					context = this.context,
					anchorView = this.rootView,
					tag = action.tooltipTag,
				)
				true
			}
		}
	}
}
