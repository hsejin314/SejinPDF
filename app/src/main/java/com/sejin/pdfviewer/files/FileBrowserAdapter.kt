package com.sejin.pdfviewer.files

import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.sejin.pdfviewer.R

class FileBrowserAdapter(
    private val onClick: (FileEntry) -> Unit,
    private val onMore: (View, FileEntry) -> Unit,
) : RecyclerView.Adapter<FileBrowserAdapter.Holder>() {

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val icon: ImageView = view.findViewById(R.id.file_icon)
        val title: TextView = view.findViewById(R.id.file_title)
        val subtitle: TextView = view.findViewById(R.id.file_subtitle)
        val more: ImageButton = view.findViewById(R.id.file_more)
    }

    private var entries: List<FileEntry> = emptyList()

    fun submit(list: List<FileEntry>) {
        entries = list
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = entries.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val holder = Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_file, parent, false))
        holder.itemView.setOnClickListener {
            val position = holder.bindingAdapterPosition
            if (position != RecyclerView.NO_POSITION) onClick(entries[position])
        }
        holder.itemView.setOnLongClickListener { view ->
            val position = holder.bindingAdapterPosition
            val entry = entries.getOrNull(position)
            if (entry is FileEntry.Pdf || entry is FileEntry.Folder) {
                onMore(view, entry)
                true
            } else {
                false
            }
        }
        holder.more.setOnClickListener { view ->
            val position = holder.bindingAdapterPosition
            if (position != RecyclerView.NO_POSITION) onMore(view, entries[position])
        }
        return holder
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val context = holder.itemView.context
        when (val entry = entries[position]) {
            is FileEntry.Root -> {
                holder.icon.setImageResource(R.drawable.ic_phone)
                holder.title.text = entry.label
                holder.subtitle.text = entry.directory.path
                holder.more.isVisible = false
            }
            FileEntry.Drive -> {
                holder.icon.setImageResource(R.drawable.ic_cloud)
                holder.title.setText(R.string.google_drive)
                holder.subtitle.setText(R.string.google_drive_summary)
                holder.more.isVisible = false
            }
            is FileEntry.Folder -> {
                holder.icon.setImageResource(R.drawable.ic_folder)
                holder.title.text = entry.file.name
                holder.subtitle.text = context.getString(R.string.folder_items, entry.childCount)
                holder.more.isVisible = true
            }
            is FileEntry.Pdf -> {
                holder.icon.setImageResource(R.drawable.ic_pdf_file)
                holder.title.text = entry.file.name
                val date = DateUtils.formatDateTime(
                    context, entry.modified,
                    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_NUMERIC_DATE,
                )
                holder.subtitle.text = "$date · ${Formatter.formatShortFileSize(context, entry.size)}"
                holder.more.isVisible = true
            }
        }
    }
}
