package com.bililitetv.ui

import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.bililitetv.databinding.ItemChipBinding

class ChipAdapter(
    private val selectOnFocus: Boolean = false,
    private val onItemFocused: ((Int) -> Unit)? = null,
    private val onClick: (Int, String) -> Unit
) : RecyclerView.Adapter<ChipAdapter.ChipHolder>() {

    companion object {
        private const val PAYLOAD_SELECT = "payload_select"
        private const val FOCUS_SWITCH_DEBOUNCE_MS = 110L
    }

    private val labels = mutableListOf<String>()
    private var selectedPos = -1
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingFocusSwitch: Runnable? = null
    private var pendingFocusPos: Int = RecyclerView.NO_POSITION

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = position.toLong()

    fun submit(list: List<String>, selected: Int = -1) {
        if (labels == list && selectedPos == selected) return
        cancelPendingFocusSwitch()
        labels.clear()
        labels.addAll(list)
        selectedPos = selected
        notifyDataSetChanged()
    }

    fun getSelectedPos(): Int = selectedPos

    fun setSelected(pos: Int) {
        if (pos == selectedPos) return
        val prev = selectedPos
        selectedPos = pos
        if (prev in labels.indices) notifyItemChanged(prev, PAYLOAD_SELECT)
        if (pos in labels.indices) notifyItemChanged(pos, PAYLOAD_SELECT)
    }

    /**
     * Immediately commits a focused chip (e.g. when the user presses DPAD_DOWN before
     * the focus-switch debounce fires) so the content below always matches the chip.
     */
    fun commitFocusedOrPending(pos: Int): Boolean {
        cancelPendingFocusSwitch()
        if (pos in labels.indices && pos != selectedPos) {
            onClick(pos, labels[pos])
            return true
        }
        return false
    }

    private fun cancelPendingFocusSwitch() {
        pendingFocusSwitch?.let { mainHandler.removeCallbacks(it) }
        pendingFocusSwitch = null
        pendingFocusPos = RecyclerView.NO_POSITION
    }

    override fun onViewDetachedFromWindow(holder: ChipHolder) {
        val adapterPos = holder.bindingAdapterPosition
        if (adapterPos == pendingFocusPos || holder.itemView.hasFocus()) {
            cancelPendingFocusSwitch()
        }
        super.onViewDetachedFromWindow(holder)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        cancelPendingFocusSwitch()
        super.onDetachedFromRecyclerView(recyclerView)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChipHolder {
        val binding = ItemChipBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ChipHolder(binding)
    }

    override fun onBindViewHolder(holder: ChipHolder, position: Int) {
        holder.bind(position, labels[position], position == selectedPos)
    }

    override fun onBindViewHolder(holder: ChipHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_SELECT)) {
            holder.bindSelectionOnly(position == selectedPos)
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    override fun getItemCount(): Int = labels.size

    inner class ChipHolder(
        private val binding: ItemChipBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(pos: Int, text: String, isSelected: Boolean) {
            binding.tvChip.text = text
            binding.tvChip.isSelected = isSelected
            binding.tvChip.setOnClickListener {
                cancelPendingFocusSwitch()
                onClick(pos, text)
            }
            if (selectOnFocus) {
                binding.tvChip.setOnFocusChangeListener { v, hasFocus ->
                    if (hasFocus) {
                        onItemFocused?.invoke(pos)
                        cancelPendingFocusSwitch()
                        if (pos != selectedPos) {
                            val runnable = Runnable {
                                pendingFocusSwitch = null
                                pendingFocusPos = RecyclerView.NO_POSITION
                                if (v.isAttachedToWindow && v.hasFocus() && pos != selectedPos && pos in labels.indices) {
                                    onClick(pos, labels[pos])
                                }
                            }
                            pendingFocusSwitch = runnable
                            pendingFocusPos = pos
                            mainHandler.postDelayed(runnable, FOCUS_SWITCH_DEBOUNCE_MS)
                        }
                    } else {
                        cancelPendingFocusSwitch()
                    }
                }
            } else if (onItemFocused != null) {
                binding.tvChip.setOnFocusChangeListener { _, hasFocus ->
                    if (hasFocus) onItemFocused.invoke(pos)
                }
            } else {
                binding.tvChip.onFocusChangeListener = null
            }
        }

        fun bindSelectionOnly(isSelected: Boolean) {
            binding.tvChip.isSelected = isSelected
        }
    }
}
