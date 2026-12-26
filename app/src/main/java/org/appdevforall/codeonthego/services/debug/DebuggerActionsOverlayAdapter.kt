package org.appdevforall.codeonthego.services.debug

import android.annotation.SuppressLint
import android.os.Bundle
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
		var shownLabel: String? = null
		var shownEnabled = true

		/** What the button showed when the current press began. */
		var pressedLabel: String? = null
	}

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

				override fun performAccessibilityAction(
					host: View,
					action: Int,
					args: Bundle?,
				): Boolean {
					// Such a click has no press before it. One that ended without a click may have left its label.
					holder.pressedLabel = null
					return super.performAccessibilityAction(host, action, args)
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
		holder.shownLabel = action.label
		holder.shownEnabled = action.enabled

		binding.root.apply {
			setOnTouchListener { _, event ->
				if (event.actionMasked == MotionEvent.ACTION_DOWN) holder.pressedLabel = holder.shownLabel
				false
			}
			setOnClickListener {
				val pressed = holder.pressedLabel ?: holder.shownLabel
				holder.pressedLabel = null
				// The debugger's state now, not when the button was last drawn: a stop or a step can come first.
				action.prepare(data)
				// Pause becomes Resume at a stop, and a press that began on Pause must not resume the app.
				if (action.enabled && action.label == pressed) {
					actionsRegister.executeAction(action, data)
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
