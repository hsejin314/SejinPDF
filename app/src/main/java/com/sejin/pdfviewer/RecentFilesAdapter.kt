package com.sejin.pdfviewer

import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors

class RecentFilesAdapter(
    private val store: RecentFilesStore,
    private val onClick: (RecentFile) -> Unit,
    private val onLongClick: (View, RecentFile) -> Unit,
) : RecyclerView.Adapter<RecentFilesAdapter.Holder>() {

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val thumbnail: ImageView = view.findViewById(R.id.recent_thumbnail)
        val title: TextView = view.findViewById(R.id.recent_title)
        val subtitle: TextView = view.findViewById(R.id.recent_subtitle)
        var boundUri: Uri? = null
    }

    private var items: List<RecentFile> = emptyList()
    private val thumbnailLoader = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun submit(files: List<RecentFile>) {
        items = files
        notifyDataSetChanged()
    }

    fun shutdown() {
        thumbnailLoader.shutdownNow()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val holder = Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_recent_file, parent, false))
        holder.itemView.setOnClickListener {
            val position = holder.bindingAdapterPosition
            if (position != RecyclerView.NO_POSITION) onClick(items[position])
        }
        holder.itemView.setOnLongClickListener { view ->
            val position = holder.bindingAdapterPosition
            if (position == RecyclerView.NO_POSITION) return@setOnLongClickListener false
            onLongClick(view, items[position])
            true
        }
        return holder
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val file = items[position]
        val context = holder.itemView.context
        holder.title.text = file.name
        val opened = DateUtils.getRelativeTimeSpanString(
            file.lastOpened,
            System.currentTimeMillis(),
            DateUtils.MINUTE_IN_MILLIS,
        )
        holder.subtitle.text = context.getString(R.string.recent_subtitle, file.lastPage + 1, file.pageCount, opened)

        holder.boundUri = file.uri
        holder.thumbnail.setImageResource(R.drawable.ic_pdf_file)
        if (thumbnailLoader.isShutdown) return
        val thumbnail = store.thumbnailFile(file.uri)
        thumbnailLoader.execute {
            val bitmap = if (thumbnail.exists()) BitmapFactory.decodeFile(thumbnail.path) else null
            if (bitmap != null) {
                mainHandler.post { if (holder.boundUri == file.uri) holder.thumbnail.setImageBitmap(bitmap) }
            }
        }
    }
}
