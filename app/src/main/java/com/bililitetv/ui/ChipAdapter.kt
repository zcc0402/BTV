package com.bililitetv.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.bililitetv.databinding.ItemChipBinding

class ChipAdapter(
    private val onClick: (Int, String) -> Unit
) : RecyclerView.Adapter<ChipAdapter.ChipHolder>() {

    companion object {
        private const val PAYLOAD_SELECT = "payload_select"
    }

    private val labels = mutableListOf<String>()
    private var selectedPos = -1

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = position.toLong()

    fun submit(list: List<String>, selected: Int = -1) {
        if (labels == list && selectedPos == selected) return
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
            binding.tvChip.setOnClickListener { onClick(pos, text) }
        }

        fun bindSelectionOnly(isSelected: Boolean) {
            binding.tvChip.isSelected = isSelected
        }
    }
}
