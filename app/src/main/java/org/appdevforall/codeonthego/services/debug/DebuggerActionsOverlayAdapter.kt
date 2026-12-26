package org.appdevforall.codeonthego.services.debug

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.appcompat.widget.TooltipCompat
import androidx.recyclerview.widget.RecyclerView
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.ActionItem
import org.appdevforall.codeonthego.actions.ActionsRegistry
import org.appdevforall.codeonthego.actions.internal.DefaultActionsRegistry
import org.appdevforall.codeonthego.editor.databinding.LayoutPopupMenuItemBinding
import org.appdevforall.codeonthego.idetooltips.TooltipManager
import org.appdevforall.codeonthego.utils.disabledAlpha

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
	) : RecyclerView.ViewHolder(binding.root)

	override fun onCreateViewHolder(
		parent: ViewGroup,
		viewType: Int,
	): VH {
		val inflater = LayoutInflater.from(parent.context)
		val binding = LayoutPopupMenuItemBinding.inflate(inflater, parent, false)
		return VH(binding)
	}

	override fun getItemCount() = actions.size

	override fun getItemId(position: Int) = actions[position].itemId.toLong()

	override fun onBindViewHolder(
		holder: VH,
		position: Int,
	) {
		val binding = holder.binding
		val action = actions[position]
		val data = ActionData.create(binding.root.context)

		action.prepare(data)

		binding.root.icon = action.icon
		binding.root.alpha = if (action.enabled) 1f else binding.root.context.disabledAlpha
		TooltipCompat.setTooltipText(binding.root, action.label)

		binding.root.apply {
			setOnClickListener {
				// The debugger's state now, not when the button was last drawn: a stop or a step can come first.
				action.prepare(data)
				if (action.enabled) {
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
