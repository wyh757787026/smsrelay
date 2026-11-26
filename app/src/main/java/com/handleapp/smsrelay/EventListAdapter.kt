package com.handleapp.smsrelay

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.handleapp.smsrelay.databinding.ItemEventBinding

class EventListAdapter(
    private val keywords: () -> List<String>
) : RecyclerView.Adapter<EventListAdapter.Holder>() {

    private val items = mutableListOf<RelayEvent>()

    fun submit(events: List<RelayEvent>) {
        items.clear()
        items.addAll(events)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemEventBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position], keywords())
    }

    override fun getItemCount(): Int = items.size

    class Holder(
        private val binding: ItemEventBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(event: RelayEvent, keywords: List<String>) {
            val source = event.sourceLabel().let { label ->
                if (label != "未知信源") label
                else SmsMatcher.extractSourceName(event.body, keywords) ?: label
            }
            binding.tvSource.text = source
            binding.tvCode.text = event.codeLabel()
            binding.tvBody.text = SmsMatcher.normalizeSmsBody(event.body, source).ifBlank { "—" }
            binding.tvTime.text = event.timeText()
            binding.tvStatus.text = event.statusLabel()
            val ok = event.webhookResult.contains("成功") ||
                event.webhookResult.contains("HTTP 200") ||
                event.webhookResult.startsWith("API:上报成功")
            binding.tvStatus.setTextColor(
                if (ok) 0xFF2E7D32.toInt() else 0xFFC62828.toInt()
            )
        }
    }
}
