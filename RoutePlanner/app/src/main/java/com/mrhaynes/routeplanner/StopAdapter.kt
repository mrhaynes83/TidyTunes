package com.mrhaynes.routeplanner

import android.annotation.SuppressLint
import android.graphics.Paint
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class StopAdapter(
    private val stops: MutableList<Stop>,
    private val listener: Listener,
) : RecyclerView.Adapter<StopAdapter.Holder>() {

    interface Listener {
        fun onStopClicked(position: Int)
        fun onDoneChanged(position: Int, done: Boolean)
        fun onDeleteClicked(position: Int)
        fun onStartDrag(holder: RecyclerView.ViewHolder)
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val number: TextView = view.findViewById(R.id.stop_number)
        val name: TextView = view.findViewById(R.id.stop_name)
        val label: TextView = view.findViewById(R.id.stop_label)
        val done: CheckBox = view.findViewById(R.id.stop_done)
        val delete: ImageButton = view.findViewById(R.id.stop_delete)
        val handle: ImageView = view.findViewById(R.id.stop_handle)
        val pin: ImageView = view.findViewById(R.id.stop_pin)
    }

    override fun getItemCount() = stops.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_stop, parent, false))

    @SuppressLint("ClickableViewAccessibility")
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val stop = stops[position]
        holder.number.text = (position + 1).toString()
        holder.number.isEnabled = !stop.done
        holder.number.setBackgroundResource(if (stop.pinned) R.drawable.number_badge_pinned else R.drawable.number_badge)
        holder.pin.visibility = if (stop.pinned) View.VISIBLE else View.GONE
        // Shop name in large text with the address small underneath; just the address if there's no name.
        holder.name.text = stop.title
        holder.label.text = stop.label
        holder.label.visibility = if (stop.name.isNotBlank()) View.VISIBLE else View.GONE
        for (text in listOf(holder.name, holder.label)) {
            text.paintFlags = if (stop.done) {
                text.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
            } else {
                text.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
            }
            text.alpha = if (stop.done) 0.5f else 1f
        }

        holder.done.setOnCheckedChangeListener(null)
        holder.done.isChecked = stop.done
        holder.done.setOnCheckedChangeListener { _, checked ->
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) listener.onDoneChanged(pos, checked)
        }
        holder.delete.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) listener.onDeleteClicked(pos)
        }
        holder.itemView.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) listener.onStopClicked(pos)
        }
        holder.handle.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) listener.onStartDrag(holder)
            false
        }
    }
}
