package com.sejin.pdfviewer

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.sejin.pdfviewer.pdf.PdfDocument
import com.sejin.pdfviewer.pdf.PdfDocumentView
import kotlin.math.roundToInt

/** Grid of page previews; tapping one jumps to that page. */
class ThumbnailAdapter(
    private val document: PdfDocument,
    private val thumbnailWidth: Int,
    private val onPageClick: (Int) -> Unit,
) : RecyclerView.Adapter<ThumbnailAdapter.Holder>() {

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val image: AspectRatioImageView = view.findViewById(R.id.thumbnail_image)
        val number: TextView = view.findViewById(R.id.thumbnail_number)

        /** Read by the render thread to skip pages that scrolled away before their turn. */
        @Volatile
        var boundPage = RecyclerView.NO_POSITION
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val cache = object : LruCache<Int, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.allocationByteCount
    }

    var currentPage = 0
        set(value) {
            if (field == value) return
            val old = field
            field = value
            notifyItemChanged(old)
            notifyItemChanged(value)
        }

    var nightMode = false
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    override fun getItemCount(): Int = document.pageCount

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val holder = Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_thumbnail, parent, false))
        holder.itemView.setOnClickListener {
            val page = holder.bindingAdapterPosition
            if (page != RecyclerView.NO_POSITION) onPageClick(page)
        }
        return holder
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.boundPage = position
        holder.itemView.isActivated = position == currentPage
        holder.number.text = (position + 1).toString()
        val aspectRatio = document.pageHeight(position) / document.pageWidth(position)
        holder.image.aspectRatio = aspectRatio
        holder.image.colorFilter = if (nightMode) PdfDocumentView.NIGHT_MODE_FILTER else null
        holder.image.setBackgroundColor(if (nightMode) PdfDocumentView.NIGHT_MODE_PAPER else Color.WHITE)

        val cached = cache.get(position)
        if (cached != null) {
            holder.image.setImageBitmap(cached)
            return
        }
        holder.image.setImageDrawable(null)
        val height = (thumbnailWidth * aspectRatio).roundToInt().coerceIn(1, thumbnailWidth * 4)
        document.execute {
            if (holder.boundPage != position) return@execute
            val bitmap = Bitmap.createBitmap(thumbnailWidth, height, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.WHITE)
            document.renderPage(position, bitmap, null, null)
            mainHandler.post {
                cache.put(position, bitmap)
                if (holder.boundPage == position) holder.image.setImageBitmap(bitmap)
            }
        }
    }

    private companion object {
        const val CACHE_BYTES = 32 * 1024 * 1024
    }
}
