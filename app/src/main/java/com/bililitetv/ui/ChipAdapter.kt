package com.bililitetv.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.bililitetv.databinding.ItemChipBinding

class ChipAdapter(
    private val onClick: (Int, String) -> Unit
) : RecyclerView.Adapter<ChipAdapter.ChipHolder>() {

    private val labels = mutableListOf<String>()
    private var selectedPos = -1

    fun submit(list: List<String>, selected: Int = -1) {
        labels.clear()
        labels.addAll(list)
        selectedPos = selected
        notifyDataSetChanged()
    }

    fun setSelected(pos: Int) {
        selectedPos = pos
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChipHolder {
        val binding = ItemChipBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ChipHolder(binding)
    }

    override fun onBindViewHolder(holder: ChipHolder, position: Int) {
        holder.bind(position, labels[position], position == selectedPos)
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
    }
}
